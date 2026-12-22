package com.vaultkeep.app.platform

import com.vaultkeep.core.importer.RawMicrosoftAuthAccount
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import java.io.File
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 内存会话桥接：仅在用户已解锁密码库时保留内存引用，供 Android AutofillService 安全匹配与自动保存；
 * 一旦上锁或切后台超时，立即置空释放。
 * 同时支持 Android 锁屏/被杀后台冷启动场景下由 AutofillAuthActivity 指纹解锁后安全接管并自动定时上锁。
 */
object InMemorySessionVault {
    data class AutoSavePayload(
        val title: String,
        val url: String,
        val androidPackage: String?,
        val username: String,
        val password: String
    )

    data class ExternalUnlockEvent(
        val vaultFilePath: String,
        val vault: VaultData,
        val credentials: VaultCredentials,
        val diskSha256: String
    )

    data class ExternalMutationEvent(
        val vaultFilePath: String,
        val vault: VaultData,
        val diskSha256: String,
        val pendingUploadCount: Int
    )

    private val currentVaultRef = AtomicReference<VaultData?>(null)
    private val autoSaveHandlerRef = AtomicReference<((AutoSavePayload) -> Boolean)?>(null)
    private val foregroundResumeHookRef = AtomicReference<(() -> Unit)?>(null)
    private val externalUnlockListenerRef = AtomicReference<((ExternalUnlockEvent) -> Boolean)?>(null)
    private val externalMutationListenerRef = AtomicReference<((ExternalMutationEvent) -> Unit)?>(null)
    private val idleLockCheckHookRef = AtomicReference<(() -> Unit)?>(null)
    private val controllerActiveProviderRef = AtomicReference<(() -> Boolean)?>(null)

    private val sessionGen = AtomicLong(0L)
    private val deadlineNanosRef = AtomicLong(0L)

    private val coldAutoLockScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "VaultKeep-AutofillAutoLock").apply { isDaemon = true }
    }
    private val coldAutoLockTaskRef = AtomicReference<ScheduledFuture<*>?>(null)

    fun update(vault: VaultData?) {
        sessionGen.incrementAndGet()
        if (vault == null) {
            cancelColdSessionAutoLock()
            deadlineNanosRef.set(0L)
        }
        currentVaultRef.set(vault)
    }

    fun setAutoSaveHandler(handler: ((AutoSavePayload) -> Boolean)?) {
        autoSaveHandlerRef.set(handler)
    }

    fun setForegroundResumeHook(hook: (() -> Unit)?) {
        foregroundResumeHookRef.set(hook)
    }

    fun setExternalUnlockListener(listener: ((ExternalUnlockEvent) -> Boolean)?) {
        externalUnlockListenerRef.set(listener)
    }

    fun setExternalMutationListener(listener: ((ExternalMutationEvent) -> Unit)?) {
        externalMutationListenerRef.set(listener)
    }

    fun setIdleLockCheckHook(hook: (() -> Unit)?) {
        idleLockCheckHookRef.set(hook)
    }

    fun setControllerActiveProvider(provider: (() -> Boolean)?) {
        controllerActiveProviderRef.set(provider)
    }

    fun refreshActivityDeadline(autoLockSeconds: Int) {
        if (currentVaultRef.get() == null) {
            deadlineNanosRef.set(0L)
            return
        }
        if (autoLockSeconds <= 0) {
            deadlineNanosRef.set(0L)
            return
        }
        deadlineNanosRef.set(System.nanoTime() + TimeUnit.SECONDS.toNanos(autoLockSeconds.toLong()))
    }

    fun notifyExternalUnlock(event: ExternalUnlockEvent): Boolean {
        return externalUnlockListenerRef.get()?.invoke(event) ?: false
    }

    fun notifyExternalMutation(event: ExternalMutationEvent) {
        externalMutationListenerRef.get()?.invoke(event)
    }

    fun scheduleColdSessionAutoLock(autoLockSeconds: Int) {
        cancelColdSessionAutoLock()
        if (autoLockSeconds <= 0) {
            deadlineNanosRef.set(0L)
            return
        }
        val gen = sessionGen.get()
        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(autoLockSeconds.toLong())
        deadlineNanosRef.set(deadlineNanos)
        val future = coldAutoLockScheduler.schedule({
            if (sessionGen.get() != gen) return@schedule
            val controllerUnlocked = controllerActiveProviderRef.get()?.invoke() == true
            val hook = idleLockCheckHookRef.get()
            if (controllerUnlocked && hook != null) {
                hook.invoke()
            } else {
                clearIfGeneration(gen)
            }
        }, autoLockSeconds.toLong(), TimeUnit.SECONDS)
        coldAutoLockTaskRef.set(future)
    }

    fun cancelColdSessionAutoLock() {
        coldAutoLockTaskRef.getAndSet(null)?.cancel(false)
    }

    fun notifyAppResumed() {
        foregroundResumeHookRef.get()?.invoke()
    }

    fun submitAutoSave(payload: AutoSavePayload): Boolean {
        if (enforceDeadlineIfExpired()) return false
        val handler = autoSaveHandlerRef.get() ?: return false
        return handler.invoke(payload)
    }

    fun currentVault(): VaultData? {
        if (enforceDeadlineIfExpired()) return null
        return currentVaultRef.get()
    }

    fun clear() {
        sessionGen.incrementAndGet()
        cancelColdSessionAutoLock()
        deadlineNanosRef.set(0L)
        currentVaultRef.set(null)
        autoSaveHandlerRef.set(null)
    }

    private fun clearIfGeneration(expectedGen: Long) {
        if (sessionGen.compareAndSet(expectedGen, expectedGen + 1)) {
            cancelColdSessionAutoLock()
            deadlineNanosRef.set(0L)
            currentVaultRef.set(null)
            autoSaveHandlerRef.set(null)
        }
    }

    private fun enforceDeadlineIfExpired(): Boolean {
        val deadline = deadlineNanosRef.get()
        if (deadline == 0L) return false
        if (System.nanoTime() < deadline) return false
        val controllerUnlocked = controllerActiveProviderRef.get()?.invoke() == true
        val hook = idleLockCheckHookRef.get()
        if (controllerUnlocked && hook != null) {
            hook.invoke()
        }
        // 只要此时仍已过期（例如 controller 仍处于锁定态，或 hook 仅异步投递），立刻清空内存态防止超时暴露
        if (deadlineNanosRef.get() == deadline && System.nanoTime() >= deadline) {
            clear()
        }
        return currentVaultRef.get() == null
    }

    fun isUnlocked(): Boolean {
        if (enforceDeadlineIfExpired()) return false
        return currentVaultRef.get() != null
    }

    /**
     * 严格区分网页与原生 App 身份匹配：
     * - 当存在 webDomain（浏览器/WebView 页面）时，**仅按域名匹配**，绝不允许浏览器自身包名（如 com.android.chrome）误命中无关账号；
     * - 仅当无 webDomain（原生 App 登录界面）时，才按 Android 应用包名精确匹配。
     */
    fun findMatchingEntries(webDomain: String?, appPackageName: String?): List<VaultEntry> {
        if (enforceDeadlineIfExpired()) return emptyList()
        val vault = currentVaultRef.get() ?: return emptyList()
        val normalizedDomain = webDomain?.lowercase()?.trim()?.removePrefix("www.")?.takeIf { it.isNotBlank() }
        val normalizedPkg = appPackageName?.lowercase()?.trim()?.takeIf { it.isNotBlank() }

        if (normalizedDomain != null) {
            return vault.activeEntries().filter { entry ->
                val entryHost = extractHost(entry.url.lowercase().trim())?.removePrefix("www.")
                if (entryHost != null && entryHost == normalizedDomain) return@filter true
                val associated = entry.customFields["associated_domains"]
                if (!associated.isNullOrBlank()) {
                    val allowed = associated
                        .split(',', ';', '\n', ' ')
                        .mapNotNull { extractHost(it.trim())?.removePrefix("www.") }
                    if (normalizedDomain in allowed) return@filter true
                }
                false
            }
        }

        if (normalizedPkg != null) {
            return vault.activeEntries().filter { entry ->
                val entryUrl = entry.url.lowercase().trim()
                val pkgField = entry.customFields["android_package"]?.lowercase()?.trim()
                pkgField == normalizedPkg || entryUrl == "androidapp://$normalizedPkg"
            }
        }

        return emptyList()
    }

    private fun extractHost(rawUrl: String): String? {
        if (rawUrl.isBlank()) return null
        return try {
            val normalized = if ("://" in rawUrl) rawUrl else "https://$rawUrl"
            URI(normalized).host?.lowercase()
        } catch (_: Exception) {
            null
        }
    }
}

data class DecodedImagePixels(
    val width: Int,
    val height: Int,
    val argbPixels: IntArray
)

/**
 * 平台能力抽象：屏蔽 Windows 桌面端与 Android 移动端在剪贴板、文件读写、本地加密存储、生物识别与系统自动填充上的差异。
 */
interface PlatformBridge {
    val platformName: String
    val isDesktop: Boolean
    val supportsBiometric: Boolean
    val supportsCameraScan: Boolean get() = true
    val supportsScreenQrScan: Boolean get() = isDesktop

    fun defaultAppDataDir(): File

    fun copyToClipboard(label: String, text: String, isSensitive: Boolean = true, autoClearSeconds: Int = 30)
    fun clearClipboardNow()

    fun pickOpenFile(title: String, extensions: List<String>, onResult: (File?) -> Unit)
    fun pickTransientImportFile(title: String, extensions: List<String>, onResult: (File?, cleanup: () -> Unit) -> Unit)
    fun pickSaveFile(title: String, defaultFileName: String, onResult: (File?) -> Unit)
    fun pickDirectory(title: String, onResult: (File?) -> Unit)
    fun importOfflineUpdate(expectedHash: String, onResult: (String) -> Unit) {}

    /**
     * 安全导出字节流到用户选定的目标位置（Android 直接写入 SAF OutputStream，无延时竞态）。
     */
    fun saveBytesToPickedFile(
        kind: ExportKind,
        protectedFiles: List<File>,
        title: String,
        defaultFileName: String,
        bytesProvider: () -> ByteArray,
        onResult: (Boolean, String) -> Unit
    )

    /**
     * 本机敏感配置加密/解密（Android 走 Keystore AES-GCM，桌面端走用户专属权限保护密钥 AES-GCM），
     * 避免 WebDAV 传输密码与浏览器桥接令牌明文落盘在 preferences.json 中。
     */
    fun protectLocalSecret(plaintext: String): String
    fun unprotectLocalSecret(stored: String): String

    fun hasSavedBiometricUnlock(vaultPath: String): Boolean
    fun enrollBiometricUnlock(vaultPath: String, masterPassword: String, onResult: (Boolean, String) -> Unit)
    fun authenticateBiometricUnlock(vaultPath: String, onSuccess: (String) -> Unit, onError: (String) -> Unit)
    fun clearBiometricUnlock(vaultPath: String)

    fun isSystemAutofillEnabled(): Boolean = false
    fun openSystemAutofillSettings(): Boolean = false

    /**
     * 将用户选中的本地图片文件解码为 ARGB 像素数组，供 ZXing 离线识别二维码（Google / 标准 2FA 二维码截图）。
     */
    fun decodeImagePixels(file: File): Result<DecodedImagePixels>

    /**
     * 原生只读解析 Microsoft Authenticator 导出的 `PhoneFactor` SQLite 数据库（accounts 表）。
     */
    fun readMicrosoftAuthenticatorSqlite(dbFile: File): Result<List<RawMicrosoftAuthAccount>>

    /**
     * 打开本机摄像头实时扫码（Android 走 CameraX 实时帧解析；Windows 走 Media Foundation 原生摄像头实时预览）。
     * 回调参数为 (decodedText, errorMessage)。
     */
    fun scanQrCodeFromCamera(prompt: String = "对准二维码自动识别", onResult: (String?, String?) -> Unit)

    /**
     * 桌面端内存级屏幕一键识码（不保存任何明文截图文件到磁盘）。
     */
    fun scanQrCodeFromScreen(onResult: (String?, String?) -> Unit) {
        onResult(null, "当前平台不支持屏幕直接识码，请使用摄像头扫码或选择二维码图片")
    }
}

enum class ExportKind(val extension: String, val description: String) {
    KEY_FILE("keyx", "明文独立密钥文件，请单独离线保存"),
    KDBX("kdbx", "加密密码库"),
    ENCRYPTED_TOTP("vk2fa", "加密 2FA 备份"),
    JSON("json", "明文 2FA 密钥，请妥善保管并在迁移后删除"),
    TXT("txt", "明文敏感数据，请妥善保管并在迁移后删除")
}
