package com.vaultkeep.core.sync

import com.vaultkeep.core.crypto.KeyFileGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

class DeviceRevokedException(message: String) : IOException(message)

@Serializable
data class PrivatePairingBundle(
    val baseUrl: String,
    val tlsCertSha256Pin: String = "",
    val inviteCode: String,
    val vaultId: String = "",
    val expiresAt: Long = 0L
)

object PrivatePairingCodec {
    private const val PREFIX = "vaultkeep-pair://v1/"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    fun encode(bundle: PrivatePairingBundle): String {
        val raw = json.encodeToString(bundle).toByteArray(Charsets.UTF_8)
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    fun decode(rawInput: String): PrivatePairingBundle {
        val trimmed = rawInput.trim()
        require(trimmed.startsWith(PREFIX)) { "配对码格式无效，应以 $PREFIX 开头" }
        val bytes = Base64.getUrlDecoder().decode(trimmed.removePrefix(PREFIX))
        return json.decodeFromString(String(bytes, Charsets.UTF_8))
    }
}

@Serializable
data class PrivateServerInfo(
    val status: String = "",
    val serverId: String = "",
    val displayName: String = "",
    val apiMajor: Int = 1,
    val features: List<String> = emptyList()
)

@Serializable
data class PrivateVaultSummary(
    val workspaceId: String = "",
    val vaultId: String = "",
    val currentVersion: Long = 0L,
    val etag: String = "",
    val cipherSha256: String = "",
    val sizeBytes: Long = 0L,
    val updatedAt: Long = 0L
)

@Serializable
data class PrivateRedeemResponse(
    val serverId: String = "",
    val displayName: String = "",
    val deviceId: String = "",
    val workspaceId: String = "",
    val accessToken: String = "",
    val vaultId: String = "",
    val scope: String = "",
    val isAdmin: Boolean = false,
    val vaults: List<PrivateVaultSummary>? = emptyList()
) {
    val canManage: Boolean
        get() = isAdmin || scope.split(",").any { it.trim() == "manage" }
    val hasRoleInfo: Boolean
        get() = isAdmin || scope.isNotBlank()
}

@Serializable
data class PrivateCreateInviteResponse(
    val inviteCode: String = "",
    val expiresAt: Long = 0L,
    val vaultId: String = "",
    val grantManage: Boolean = false,
    val pairingBundle: String = ""
)

@Serializable
data class AuthorizedDeviceInfo(
    val deviceId: String = "",
    val workspaceId: String = "",
    val name: String = "",
    val platform: String = "",
    val scope: String = "",
    val allowedVaultId: String = "",
    val isAdmin: Boolean = false,
    val createdAt: Long = 0L,
    val lastSeenAt: Long = 0L,
    val revokedAt: Long? = null,
    val isCurrent: Boolean = false
) {
    val isRevoked: Boolean get() = revokedAt != null
    val canManage: Boolean get() = isAdmin || scope.split(",").any { it.trim() == "manage" }
    val hasRoleInfo: Boolean get() = isAdmin || scope.isNotBlank()
}

@Serializable
data class DevicesListResponse(
    val devices: List<AuthorizedDeviceInfo>? = emptyList(),
    val activeConnections: Int = 0,
    val currentDeviceIsAdmin: Boolean? = null
)

@Serializable
data class DeviceSyncReceipt(
    val deviceId: String = "",
    val name: String = "",
    val platform: String = "",
    val isCurrent: Boolean = false,
    val revokedAt: Long? = null,
    val lastSeenAt: Long = 0L,
    val ackedVersion: Long = 0L,
    val ackedEtag: String = "",
    val ackedAt: Long = 0L
) {
    val isRevoked: Boolean get() = revokedAt != null
}

@Serializable
data class ServerVersionHistoryItem(
    val version: Long = 0L,
    val etag: String = "",
    val sizeBytes: Long = 0L,
    val deviceId: String = "",
    val deviceName: String = "",
    val createdAt: Long = 0L
)

@Serializable
data class VaultSyncStatusResponse(
    val vaultId: String = "",
    val currentVersion: Long = 0L,
    val etag: String = "",
    val updatedAt: Long = 0L,
    val activeConnections: Int = 0,
    val devices: List<DeviceSyncReceipt>? = emptyList(),
    val recentVersions: List<ServerVersionHistoryItem>? = emptyList()
)

@Serializable
private data class AckVersionPayload(
    val version: Long,
    val etag: String
)

@Serializable
data class PrivateVaultEvent(
    val type: String = "",
    val vaultId: String = "",
    val version: Long = 0L,
    val etag: String = "",
    val sourceDeviceId: String = "",
    val eventId: String = "",
    val timestamp: Long = 0L
)

@Serializable
private data class RedeemRequestPayload(
    val inviteCode: String,
    val deviceName: String,
    val platform: String
)

@Serializable
private data class CreateInvitePayload(
    val deviceHint: String,
    val vaultId: String,
    val ttlSeconds: Long,
    val grantManage: Boolean = false
)

@Serializable
private data class RenameDevicePayload(
    val name: String
)

@Serializable
private data class UpdateDeviceRolePayload(
    val isAdmin: Boolean
)

@Serializable
data class DeviceRoleUpdateResponse(
    val deviceId: String = "",
    val roleUpdated: Boolean = false,
    val isAdmin: Boolean = false,
    val scope: String = "",
    val allowedVaultId: String = ""
)

@Serializable
private data class PurgeRevokedResponse(
    val purged: Int = 0
)

@Serializable
private data class PrivateErrorBody(
    val error: String = ""
)

/**
 * 方案 B（PRIVATE_SYNC_V1）客户端：
 * - 支持严格的 64 位自签名 TLS 证书 SHA-256 指纹锁定（同时保护 HTTPS REST 与 WSS WebSocket）；
 * - 完整支持 RFC 9110 条件请求（If-None-Match: * / If-Match）、Idempotency-Key 幂等键、X-Vault-Sha256 摘要校验；
 * - 完整支持一次性邀请码兑换、为新设备签发配对码、已授权设备列表与一键吊销；
 * - 完整支持 `/v1/events` WebSocket 实时事件推送（秒级同步 + 4401 吊销即时感知）。
 */
class PrivateSyncClient(
    private val baseUrl: String,
    private val accessToken: String,
    private val vaultId: String,
    private val tlsCertSha256Pin: String = "",
    client: OkHttpClient? = null
) : SyncProvider {

    override val providerName: String = "方案 B 实时同步服"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val octetStream = "application/octet-stream".toMediaType()

    private val httpClient: OkHttpClient = client ?: WebDavSyncProvider.buildClient(
        tlsCertSha256Pin = tlsCertSha256Pin,
        followRedirects = false,
        bypassSystemProxy = true
    )
        .newBuilder()
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    companion object {
        private val staticJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }
        private val staticJsonMedia = "application/json; charset=utf-8".toMediaType()

        fun parseVersionFromEtag(etag: String?): Long {
            if (etag.isNullOrBlank()) return 0L
            val clean = etag.trim().trim('"').removePrefix("W/").trim('"')
            val match = Regex("^v(\\d+)").find(clean) ?: return 0L
            return match.groupValues[1].toLongOrNull() ?: 0L
        }

        internal fun validatePrivateServerUrl(rawUrl: String): String = checkedSyncBase(rawUrl)

        suspend fun redeemInvite(
            baseUrl: String,
            tlsCertSha256Pin: String,
            inviteCode: String,
            deviceName: String,
            platform: String,
            client: OkHttpClient? = null
        ): Result<PrivateRedeemResponse> = withContext(Dispatchers.IO) {
            runCatching {
                val cleanUrl = validatePrivateServerUrl(baseUrl)
                val http = client ?: WebDavSyncProvider.buildClient(
                    tlsCertSha256Pin = tlsCertSha256Pin,
                    followRedirects = false,
                    bypassSystemProxy = true
                )
                val body = staticJson.encodeToString(
                    RedeemRequestPayload(
                        inviteCode = inviteCode.trim(),
                        deviceName = deviceName.trim().ifBlank { "VaultKeep 设备" },
                        platform = platform
                    )
                ).toRequestBody(staticJsonMedia)
                val req = Request.Builder()
                    .url("$cleanUrl/v1/pairings/redeem")
                    .post(body)
                    .build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val err = runCatching { staticJson.decodeFromString<PrivateErrorBody>(raw).error }.getOrDefault(raw)
                        throw IOException("配对失败（HTTP ${resp.code}）：${err.ifBlank { resp.message }}")
                    }
                    staticJson.decodeFromString<PrivateRedeemResponse>(raw)
                }
            }
        }
    }

    private fun cleanBase(): String = validatePrivateServerUrl(baseUrl)

    private fun effectiveVaultId(): String = vaultId.trim().ifBlank { "vault_default" }

    private fun Request.Builder.withBearer(): Request.Builder {
        require(accessToken.isNotBlank()) { "本机尚未配对授权，请先使用邀请配对码完成授权" }
        header("Authorization", "Bearer ${accessToken.trim()}")
        header("User-Agent", "VaultKeep/1.2")
        return this
    }

    override suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val infoReq = Request.Builder().url("${cleanBase()}/v1/info").get().build()
            val info = httpClient.newCall(infoReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("服务器信息获取失败：HTTP ${resp.code}")
                json.decodeFromString<PrivateServerInfo>(resp.body?.string().orEmpty())
            }
            val devReq = Request.Builder().url("${cleanBase()}/v1/devices").withBearer().get().build()
            val devList = httpClient.newCall(devReq).execute().use { resp ->
                if (resp.code == 401) throw DeviceRevokedException("本机设备授权已被吊销或失效，请重新配对")
                if (!resp.isSuccessful) throw IOException("设备鉴权校验失败：HTTP ${resp.code}")
                json.decodeFromString<DevicesListResponse>(resp.body?.string().orEmpty())
            }
            val activeCount = devList.devices.orEmpty().count { !it.isRevoked }
            "已连接「${info.displayName}」（v${info.apiMajor} · 在线连接 ${devList.activeConnections} · 已授权设备 $activeCount 台）"
        }
    }

    override suspend fun headEtag(): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${cleanBase()}/v1/vaults/${effectiveVaultId()}/content")
                .withBearer()
                .head()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                when (resp.code) {
                    404 -> null
                    401 -> throw DeviceRevokedException("设备授权已被吊销（HTTP 401）")
                    in 200..299 -> resp.header("ETag")
                    else -> throw IOException("HEAD 探测失败：HTTP ${resp.code}")
                }
            }
        }
    }

    override suspend fun download(): Result<RemoteVaultSnapshot?> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${cleanBase()}/v1/vaults/${effectiveVaultId()}/content")
                .withBearer()
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                when (resp.code) {
                    404 -> null
                    401 -> throw DeviceRevokedException("设备授权已被吊销（HTTP 401）")
                    in 200..299 -> {
                        val bytes = resp.body?.bytes() ?: ByteArray(0)
                        if (bytes.isEmpty()) throw IOException("远端密文为空，已中止拉取")
                        val expectedSha = resp.header("X-Vault-Sha256")?.lowercase()?.trim()
                        if (!expectedSha.isNullOrBlank()) {
                            val actualSha = sha256Hex(bytes)
                            if (actualSha != expectedSha) {
                                throw IOException("下载密文 SHA-256 校验失败，可能传输损坏")
                            }
                        }
                        RemoteVaultSnapshot(bytes = bytes, etag = resp.header("ETag"))
                    }
                    else -> throw IOException("下载远端版本失败：HTTP ${resp.code}")
                }
            }
        }
    }

    override suspend fun upload(bytes: ByteArray, expectedEtag: String?): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            require(KeyFileGenerator.hasValidKdbxMagic(bytes)) { "拒绝上传非法的 KDBX 数据" }
            val sha = sha256Hex(bytes)
            val idempotencyKey = UUID.randomUUID().toString()

            val reqBuilder = Request.Builder()
                .url("${cleanBase()}/v1/vaults/${effectiveVaultId()}/content")
                .withBearer()
                .header("X-Vault-Sha256", sha)
                .header("Idempotency-Key", idempotencyKey)
                .put(bytes.toRequestBody(octetStream))

            if (expectedEtag.isNullOrBlank()) {
                reqBuilder.header("If-None-Match", "*")
            } else {
                reqBuilder.header("If-Match", expectedEtag)
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                when (resp.code) {
                    200, 201 -> resp.header("ETag")
                    412 -> throw IllegalStateException("SYNC_CONFLICT: 服务器已有更新版本（HTTP 412），正在重新合并")
                    401 -> throw DeviceRevokedException("本机设备授权已被吊销（HTTP 401）")
                    413 -> throw IOException("密码库大小超出服务器单文件上限（HTTP 413）")
                    409 -> throw IOException("幂等键冲突（HTTP 409）")
                    else -> {
                        val err = runCatching { json.decodeFromString<PrivateErrorBody>(raw).error }.getOrDefault(raw)
                        throw IOException("上传失败（HTTP ${resp.code}）：${err.ifBlank { resp.message }}")
                    }
                }
            }
        }
    }

    suspend fun createDeviceInvite(
        deviceHint: String = "新设备",
        ttlSeconds: Long = 600,
        grantManage: Boolean = false
    ): Result<PrivateCreateInviteResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = json.encodeToString(
                CreateInvitePayload(
                    deviceHint = deviceHint.ifBlank { "新设备" },
                    vaultId = effectiveVaultId(),
                    ttlSeconds = ttlSeconds,
                    grantManage = grantManage
                )
            ).toRequestBody(jsonMedia)
            val req = Request.Builder()
                .url("${cleanBase()}/v1/pairings/create")
                .withBearer()
                .post(payload)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) throw DeviceRevokedException("本机设备授权已失效")
                if (!resp.isSuccessful) {
                    val err = runCatching { json.decodeFromString<PrivateErrorBody>(raw).error }.getOrDefault("")
                    throw IOException("生成新设备配对码失败（HTTP ${resp.code}）${if (err.isNotBlank()) "：$err" else ""}")
                }
                json.decodeFromString<PrivateCreateInviteResponse>(raw)
            }
        }
    }

    suspend fun listDevices(): Result<DevicesListResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${cleanBase()}/v1/devices")
                .withBearer()
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) throw DeviceRevokedException("本机设备授权已失效")
                if (!resp.isSuccessful) throw IOException("获取设备列表失败：HTTP ${resp.code}")
                json.decodeFromString<DevicesListResponse>(raw)
            }
        }
    }

    suspend fun revokeDevice(targetDeviceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${cleanBase()}/v1/devices/$targetDeviceId")
                .withBearer()
                .delete()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) throw DeviceRevokedException("本机设备授权已失效")
                if (!resp.isSuccessful) {
                    val err = runCatching { json.decodeFromString<PrivateErrorBody>(raw).error }.getOrDefault("")
                    throw IOException("吊销设备失败（HTTP ${resp.code}）${if (err.isNotBlank()) "：$err" else ""}")
                }
            }
        }
    }

    suspend fun renameDevice(targetDeviceId: String, newName: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = newName.trim()
            require(clean.isNotEmpty()) { "设备名称不能为空" }
            val body = json.encodeToString(RenameDevicePayload(name = clean)).toRequestBody(jsonMedia)
            val req = Request.Builder()
                .url("${cleanBase()}/v1/devices/$targetDeviceId")
                .withBearer()
                .patch(body)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) throw DeviceRevokedException("本机设备授权已失效")
                if (!resp.isSuccessful) {
                    val err = runCatching { json.decodeFromString<PrivateErrorBody>(raw).error }.getOrDefault("")
                    throw IOException("重命名设备失败（HTTP ${resp.code}）${if (err.isNotBlank()) "：$err" else ""}")
                }
            }
        }
    }

    suspend fun setDeviceAdminRole(targetDeviceId: String, isAdmin: Boolean): Result<DeviceRoleUpdateResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val body = json.encodeToString(UpdateDeviceRolePayload(isAdmin = isAdmin)).toRequestBody(jsonMedia)
            val req = Request.Builder()
                .url("${cleanBase()}/v1/devices/$targetDeviceId")
                .withBearer()
                .patch(body)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) throw DeviceRevokedException("本机设备授权已失效")
                if (!resp.isSuccessful) {
                    val err = runCatching { json.decodeFromString<PrivateErrorBody>(raw).error }.getOrDefault("")
                    throw IOException("调整设备权限失败（HTTP ${resp.code}）${if (err.isNotBlank()) "：$err" else ""}")
                }
                runCatching { json.decodeFromString<DeviceRoleUpdateResponse>(raw) }
                    .getOrDefault(DeviceRoleUpdateResponse(deviceId = targetDeviceId, roleUpdated = true, isAdmin = isAdmin))
            }
        }
    }

    suspend fun deleteDevice(targetDeviceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${cleanBase()}/v1/devices/$targetDeviceId?purge=true")
                .withBearer()
                .delete()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) throw DeviceRevokedException("本机设备授权已失效")
                if (!resp.isSuccessful) {
                    val err = runCatching { json.decodeFromString<PrivateErrorBody>(raw).error }.getOrDefault("")
                    throw IOException("删除设备失败（HTTP ${resp.code}）${if (err.isNotBlank()) "：$err" else ""}")
                }
            }
        }
    }

    suspend fun purgeRevokedDevices(
        deviceIds: List<String> = emptyList(),
        vaultIdFilter: String? = null
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val params = mutableListOf("revoked=true")
            val cleanIds = deviceIds.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            if (cleanIds.isNotEmpty()) {
                val joined = cleanIds.joinToString(",") { java.net.URLEncoder.encode(it, "UTF-8") }
                params += "ids=$joined"
            }
            val cleanVault = vaultIdFilter?.trim().orEmpty()
            if (cleanVault.isNotBlank()) {
                params += "vaultId=${java.net.URLEncoder.encode(cleanVault, "UTF-8")}"
            }
            val req = Request.Builder()
                .url("${cleanBase()}/v1/devices?${params.joinToString("&")}")
                .withBearer()
                .delete()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) throw DeviceRevokedException("本机设备授权已失效")
                if (!resp.isSuccessful) {
                    val err = runCatching { json.decodeFromString<PrivateErrorBody>(raw).error }.getOrDefault("")
                    throw IOException("清理已吊销设备失败（HTTP ${resp.code}）${if (err.isNotBlank()) "：$err" else ""}")
                }
                runCatching { json.decodeFromString<PurgeRevokedResponse>(raw).purged }.getOrDefault(0)
            }
        }
    }

    /**
     * 上报本机已拉取并验证落盘的版本确认回执，供多设备同步中心展示各端已确认版本（V128/V127）。
     */
    suspend fun ackVersion(version: Long, etag: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (version <= 0L) return@runCatching
            val body = json.encodeToString(AckVersionPayload(version = version, etag = etag)).toRequestBody(jsonMedia)
            val req = Request.Builder()
                .url("${cleanBase()}/v1/vaults/${effectiveVaultId()}/ack")
                .withBearer()
                .post(body)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code == 401) throw DeviceRevokedException("本机设备授权已失效")
                if (!resp.isSuccessful && resp.code != 404) {
                    throw IOException("上报版本回执失败：HTTP ${resp.code}")
                }
            }
        }
    }

    /**
     * 获取当前密码库的多设备同步状态总览（当前版本号、所有设备已确认版本及近期同步记录）。
     */
    suspend fun fetchVaultSyncStatus(): Result<VaultSyncStatusResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${cleanBase()}/v1/vaults/${effectiveVaultId()}/status")
                .withBearer()
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401) throw DeviceRevokedException("本机设备授权已失效")
                if (!resp.isSuccessful) throw IOException("获取同步中心状态失败：HTTP ${resp.code}")
                json.decodeFromString<VaultSyncStatusResponse>(raw)
            }
        }
    }

    /**
     * 建立 `/v1/events` 实时 WebSocket 推送连接（自动复用严格 SHA-256 证书指纹锁定）。
     */
    fun openEventSocket(
        onConnected: () -> Unit,
        onVaultUpdated: (PrivateVaultEvent) -> Unit,
        onDeviceRevoked: () -> Unit,
        onDisconnected: (String) -> Unit
    ): WebSocket {
        val base = cleanBase()
        val wsUrl = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://") + "/v1/events"
            else -> "ws://" + base.removePrefix("http://") + "/v1/events"
        }
        val req = Request.Builder()
            .url(wsUrl)
            .withBearer()
            .build()

        return httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onConnected()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val evt = json.decodeFromString<PrivateVaultEvent>(text)
                    if (evt.type == "vault.updated") {
                        onVaultUpdated(evt)
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (code == 4401) {
                    onDeviceRevoked()
                } else {
                    onDisconnected("连接关闭($code)")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 401) {
                    onDeviceRevoked()
                } else {
                    onDisconnected(t.message ?: "连接断开")
                }
            }
        })
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
