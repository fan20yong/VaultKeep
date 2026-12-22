package com.vaultkeep.core.sync

import com.vaultkeep.core.crypto.KeyFileGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Proxy
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * 标准 WebDAV / 自建 2C2G Caddy 零知识服务器同步器。
 *
 * 兼容：
 * - 坚果云 WebDAV
 * - 群晖 NAS / Nextcloud WebDAV
 * - 本项目 server/ 提供的阿里云 Ubuntu 22.04 2C2G 零知识同步服（支持 Tailscale 私网或自签名证书 SHA-256 指纹锁定）
 *
 * 防坑设计：
 * - 支持可选的 tlsCertSha256Pin：免备案直连公网 IP 的自签名 HTTPS 时，严格校验证书 DER 的 SHA-256 指纹，杜绝中间人攻击；
 * - 优先带 If-Match 做条件写入；若服务端返回 412 则明确向上报告并发冲突以触发重下合并；
 * - 若部分 WebDAV 服务端不支持 If-Match（返回 400/501），则降级为普通 PUT（同时依靠本地条目级合并与滚动快照兜底）。
 */
class WebDavSyncProvider(
    private val baseUrl: String,
    private val username: String,
    private val password: String,
    private val remoteFileName: String = "vault.kdbx",
    private val tlsCertSha256Pin: String = "",
    private val customHeaders: Map<String, String> = emptyMap(),
    override val providerName: String = "WebDAV 同步",
    client: OkHttpClient? = null
) : SyncProvider {

    private val client: OkHttpClient = client ?: buildClient(tlsCertSha256Pin)

    companion object {
        private val OCTET_STREAM = "application/octet-stream".toMediaType()

        fun buildClient(
            tlsCertSha256Pin: String = "",
            followRedirects: Boolean = false,
            bypassSystemProxy: Boolean = false
        ): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .followRedirects(followRedirects)
                .followSslRedirects(false)

            val rawPin = tlsCertSha256Pin.trim()
            if (bypassSystemProxy || rawPin.isNotEmpty()) {
                // 私人同步服 / 带自签证书指纹锁定的直连端点必须绕过全局系统代理，避免被代理节点中断 TLS 握手
                builder.proxy(Proxy.NO_PROXY)
            }
            if (rawPin.isNotEmpty()) {
                val normalizedPin = rawPin.replace(":", "").replace(" ", "").uppercase()
                require(normalizedPin.length == 64 && normalizedPin.all { it in '0'..'9' || it in 'A'..'F' }) {
                    "TLS 证书 SHA-256 指纹格式无效（需为 64 位十六进制字符），已阻止不安全连接"
                }
                val pinnedTrustManager = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) { throw CertificateException("该信任管理器只验证服务器证书") }
                    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                        val leaf = chain?.firstOrNull()
                            ?: throw CertificateException("服务端未提供 TLS 证书")
                        val actualSha256 = MessageDigest.getInstance("SHA-256")
                            .digest(leaf.encoded)
                            .joinToString("") { "%02X".format(it) }
                        if (actualSha256 != normalizedPin) {
                            throw CertificateException(
                                "TLS 证书 SHA-256 指纹不匹配！疑似中间人攻击。期望=$normalizedPin，实际=$actualSha256"
                            )
                        }
                    }

                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                }
                val sslContext = SSLContext.getInstance("TLS").apply {
                    init(null, arrayOf(pinnedTrustManager), SecureRandom())
                }
                builder.sslSocketFactory(sslContext.socketFactory, pinnedTrustManager)
                // 仅在启用精确证书指纹锁定时放宽自签名 IP 主机名检查（证书身份已由 256-bit 指纹强保证）
                builder.hostnameVerifier { _, session ->
                    val peerCert = session.peerCertificates.firstOrNull() as? X509Certificate ?: return@hostnameVerifier false
                    val actualSha256 = MessageDigest.getInstance("SHA-256")
                        .digest(peerCert.encoded)
                        .joinToString("") { "%02X".format(it) }
                    actualSha256 == normalizedPin
                }
            }
            return builder.build()
        }
    }

    private fun buildFileUrl(): String {
        val base = checkedSyncBase(baseUrl)
        if (base.endsWith(".kdbx", ignoreCase = true)) return base
        val file = remoteFileName.trim().ifBlank { "vault.kdbx" }.removePrefix("/")
        require(file.split('/').none { it.isBlank() || it == "." || it == ".." } &&
            file.none { it in "\\?#%" || it.isISOControl() }) { "请使用相对文件名" }
        return checkedSyncBase("$base/$file")
    }

    private fun Request.Builder.applyAuthAndHeaders(): Request.Builder {
        if (username.isNotBlank() || password.isNotBlank()) {
            header("Authorization", Credentials.basic(username, password, Charsets.UTF_8))
        }
        header("User-Agent", "VaultKeep/1.0")
        customHeaders.forEach { (k, v) ->
            if (k.isNotBlank()) header(k.trim(), v)
        }
        return this
    }

    override suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val fileUrl = buildFileUrl()
            val req = Request.Builder()
                .url(fileUrl)
                .head()
                .applyAuthAndHeaders()
                .build()

            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    in 200..299 -> {
                        val size = resp.header("Content-Length") ?: "未知"
                        "连接成功，远端已有密码库（大小：$size 字节）"
                    }
                    404 -> {
                        // 检查父目录是否存在（部分 WebDAV 在目标文件未创建时 HEAD 返回 404，属正常）
                        val parentUrl = fileUrl.substringBeforeLast("/") + "/"
                        val propReq = Request.Builder()
                            .url(parentUrl)
                            .method("PROPFIND", ByteArray(0).toRequestBody(null))
                            .header("Depth", "0")
                            .applyAuthAndHeaders()
                            .build()
                        client.newCall(propReq).execute().use { parentResp ->
                            when (parentResp.code) {
                                in 200..299, 207 -> "连接成功（目录有效，首次同步将自动上传密码库）"
                                401, 403 -> throw IOException("鉴权失败（HTTP ${parentResp.code}），请检查用户名/密码")
                                else -> "连接成功（远端尚无文件，首次同步将创建）"
                            }
                        }
                    }
                    401, 403 -> throw IOException("鉴权失败（HTTP ${resp.code}），请检查账号、应用专用密码或随机路径")
                    else -> throw IOException("服务端返回异常状态码：HTTP ${resp.code} ${resp.message}")
                }
            }
        }
    }

    override suspend fun headEtag(): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(buildFileUrl())
                .head()
                .applyAuthAndHeaders()
                .build()
            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    404 -> null
                    in 200..299 -> {
                        val etag = resp.header("ETag")?.takeIf { it.isNotBlank() }
                        etag ?: run {
                            val lm = resp.header("Last-Modified").orEmpty()
                            val cl = resp.header("Content-Length").orEmpty()
                            if (lm.isNotBlank() || cl.isNotBlank()) "$lm:$cl" else null
                        }
                    }
                    401, 403 -> throw IOException("WebDAV 鉴权失败（HTTP ${resp.code}）")
                    else -> throw IOException("HEAD 检查失败：HTTP ${resp.code}")
                }
            }
        }
    }

    override suspend fun download(): Result<RemoteVaultSnapshot?> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url(buildFileUrl())
                .get()
                .applyAuthAndHeaders()
                .build()

            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    404 -> null
                    in 200..299 -> {
                        val bytes = resp.body?.bytes() ?: ByteArray(0)
                        if (bytes.isEmpty()) {
                            throw IOException("远端密码库为空文件（0 字节），已中止同步以保护本地数据")
                        }
                        RemoteVaultSnapshot(
                            bytes = bytes,
                            etag = resp.header("ETag")
                        )
                    }
                    401, 403 -> throw IOException("WebDAV 鉴权失败（HTTP ${resp.code}）")
                    else -> throw IOException("下载远端密码库失败：HTTP ${resp.code} ${resp.message}")
                }
            }
        }
    }

    override suspend fun upload(bytes: ByteArray, expectedEtag: String?): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            require(KeyFileGenerator.hasValidKdbxMagic(bytes)) { "拒绝上传非法的 KDBX 数据" }
            val url = buildFileUrl()

            val builder = Request.Builder()
                .url(url)
                .put(bytes.toRequestBody(OCTET_STREAM))
                .applyAuthAndHeaders()

            // 严格条件写（A07）：首次创建强制带 If-None-Match: *，更新强制带 If-Match；绝不降级为无条件覆盖 PUT！
            if (!expectedEtag.isNullOrBlank()) {
                builder.header("If-Match", expectedEtag)
            } else {
                builder.header("If-None-Match", "*")
            }

            client.newCall(builder.build()).execute().use { resp ->
                val code = resp.code
                val etag = resp.header("ETag")
                when (code) {
                    in 200..299 -> etag
                    412 -> throw IllegalStateException("SYNC_CONFLICT: 远端密码库在同步期间被其他设备创建或更新（HTTP 412）")
                    400, 501 -> throw IOException("WebDAV 服务端不支持条件写前置校验（HTTP $code），已中止覆盖以保护远端数据")
                    401, 403 -> throw IOException("WebDAV 上传鉴权失败（HTTP $code）")
                    else -> throw IOException("WebDAV 上传失败（HTTP $code）")
                }
            }
        }
    }
}
