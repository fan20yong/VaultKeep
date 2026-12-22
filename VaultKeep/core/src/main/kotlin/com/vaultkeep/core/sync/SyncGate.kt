package com.vaultkeep.core.sync

import com.vaultkeep.core.model.SyncConfig
import com.vaultkeep.core.model.SyncMode
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

enum class SyncIntent { AUTOMATIC, MANUAL }
enum class SyncDirection { PUSH, PULL, BIDIRECTIONAL }

enum class SyncGateDecision {
    REVOKED,
    STALE_SESSION,
    UNCONFIGURED,
    DISABLED,
    MANUAL_ONLY,
    WAIT_UNLOCK,
    ALLOW
}

data class SyncGateState(
    val syncEnabled: Boolean,
    val autoUpload: Boolean,
    val autoPull: Boolean,
    val configured: Boolean,
    val sameSessionGeneration: Boolean,
    val unlocked: Boolean,
    val revoked: Boolean = false
)

/**
 * 修正后的同步安全门禁（严格安全优先序）：
 * 1. 已吊销（REVOKED）与旧会话代次（STALE_SESSION）最先拦截，绝不被总开关 OFF 掩盖安全异常；
 * 2. 未配置 / 总开关关闭（DISABLED）连手动同步也一并拦截；
 * 3. 自动方向开关仅限制 AUTOMATIC，不阻塞显式 MANUAL 同步；
 * 4. 未解锁状态下绝不执行需解密合并的同步任务。
 */
object SyncGate {
    fun evaluate(state: SyncGateState, direction: SyncDirection, intent: SyncIntent): SyncGateDecision {
        if (state.revoked) return SyncGateDecision.REVOKED
        if (!state.sameSessionGeneration) return SyncGateDecision.STALE_SESSION
        if (!state.configured) return SyncGateDecision.UNCONFIGURED
        if (!state.syncEnabled) return SyncGateDecision.DISABLED
        if (intent == SyncIntent.AUTOMATIC) {
            val allowed = when (direction) {
                SyncDirection.PUSH -> state.autoUpload
                SyncDirection.PULL -> state.autoPull
                SyncDirection.BIDIRECTIONAL -> state.autoUpload || state.autoPull
            }
            if (!allowed) return SyncGateDecision.MANUAL_ONLY
        }
        if (!state.unlocked) return SyncGateDecision.WAIT_UNLOCK
        return SyncGateDecision.ALLOW
    }
}

/** Offline, password-free configuration. A code can be imported on other devices until expiry. */
object SyncConfigShareCodec {
    @kotlinx.serialization.Serializable
    private data class Transfer(val expires: Long, val config: SyncConfig)
    private const val PREFIX = "vaultkeep-sync://v2/"
    private const val TTL = 5 * 60_000L
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private val random = SecureRandom()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun generatePin(): String = LanTransportCrypto.generatePairingCode()

    fun encode(config: SyncConfig, pin: String): String {
        LanTransportCrypto.requireCode(pin.trim())
        val sanitized = sanitizeForTransfer(config)
        val plain = json.encodeToString(Transfer(System.currentTimeMillis() + TTL, sanitized)).toByteArray(Charsets.UTF_8)
        val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { random.nextBytes(it) }
        val key = deriveKey(pin.trim(), salt)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plain)

        val out = ByteArrayOutputStream(SALT_LEN + IV_LEN + ct.size)
        out.write(salt)
        out.write(iv)
        out.write(ct)
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(out.toByteArray())
        return "$PREFIX$encoded"
    }

    /**
     * 严格按当前所选同步方式做白名单字段裁剪（P0-4 修复）：
     * - 方案 B 私人同步服严禁通过配置分享码导出（必须走一次性设备邀请码 `vaultkeep-pair://v1/...`）；
     * - 导出 WebDAV / 自建兼容模式时，彻底剥离其他渠道残留的私人设备令牌、设备 ID、局域网配对码和本地路径。
     */
    fun sanitizeForTransfer(config: SyncConfig): SyncConfig = when (config.mode) {
        SyncMode.WEBDAV, SyncMode.SELF_HOSTED_SERVER -> SyncConfig(
            mode = config.mode,
            webDavUrl = config.webDavUrl.takeIf { it.isNotBlank() }?.let(::checkedSyncBase).orEmpty(),
            webDavUsername = config.webDavUsername,
            webDavPassword = "",
            remoteFileName = config.remoteFileName,
            tlsCertSha256Pin = config.tlsCertSha256Pin,
            syncEnabled = false,
            autoSyncOnSave = config.autoSyncOnSave,
            autoPullOnUnlock = config.autoPullOnUnlock,
            autoUploadDebounceMillis = config.autoUploadDebounceMillis,
            foregroundPollSeconds = config.foregroundPollSeconds,
            androidPeriodicMinutes = config.androidPeriodicMinutes,
            wifiOnlyOnMetered = config.wifiOnlyOnMetered
        )
        SyncMode.PRIVATE_SYNC_V1 -> throw IllegalArgumentException(
            "方案 B 私人同步服采用单设备独立令牌，请使用「生成新设备配对码」，禁止通过通用配置码分享设备凭据"
        )
        SyncMode.LOCAL_ONLY -> throw IllegalArgumentException("纯本地离线模式无需导出同步配置")
        SyncMode.LOCAL_FOLDER -> SyncConfig(
            mode = SyncMode.LOCAL_FOLDER,
            remoteFileName = config.remoteFileName,
            syncEnabled = false,
            autoSyncOnSave = config.autoSyncOnSave,
            autoPullOnUnlock = config.autoPullOnUnlock,
            foregroundPollSeconds = config.foregroundPollSeconds
        )
        SyncMode.LAN_DIRECT -> throw IllegalArgumentException("局域网直连请直接使用对端屏幕显示的临时配对密钥")
    }

    fun decode(tokenString: String, pin: String): SyncConfig {
        val trimmed = tokenString.trim()
        require(trimmed.startsWith(PREFIX) && trimmed.length <= 32768) { "配置码已失效，请在新版设备上重新生成" }
        LanTransportCrypto.requireCode(pin.trim())
        val payload = Base64.getUrlDecoder().decode(trimmed.removePrefix(PREFIX))
        require(payload.size > SALT_LEN + IV_LEN + 16) { "同步配置码内容不完整" }
        val salt = payload.copyOfRange(0, SALT_LEN)
        val iv = payload.copyOfRange(SALT_LEN, SALT_LEN + IV_LEN)
        val ct = payload.copyOfRange(SALT_LEN + IV_LEN, payload.size)

        val key = deriveKey(pin.trim(), salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(ct)
        val transfer = json.decodeFromString<Transfer>(String(plain, Charsets.UTF_8))
        val now = System.currentTimeMillis()
        require(transfer.expires in (now + 1)..(now + TTL)) { "配置码已过期或设备时间不一致" }
        return sanitizeForTransfer(transfer.config)
    }

    private fun deriveKey(pin: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 60_000, 256)
        val keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(keyBytes, "AES")
    }
}
