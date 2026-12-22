package com.vaultkeep.core.sync

import com.vaultkeep.core.crypto.KeyFileGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * 局域网 Wi-Fi 直连传输加密封装（在 KDBX 端到端加密之外再套一层临时配对密钥 AES-256-GCM 传输加密）：
 * - 即使局域网存在 ARP 嗅探，也无法看到任何包体内容或篡改传输数据；
 * - 128 位随机配对密钥仅在当前同步会话有效，关闭即失效。
 */
object LanTransportCrypto {
    private val random = SecureRandom()
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val TAG_BITS = 128

    fun generatePairingCode(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(16).also(random::nextBytes))

    fun requireCode(code: String) {
        require(code.matches(Regex("[A-Za-z0-9_-]{22}"))) { "请重新生成并输入 22 位配对密钥" }
    }
    const val LIFETIME_MS = 300_000L
    const val LIMIT = 64 * 1024 * 1024

    fun proof(code: String, vararg fields: String): String {
        requireCode(code)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(code.toByteArray(), "HmacSHA256"))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
            mac.doFinal(fields.joinToString("\n", prefix = "VaultKeep/LAN/2\n").toByteArray()))
    }

    private fun deriveKey(pairingCode: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(pairingCode.toCharArray(), salt, 30_000, 256)
        val keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(keyBytes, "AES")
    }

    fun encrypt(pairingCode: String, plaintext: ByteArray): ByteArray {
        val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { random.nextBytes(it) }
        val key = deriveKey(pairingCode, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext)

        val out = ByteArrayOutputStream(SALT_LEN + IV_LEN + ciphertext.size)
        out.write(salt)
        out.write(iv)
        out.write(ciphertext)
        return out.toByteArray()
    }

    fun decrypt(pairingCode: String, payload: ByteArray): ByteArray {
        require(payload.size > SALT_LEN + IV_LEN + 16) { "局域网传输密文长度非法" }
        val salt = payload.copyOfRange(0, SALT_LEN)
        val iv = payload.copyOfRange(SALT_LEN, SALT_LEN + IV_LEN)
        val ciphertext = payload.copyOfRange(SALT_LEN + IV_LEN, payload.size)
        val key = deriveKey(pairingCode, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun discoverLocalLanIps(): List<String> {
        val ips = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return ips
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        ips += addr.hostAddress
                    }
                }
            }
        } catch (_: Exception) {
        }
        return ips
    }
}

class LanVersionConflictException(message: String) : IllegalStateException(message)

/**
 * 轻量级局域网直连同步服务端（运行在电脑端或手机端，点击开启后自动等待对端同步）：
 * 支持基于内容 SHA-256 的乐观并发控制（X-VaultKeep-Version / X-VaultKeep-If-Match），防止对端并发修改被静默覆盖。
 */
class LanSyncServer(
    private val port: Int = 18443,
    val pairingCode: String = LanTransportCrypto.generatePairingCode(),
    private val onProvideVaultBytes: () -> ByteArray?,
    private val onReceiveMergedVaultBytes: (ByteArray) -> Unit,
    private val onReceiveMergedVaultBytesChecked: ((bytes: ByteArray, expectedVersionSha: String?) -> Unit)? = null
) {
    private val nonces = mutableSetOf<String>()
    private val slots = java.util.concurrent.Semaphore(6)
    private var expiresAt = 0L
    private fun active() = running.get() && System.nanoTime() < expiresAt
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val actualPort: Int
        get() = serverSocket?.localPort ?: port

    val isRunning: Boolean
        get() = running.get()

    fun start(): Int {
        LanTransportCrypto.requireCode(pairingCode)
        if (running.getAndSet(true)) return actualPort
        expiresAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LanTransportCrypto.LIFETIME_MS)
        val ss = ServerSocket(port)
        ss.soTimeout = 1000
        serverSocket = ss
        acceptThread = thread(name = "VaultKeep-LanSyncServer", isDaemon = true) {
            while (active()) {
                try {
                    val socket = ss.accept()
                    if (!slots.tryAcquire()) socket.close()
                    else thread(isDaemon = true) {
                        try { handleClient(socket) } catch (_: IOException) {
                            // Peer disconnected or timed out.
                        } finally { slots.release() }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    // 正常超时用于检查停止标志
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
            ss.close()
            running.set(false)
        }
        return ss.localPort
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 15_000
            val input = BufferedInputStream(s.getInputStream())
            val output = s.getOutputStream()

            val headerBlock = readHeaders(input) ?: return
            val lines = headerBlock.split("\r\n")
            if (lines.isEmpty()) return

            val reqParts = lines[0].split(" ")
            if (reqParts.size < 2) return
            val method = reqParts[0].uppercase()
            val path = reqParts[1]

            val headers = mutableMapOf<String, String>()
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }

            val nonce = headers["x-vaultkeep-nonce"].orEmpty()
            val hash = headers["x-vaultkeep-digest"].orEmpty()
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val proof = LanTransportCrypto.proof(pairingCode, "request", nonce, method, path,
                headers["x-vaultkeep-if-match"].orEmpty(), headers["x-vaultkeep-if-none-match"].orEmpty(),
                length.toString(), hash)
            if (!active() || length !in 0..LanTransportCrypto.LIMIT || nonce.length != 22 ||
                !MessageDigest.isEqual(proof.toByteArray(), headers["x-vaultkeep-token"].orEmpty().toByteArray()) ||
                !synchronized(nonces) { nonces.size < 4096 && nonces.add(nonce) }) {
                writeHttp(output, 401, "Unauthorized", ByteArray(0))
                return
            }
            val body = if (length == 0) ByteArray(0) else readExactBytes(input, length)
            if (!active() || body.size != length || LanTransportCrypto.sha256Hex(body) != hash) return
            fun reply(status: Int, reason: String, data: ByteArray, extraHeaders: Map<String,String> = emptyMap()) {
                val mac = LanTransportCrypto.proof(pairingCode, "response", nonce, status.toString(),
                    extraHeaders["X-VaultKeep-Version"].orEmpty(), LanTransportCrypto.sha256Hex(data))
                writeHttp(output, status, reason, data, extraHeaders + ("X-VaultKeep-Proof" to mac))
            }

            when {
                method == "GET" && path == "/ping" -> {
                    reply(200, "OK", "VaultKeep-LAN-OK".toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/vault" -> {
                    val vaultBytes = onProvideVaultBytes()
                    if (vaultBytes == null) {
                        reply(404, "Not Found", ByteArray(0))
                    } else {
                        val versionSha = LanTransportCrypto.sha256Hex(vaultBytes)
                        val encrypted = LanTransportCrypto.encrypt(pairingCode, vaultBytes)
                        reply(200,
                            "OK",
                            encrypted,
                            extraHeaders = mapOf("X-VaultKeep-Version" to versionSha)
                        )
                    }
                }
                method == "PUT" && path == "/vault" -> {
                    val decrypted = try {
                        LanTransportCrypto.decrypt(pairingCode, body)
                    } catch (e: Exception) {
                        reply(400, "Bad Request", "解密失败：${e.message}".toByteArray(Charsets.UTF_8))
                        return
                    }
                    if (!KeyFileGenerator.hasValidKdbxMagic(decrypted)) {
                        reply(400, "Bad Request", "非法 KDBX 数据".toByteArray(Charsets.UTF_8))
                        return
                    }
                    val expectedVersion = headers["x-vaultkeep-if-match"]?.trim()?.takeIf { it.isNotBlank() }
                    val ifNoneMatch = headers["x-vaultkeep-if-none-match"]?.trim()
                    if (expectedVersion == null && ifNoneMatch != "*") {
                        reply(428,
                            "Precondition Required",
                            "缺少版本前置条件头（X-VaultKeep-If-Match 或 X-VaultKeep-If-None-Match: *），拒绝盲覆盖".toByteArray(Charsets.UTF_8)
                        )
                        return
                    }
                    // 空字符串 "" 作为哨兵表示客户端声明 X-VaultKeep-If-None-Match: *（仅允许目标尚不存在时首次创建）
                    val preconditionSentinel = expectedVersion ?: ""
                    try {
                        if (onReceiveMergedVaultBytesChecked != null) {
                            onReceiveMergedVaultBytesChecked.invoke(decrypted, preconditionSentinel)
                        } else {
                            val currentBytes = onProvideVaultBytes()
                            val currentSha = currentBytes?.let { LanTransportCrypto.sha256Hex(it) }
                            if (preconditionSentinel.isEmpty()) {
                                if (currentSha != null) {
                                    throw LanVersionConflictException("接收端已存在密码库（当前 $currentSha），拒绝首次创建覆盖")
                                }
                            } else {
                                if (currentSha == null || currentSha != preconditionSentinel) {
                                    throw LanVersionConflictException("对端密码库版本已变更（期望 $preconditionSentinel，当前 ${currentSha ?: "空"}）")
                                }
                            }
                            onReceiveMergedVaultBytes(decrypted)
                        }
                        val newVersionSha = LanTransportCrypto.sha256Hex(decrypted)
                        reply(200,
                            "OK",
                            "SYNCED".toByteArray(Charsets.UTF_8),
                            extraHeaders = mapOf("X-VaultKeep-Version" to newVersionSha)
                        )
                    } catch (e: LanVersionConflictException) {
                        reply(412, "Precondition Failed", "SYNC_CONFLICT: ${e.message}".toByteArray(Charsets.UTF_8))
                    } catch (e: Exception) {
                        reply(409, "Conflict", "接收端拒绝或落盘失败：${e.message}".toByteArray(Charsets.UTF_8))
                    }
                }
                else -> {
                    reply(404, "Not Found", ByteArray(0))
                }
            }
        }
    }

    private fun readHeaders(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            baos.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                else -> 0
            }
            if (matched == 4) break
            if (baos.size() > 16 * 1024) return null
        }
        return baos.toString(Charsets.UTF_8.name()).trim()
    }

    private fun readExactBytes(input: BufferedInputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val read = input.read(buf, offset, len - offset)
            if (read == -1) break
            offset += read
        }
        return if (offset == len) buf else buf.copyOf(offset)
    }

    private fun writeHttp(
        output: java.io.OutputStream,
        status: Int,
        reason: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val header = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("Content-Length: ${body.size}\r\n")
            extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }
}

/**
 * 局域网 Wi-Fi 直连同步客户端（实现统一的 SyncProvider 接口）。
 */
class LanSyncProvider(
    private val host: String,
    private val port: Int,
    private val pairingCode: String,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
) : SyncProvider {

    override val providerName: String = "局域网 Wi-Fi 直连同步"
    private val octetStream = "application/octet-stream".toMediaType()

    private fun baseUrl(): String {
        val cleanHost = host.trim()
        require(cleanHost.matches(Regex("[a-zA-Z0-9.-]+")) && port in 1..65535) { "请输入有效的局域网地址和端口" }
        LanTransportCrypto.requireCode(pairingCode.trim())
        return "http://$cleanHost:$port"
    }

    private val transport = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()

    private fun exchange(request: Request, payload: ByteArray = ByteArray(0)): Response {
        require(payload.size <= LanTransportCrypto.LIMIT)
        val nonce = LanTransportCrypto.generatePairingCode()
        val hash = LanTransportCrypto.sha256Hex(payload)
        val code = pairingCode.trim()
        val proof = LanTransportCrypto.proof(code, "request", nonce, request.method, request.url.encodedPath,
            request.header("X-VaultKeep-If-Match").orEmpty(), request.header("X-VaultKeep-If-None-Match").orEmpty(),
            payload.size.toString(), hash)
        val signed = request.newBuilder().header("X-VaultKeep-Nonce", nonce)
            .header("X-VaultKeep-Digest", hash).header("X-VaultKeep-Token", proof).build()
        transport.newCall(signed).execute().use { response ->
            if (response.code == 401) throw IOException("密钥错误或已过期，请重新配对")
            val body = requireNotNull(response.body)
            require(body.contentLength() in 0..LanTransportCrypto.LIMIT.toLong())
            val data = body.bytes()
            val expected = LanTransportCrypto.proof(code, "response", nonce, response.code.toString(),
                response.header("X-VaultKeep-Version").orEmpty(), LanTransportCrypto.sha256Hex(data))
            require(MessageDigest.isEqual(expected.toByteArray(), response.header("X-VaultKeep-Proof").orEmpty().toByteArray())) {
                "对端身份或响应校验失败，请确认两端已升级"
            }
            return response.newBuilder().body(data.toResponseBody()).build()
        }
    }

    override suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/ping")
                .get()
                .build()
            exchange(req).use { resp ->
                when (resp.code) {
                    200 -> "局域网配对连接成功（${host.trim()}:$port）"
                    401 -> throw IOException("配对密钥不正确，请核对对端屏幕显示的配对码")
                    else -> throw IOException("连接失败：HTTP ${resp.code}")
                }
            }
        }
    }

    override suspend fun download(): Result<RemoteVaultSnapshot?> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${baseUrl()}/vault")
                .get()
                .build()
            exchange(req).use { resp ->
                when (resp.code) {
                    404 -> null
                    200 -> {
                        val encrypted = resp.body?.bytes() ?: ByteArray(0)
                        val kdbxBytes = LanTransportCrypto.decrypt(pairingCode.trim(), encrypted)
                        val version = resp.header("X-VaultKeep-Version")?.takeIf { it.isNotBlank() }
                            ?: LanTransportCrypto.sha256Hex(kdbxBytes)
                        RemoteVaultSnapshot(bytes = kdbxBytes, etag = version)
                    }
                    401 -> throw IOException("配对码校验失败（HTTP 401）")
                    else -> throw IOException("局域网下载失败：HTTP ${resp.code}")
                }
            }
        }
    }

    override suspend fun upload(bytes: ByteArray, expectedEtag: String?): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            require(KeyFileGenerator.hasValidKdbxMagic(bytes)) { "拒绝发送非法的 KDBX 数据" }
            val encrypted = LanTransportCrypto.encrypt(pairingCode.trim(), bytes)
            val reqBuilder = Request.Builder()
                .url("${baseUrl()}/vault")
                .put(encrypted.toRequestBody(octetStream))
            if (!expectedEtag.isNullOrBlank()) {
                reqBuilder.header("X-VaultKeep-If-Match", expectedEtag)
            } else {
                reqBuilder.header("X-VaultKeep-If-None-Match", "*")
            }
            exchange(reqBuilder.build(), encrypted).use { resp ->
                when (resp.code) {
                    200 -> resp.header("X-VaultKeep-Version")?.takeIf { it.isNotBlank() }
                        ?: LanTransportCrypto.sha256Hex(bytes)
                    401 -> throw IOException("配对码校验失败（HTTP 401）")
                    412 -> throw IOException("SYNC_CONFLICT: 局域网对端密码库版本已变更，已暂停覆盖（HTTP 412）")
                    428 -> throw IOException("局域网对端要求版本前置条件头（HTTP 428）")
                    else -> {
                        val detail = resp.body?.string()?.take(200).orEmpty()
                        throw IOException("局域网推送失败：HTTP ${resp.code}" + if (detail.isNotBlank()) "（$detail）" else "")
                    }
                }
            }
        }
    }
}
