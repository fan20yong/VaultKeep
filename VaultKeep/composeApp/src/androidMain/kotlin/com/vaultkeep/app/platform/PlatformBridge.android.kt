package com.vaultkeep.app.platform

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.view.autofill.AutofillManager
import androidx.fragment.app.FragmentActivity
import com.vaultkeep.app.security.BiometricKeystoreManager
import com.vaultkeep.core.importer.RawMicrosoftAuthAccount
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AndroidPlatformBridge(
    private val activity: FragmentActivity,
    private val launchOpenDocument: (Array<String>, (Uri?) -> Unit) -> Unit,
    private val launchCreateDocument: (String, (Uri?) -> Unit) -> Unit,
    private val launchQrScanner: (String, (String?, String?) -> Unit) -> Unit
) : PlatformBridge {

    override val platformName: String = "Android 客户端"
    override val isDesktop: Boolean = false

    private val biometricManager = BiometricKeystoreManager(activity)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var clearRunnable: Runnable? = null
    @Volatile
    private var lastCopiedSecret: String? = null

    companion object {
        private const val LOCAL_PREFS_ALIAS = "vaultkeep_local_prefs_aes_v1"
        private const val SECRET_PREFIX = "enc:v1:"
    }

    init {
        // 启动时清扫上次意外中断可能残留的瞬时明文导入缓存（P0-5 修复）
        runCatching {
            File(activity.cacheDir, "transient_imports").deleteRecursively()
        }
    }

    override val supportsBiometric: Boolean
        get() = biometricManager.isBiometricAvailable()

    override fun defaultAppDataDir(): File {
        val dir = File(activity.filesDir, "vaultkeep")
        dir.mkdirs()
        return dir
    }

    private fun getOrCreatePrefsKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(LOCAL_PREFS_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            LOCAL_PREFS_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    override fun protectLocalSecret(plaintext: String): String {
        if (plaintext.isEmpty()) return plaintext
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreatePrefsKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArrayOutputStream(iv.size + ct.size).apply {
            write(iv)
            write(ct)
        }.toByteArray()
        return SECRET_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun unprotectLocalSecret(stored: String): String {
        if (!stored.startsWith(SECRET_PREFIX)) return stored
        return runCatching {
            val combined = Base64.decode(stored.removePrefix(SECRET_PREFIX), Base64.NO_WRAP)
            val iv = combined.copyOfRange(0, 12)
            val ct = combined.copyOfRange(12, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreatePrefsKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrDefault("")
    }

    override fun copyToClipboard(label: String, text: String, isSensitive: Boolean, autoClearSeconds: Int) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(label, text)
        if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm.setPrimaryClip(clip)

        if (isSensitive) {
            clearRunnable?.let { mainHandler.removeCallbacks(it) }
            if (autoClearSeconds > 0) {
                lastCopiedSecret = text
                val r = Runnable { clearClipboardIfMatches(text) }
                clearRunnable = r
                mainHandler.postDelayed(r, autoClearSeconds * 1000L)
            } else {
                lastCopiedSecret = null
            }
        }
    }

    override fun clearClipboardNow() {
        clearRunnable?.let { mainHandler.removeCallbacks(it) }
        val expected = lastCopiedSecret ?: return
        clearClipboardIfMatches(expected)
        lastCopiedSecret = null
    }

    private fun clearClipboardIfMatches(expected: String) {
        runCatching {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val current = cm.primaryClip?.getItemAt(0)?.text?.toString()
            if (current == expected) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    cm.clearPrimaryClip()
                } else {
                    cm.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            }
        }
    }

    override fun pickOpenFile(title: String, extensions: List<String>, onResult: (File?) -> Unit) {
        launchOpenDocument(arrayOf("*/*")) { uri ->
            if (uri == null) {
                onResult(null)
                return@launchOpenDocument
            }
            ioExecutor.execute {
                val imported = copyUriToLocalStorage(uri, transient = false)
                mainHandler.post { onResult(imported) }
            }
        }
    }

    override fun pickTransientImportFile(
        title: String,
        extensions: List<String>,
        onResult: (File?, cleanup: () -> Unit) -> Unit
    ) {
        launchOpenDocument(arrayOf("*/*")) { uri ->
            if (uri == null) {
                onResult(null) {}
                return@launchOpenDocument
            }
            ioExecutor.execute {
                val imported = copyUriToLocalStorage(uri, transient = true)
                val cleanup: () -> Unit = {
                    runCatching { imported?.parentFile?.deleteRecursively() }
                }
                mainHandler.post { onResult(imported, cleanup) }
            }
        }
    }

    override fun pickSaveFile(title: String, defaultFileName: String, onResult: (File?) -> Unit) {
        val dest = File(defaultAppDataDir(), defaultFileName)
        onResult(dest)
    }

    /**
     * 修复 600ms 延迟竞态：拿到 SAF 目标 Uri 后直接在后台线程将字节写入 ContentResolver.openOutputStream(uri)，
     * 写完 flush 并确认成功后再回调。
     */
    override fun saveBytesToPickedFile(
        kind: ExportKind,
        protectedFiles: List<File>,
        title: String,
        defaultFileName: String,
        bytesProvider: () -> ByteArray,
        onResult: (Boolean, String) -> Unit
    ) {
        launchCreateDocument(defaultFileName) { uri ->
            if (uri == null) {
                onResult(false, "已取消导出")
                return@launchCreateDocument
            }
            ioExecutor.execute {
                runCatching {
                    val data = bytesProvider()
                    try {
                        val resolver = activity.contentResolver
                        val out = resolver.openOutputStream(uri, "wt")
                            ?: throw IllegalStateException("无法打开目标导出流")
                        out.use { stream -> stream.write(data); stream.flush() }
                        if (kind == ExportKind.KEY_FILE) {
                            checkNotNull(resolver.openInputStream(uri)).use { input ->
                                val copy = ByteArray(data.size)
                                try {
                                    java.io.DataInputStream(input).readFully(copy)
                                    check(input.read() == -1 && java.security.MessageDigest.isEqual(copy, data)) {
                                        "密钥副本回读失败，请重新备份"
                                    }
                                } finally { copy.fill(0) }
                            }
                        }
                        "已导出${kind.description}（${data.size} 字节）"
                    } finally { data.fill(0) }
                }.onSuccess { msg ->
                    mainHandler.post { onResult(true, msg) }
                }.onFailure { err ->
                    mainHandler.post { onResult(false, "导出失败：${err.message}") }
                }
            }
        }
    }

    override fun pickDirectory(title: String, onResult: (File?) -> Unit) {
        val syncDir = File(activity.getExternalFilesDir(null) ?: defaultAppDataDir(), "sync_folder")
        syncDir.mkdirs()
        onResult(syncDir)
    }

    override fun hasSavedBiometricUnlock(vaultPath: String): Boolean =
        biometricManager.hasEnrolledKey(vaultPath)

    override fun enrollBiometricUnlock(
        vaultPath: String,
        masterPassword: String,
        onResult: (Boolean, String) -> Unit
    ) {
        biometricManager.enroll(vaultPath, masterPassword, onResult)
    }

    override fun authenticateBiometricUnlock(
        vaultPath: String,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        biometricManager.authenticate(vaultPath, onSuccess, onError)
    }

    override fun clearBiometricUnlock(vaultPath: String) {
        biometricManager.clearEnrolledKey(vaultPath)
    }

    override fun isSystemAutofillEnabled(): Boolean {
        val afm = activity.getSystemService(AutofillManager::class.java) ?: return false
        return afm.hasEnabledAutofillServices()
    }

    override fun openSystemAutofillSettings(): Boolean {
        return runCatching {
            val intent = Intent(Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE).apply {
                data = Uri.parse("package:${activity.packageName}")
            }
            activity.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    override fun decodeImagePixels(file: File): Result<DecodedImagePixels> = runCatching {
        val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            ?: throw IllegalArgumentException("无法读取图片（支持 PNG / JPG / WebP）：${file.name}")
        try {
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            DecodedImagePixels(w, h, pixels)
        } finally {
            bitmap.recycle()
        }
    }

    override fun readMicrosoftAuthenticatorSqlite(dbFile: File): Result<List<RawMicrosoftAuthAccount>> = runCatching {
        require(dbFile.exists()) { "SQLite 文件不存在：${dbFile.name}" }
        val db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
        db.use { sqlite ->
            val columns = mutableSetOf<String>()
            sqlite.rawQuery("PRAGMA table_info(accounts)", null).use { c ->
                val nameCol = c.getColumnIndex("name")
                while (c.moveToNext()) {
                    if (nameCol >= 0) columns += c.getString(nameCol).lowercase()
                }
            }
            require("oath_secret_key" in columns) {
                "该 SQLite 数据库中未找到 Microsoft Authenticator 的 accounts.oath_secret_key 列"
            }
            val sql = if ("account_type" in columns) {
                "SELECT name, username, oath_secret_key, account_type FROM accounts"
            } else {
                "SELECT name, username, oath_secret_key, 0 FROM accounts"
            }
            val rows = mutableListOf<RawMicrosoftAuthAccount>()
            sqlite.rawQuery(sql, null).use { c ->
                while (c.moveToNext()) {
                    val secret = c.getString(2)?.trim().orEmpty()
                    if (secret.isBlank()) continue
                    rows += RawMicrosoftAuthAccount(
                        name = c.getString(0)?.trim().orEmpty(),
                        username = c.getString(1)?.trim().orEmpty(),
                        secretKey = secret,
                        accountType = c.getInt(3)
                    )
                }
            }
            rows
        }
    }

    override fun scanQrCodeFromCamera(prompt: String, onResult: (String?, String?) -> Unit) {
        launchQrScanner(prompt, onResult)
    }

    private fun copyUriToLocalStorage(uri: Uri, transient: Boolean): File? {
        return runCatching {
            val rawName = resolveDisplayName(uri) ?: "imported_${System.currentTimeMillis()}"
            val safeName = rawName.replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            val dest = if (transient) {
                // 瞬时导入文件仅写入 cacheDir 下随机临时目录，解析结束立即删除（P0-5 修复）
                val dir = File(File(activity.cacheDir, "transient_imports"), UUID.randomUUID().toString()).apply { mkdirs() }
                File(dir, safeName)
            } else {
                // 持久打开的库/密钥文件防同名覆盖（P0-3 修复）
                val importsDir = File(defaultAppDataDir(), "imported").apply { mkdirs() }
                var candidate = File(importsDir, safeName)
                if (candidate.exists()) {
                    val base = candidate.nameWithoutExtension
                    val ext = candidate.extension.takeIf { it.isNotBlank() }?.let { ".$it" }.orEmpty()
                    candidate = File(importsDir, "${base}_${UUID.randomUUID().toString().take(8)}$ext")
                }
                candidate
            }
            activity.contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            dest
        }.getOrNull()
    }

    private fun resolveDisplayName(uri: Uri): String? {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return cursor.getString(idx)
            }
        }
        return null
    }
}
