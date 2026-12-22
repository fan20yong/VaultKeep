package com.vaultkeep.app.state

import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.theme.ThemePreference
import com.vaultkeep.core.autofill.SiteRule
import com.vaultkeep.core.bridge.LocalBrowserBridgeServer
import com.vaultkeep.core.model.SyncConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
enum class VaultCategory(val displayName: String, val filePrefix: String) {
    PERSONAL("个人生活密码库", "personal"),
    WORK("工作账号密码库", "work"),
    DEVOPS("服务器与开发环境", "devops"),
    AUTHENTICATOR_ONLY("独立 2FA 验证器库", "totp_vault"),
    OFFLINE_ARCHIVE("离线重要资料库", "offline_vault")
}

/**
 * 多密码库独立档案：每个库拥有独立路径、密钥文件、同步服务器配置、锁定策略、备份空间与恢复验真记录。
 */
@Serializable
data class VaultProfile(
    val id: String = "vp_" + UUID.randomUUID().toString().take(8),
    val name: String = "个人生活密码库",
    val category: VaultCategory = VaultCategory.PERSONAL,
    val vaultFilePath: String = "",
    val keyFilePath: String = "",
    val syncConfig: SyncConfig = SyncConfig(),
    val autoLockSeconds: Int = 180,
    val clipboardClearSeconds: Int = 30,
    val lastRecoveryVerifiedEpochMillis: Long? = null,
    val lastBackupTrialEpochMillis: Long? = null,
    val backupTrialRootUuid: String = ""
)

@Serializable
data class AppPreferences(
    val lastVaultPath: String = "",
    val lastKeyFilePath: String = "",
    val autoLockSeconds: Int = 180,
    val clipboardClearSeconds: Int = 30,
    val themeMode: String = ThemePreference.SYSTEM.name,
    val syncConfig: SyncConfig = SyncConfig(),
    val browserBridgeEnabled: Boolean = true,
    val browserBridgePort: Int = LocalBrowserBridgeServer.DEFAULT_PORT,
    val browserBridgeToken: String = "",
    val waitNextTotpPeriodWhenExpiring: Boolean = true,
    val minimizeToTrayOnClose: Boolean = true,
    val activeProfileId: String = "",
    val vaultProfiles: List<VaultProfile> = emptyList(),
    val siteRules: List<SiteRule> = emptyList(),
    val penalizeStalePasswords: Boolean = false,
    /** 邮箱取件网络代理；为空表示直连/跟随系统网络。可填 http(s)/socks5 代理地址。 */
    val mailboxProxyUrl: String = "",
    /** 邮箱取件默认拉取封数（1..200），支持用户自定义并持久化记住。 */
    val mailboxFetchLimit: Int = 20,
    val mailboxCacheDays: Int = 7,
    val mailboxAccountsWidth: Int = 296,
    val mailboxListPercent: Int = 47,
    val screenCaptureProtection: Boolean = true,
    val ignoredRiskRevisions: Map<String, String> = emptyMap(),
    val shortcutShowWindow: String = DesktopShortcutSpec.DEFAULT_SHOW,
    val shortcutQuickSearch: String = DesktopShortcutSpec.DEFAULT_SEARCH,
    val shortcutLockVault: String = DesktopShortcutSpec.DEFAULT_LOCK
)

data class ParsedDesktopShortcut(
    val ctrl: Boolean,
    val alt: Boolean,
    val shift: Boolean,
    val win: Boolean,
    val keyLabel: String,
    val vkCode: Int
) {
    val displayText: String
        get() = buildList {
            if (ctrl) add("Ctrl")
            if (alt) add("Alt")
            if (shift) add("Shift")
            if (win) add("Win")
            add(keyLabel)
        }.joinToString("+")

    val win32Modifiers: Int
        get() {
            var m = 0
            if (alt) m = m or 0x0001
            if (ctrl) m = m or 0x0002
            if (shift) m = m or 0x0004
            if (win) m = m or 0x0008
            return m
        }
}

object DesktopShortcutSpec {
    const val DEFAULT_SHOW = "Ctrl+Alt+V"
    const val DEFAULT_SEARCH = "Ctrl+Alt+F"
    const val DEFAULT_LOCK = "Ctrl+Alt+L"

    fun parse(raw: String): ParsedDesktopShortcut? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split("+").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        var ctrl = false
        var alt = false
        var shift = false
        var win = false
        var keyToken: String? = null
        for (p in parts) {
            when (p.lowercase()) {
                "ctrl", "control" -> ctrl = true
                "alt" -> alt = true
                "shift" -> shift = true
                "win", "meta", "super" -> win = true
                else -> {
                    if (keyToken != null) return null
                    keyToken = p.uppercase()
                }
            }
        }
        if (!(ctrl || alt || shift || win)) return null
        val key = keyToken ?: return null
        val vk = virtualKeyCodeFor(key) ?: return null
        val normalizedKey = if (key == "SPACEBAR") "SPACE" else key
        return ParsedDesktopShortcut(ctrl, alt, shift, win, normalizedKey, vk)
    }

    fun normalizeOrBlank(raw: String): String = parse(raw)?.displayText ?: ""

    fun displayOrDisabled(raw: String): String = parse(raw)?.displayText ?: "已关闭"

    fun virtualKeyCodeFor(keyUpper: String): Int? = when {
        keyUpper.length == 1 && keyUpper[0] in 'A'..'Z' -> keyUpper[0].code
        keyUpper.length == 1 && keyUpper[0] in '0'..'9' -> keyUpper[0].code
        keyUpper == "SPACE" || keyUpper == "SPACEBAR" -> 0x20
        keyUpper.startsWith("F") && keyUpper.length in 2..3 -> {
            val n = keyUpper.drop(1).toIntOrNull()
            if (n != null && n in 1..12) 0x6F + n else null
        }
        else -> null
    }
}

/**
 * 持久化应用偏好与多密码库档案，并对全部敏感凭据（含所有库档案的 WebDAV 密码与私人设备令牌）自动通过平台密钥加密落盘。
 */
class AppPreferencesStore(
    private val configFile: File,
    private val platformBridge: PlatformBridge
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun protectNonEmpty(s: String): String =
        if (s.isEmpty()) "" else platformBridge.protectLocalSecret(s)

    private fun unprotectNonEmpty(s: String): String =
        if (s.isEmpty()) "" else platformBridge.unprotectLocalSecret(s).also {
            if (it.isEmpty()) throw LocalKeyUnavailable()
        }

    private fun decryptSyncConfig(cfg: SyncConfig): SyncConfig = cfg.copy(
        webDavPassword = unprotectNonEmpty(cfg.webDavPassword),
        privateSyncAccessToken = unprotectNonEmpty(cfg.privateSyncAccessToken),
        lanPairingCode = unprotectNonEmpty(cfg.lanPairingCode),
        customHeaders = cfg.customHeaders.mapValues { (_, v) -> unprotectNonEmpty(v) }
    )

    private fun encryptSyncConfig(cfg: SyncConfig): SyncConfig = cfg.copy(
        webDavPassword = protectNonEmpty(cfg.webDavPassword),
        privateSyncAccessToken = protectNonEmpty(cfg.privateSyncAccessToken),
        lanPairingCode = protectNonEmpty(cfg.lanPairingCode),
        customHeaders = cfg.customHeaders.mapValues { (_, v) -> protectNonEmpty(v) }
    )

    private fun hasPlaintextSecrets(cfg: SyncConfig): Boolean =
        (cfg.webDavPassword.isNotEmpty() && !cfg.webDavPassword.startsWith("enc:v1:")) ||
            (cfg.privateSyncAccessToken.isNotEmpty() && !cfg.privateSyncAccessToken.startsWith("enc:v1:")) ||
            (cfg.lanPairingCode.isNotEmpty() && !cfg.lanPairingCode.startsWith("enc:v1:")) ||
            cfg.customHeaders.values.any { it.isNotEmpty() && !it.startsWith("enc:v1:") }

    private class LocalKeyUnavailable : Exception()
    private val history = PreferenceHistory(configFile)
    var recoveryProblem: String? = null
        private set
    val backupCount get() = history.files().size

    private fun decode(raw: AppPreferences): AppPreferences {
        require(raw.vaultProfiles.isNotEmpty() || raw.lastVaultPath.isNotBlank() || raw.browserBridgeToken.isNotEmpty())
        require(raw.vaultProfiles.map { it.id }.distinct().size == raw.vaultProfiles.size)
        require(raw.vaultProfiles.all { it.id.matches(Regex("[a-zA-Z0-9_-]+")) })
        return ensureDefaultProfile(raw.copy(
            syncConfig = decryptSyncConfig(raw.syncConfig),
            mailboxProxyUrl = unprotectNonEmpty(raw.mailboxProxyUrl),
            mailboxCacheDays = raw.mailboxCacheDays.coerceIn(0, 365),
            mailboxFetchLimit = raw.mailboxFetchLimit.coerceIn(1, 200),
            browserBridgeToken = unprotectNonEmpty(raw.browserBridgeToken),
            vaultProfiles = raw.vaultProfiles.map { it.copy(syncConfig = decryptSyncConfig(it.syncConfig)) }
        ))
    }

    @Synchronized
    fun load(): AppPreferences {
        recoveryProblem = null
        if (!configFile.exists() && backupCount == 0) return ensureDefaultProfile(AppPreferences())
        return runCatching {
            val text = configFile.readText()
            val raw = json.decodeFromString<AppPreferences>(text)
            val result = decode(raw)
            val legacy = hasPlaintextSecrets(raw.syncConfig) || raw.vaultProfiles.any { hasPlaintextSecrets(it.syncConfig) } ||
                listOf(raw.browserBridgeToken, raw.mailboxProxyUrl).any { it.isNotEmpty() && !it.startsWith("enc:v1:") }
            if (legacy || raw.vaultProfiles.isEmpty()) write(result, backup = !legacy)
            result
        }.getOrElse {
            recoveryProblem = if (it is LocalKeyUnavailable) "本机密钥无法解密配置。请先恢复原设备的密钥或切回原系统账户。"
                else "本地配置缺失、损坏或无法读取。请检查文件权限，或恢复最近的有效配置。"
            ensureDefaultProfile(AppPreferences())
        }
    }

    @Synchronized
    fun recover(reset: Boolean): AppPreferences? {
        if (recoveryProblem == null) return null
        val restored = if (reset) ensureDefaultProfile(AppPreferences()) else
            history.files().firstNotNullOfOrNull { runCatching { decode(json.decodeFromString<AppPreferences>(it.readText())) }.getOrNull() } ?: return null
        val result = restored.copy(browserBridgeToken = restored.browserBridgeToken.ifBlank {
            LocalBrowserBridgeServer.generateBridgeToken()
        })
        return runCatching {
            history.preserveOriginal()
            write(result, backup = false)
            recoveryProblem = null
            result
        }.getOrNull()
    }

    private fun ensureDefaultProfile(prefs: AppPreferences): AppPreferences {
        val defaultPath = prefs.lastVaultPath.ifBlank {
            File(platformBridge.defaultAppDataDir(), "personal.kdbx").absolutePath
        }
        if (prefs.vaultProfiles.isEmpty()) {
            val initial = VaultProfile(
                id = "vp_default",
                name = "个人生活密码库",
                category = VaultCategory.PERSONAL,
                vaultFilePath = defaultPath,
                keyFilePath = prefs.lastKeyFilePath,
                syncConfig = prefs.syncConfig,
                autoLockSeconds = prefs.autoLockSeconds,
                clipboardClearSeconds = prefs.clipboardClearSeconds
            )
            return prefs.copy(
                lastVaultPath = defaultPath,
                activeProfileId = initial.id,
                vaultProfiles = listOf(initial)
            )
        }
        val activeId = prefs.activeProfileId.takeIf { id -> prefs.vaultProfiles.any { it.id == id } }
            ?: prefs.vaultProfiles.first().id
        val active = prefs.vaultProfiles.first { it.id == activeId }
        return prefs.copy(
            activeProfileId = activeId,
            lastVaultPath = active.vaultFilePath.ifBlank { defaultPath },
            lastKeyFilePath = active.keyFilePath,
            syncConfig = active.syncConfig,
            autoLockSeconds = active.autoLockSeconds,
            clipboardClearSeconds = active.clipboardClearSeconds
        )
    }

    @Synchronized
    fun save(prefs: AppPreferences): Boolean {
        if (recoveryProblem != null) return false
        return runCatching { write(prefs, backup = true) }.isSuccess
    }

    private fun write(prefs: AppPreferences, backup: Boolean) {
        val protected = prefs.copy(
            syncConfig = encryptSyncConfig(prefs.syncConfig),
            mailboxProxyUrl = protectNonEmpty(prefs.mailboxProxyUrl),
            browserBridgeToken = protectNonEmpty(prefs.browserBridgeToken),
            vaultProfiles = prefs.vaultProfiles.map { it.copy(syncConfig = encryptSyncConfig(it.syncConfig)) }
        )
        val bytes = json.encodeToString(protected).toByteArray()
        if (backup && configFile.exists()) history.snapshot()
        history.replace(bytes)
    }
}
