package com.vaultkeep.app.platform

import com.vaultkeep.core.importer.RawMicrosoftAuthAccount
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.imageio.ImageIO
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.filechooser.FileNameExtensionFilter

class DesktopPlatformBridge : PlatformBridge {
    override val platformName: String = "Windows 桌面端"
    override val isDesktop: Boolean = true
    override val supportsBiometric: Boolean = false

    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "VaultKeep-ClipboardCleaner").apply { isDaemon = true }
    }
    private val fileWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "VaultKeep-FileIO").apply { isDaemon = true }
    }
    private var clearTask: ScheduledFuture<*>? = null
    @Volatile
    private var lastCopiedSecret: String? = null

    private val random = SecureRandom()

    companion object {
        private const val SECRET_PREFIX = "enc:v1:"
        private const val LOCAL_KEY_FILE_NAME = ".local_secret.key"
        private const val KEYSTORE_DIR_NAME = ".keystore"
        private const val KEY_LENGTH_BYTES = 32
    }

    init {
        runCatching {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
        }
    }

    override fun defaultAppDataDir(): File {
        val dir = File(System.getProperty("user.home"), ".vaultkeep")
        dir.mkdirs()
        return dir
    }

    /**
     * 本机配置保护密钥的专属存放目录（与可随意迁移/拷贝的 ~/.vaultkeep 便携库数据彻底分离）：
     * - Windows：%LOCALAPPDATA%\VaultKeep\.keystore（不可漫游，不随用户目录同步）；
     * - macOS：~/Library/Application Support/VaultKeep/.keystore；
     * - Linux/其他：$XDG_DATA_HOME/vaultkeep/.keystore 或 ~/.local/share/vaultkeep/.keystore。
     */
    private fun localKeystoreDir(): File {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        val home = System.getProperty("user.home")
        val dir = when {
            os.contains("win") -> {
                val localAppData = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
                if (localAppData != null) {
                    File(File(localAppData, "VaultKeep"), KEYSTORE_DIR_NAME)
                } else {
                    // 无法定位 %LOCALAPPDATA% 时退回 XDG 风格本地数据目录
                    File(File(home, ".local/share/vaultkeep"), KEYSTORE_DIR_NAME)
                }
            }
            os.contains("mac") -> File(File(home, "Library/Application Support/VaultKeep"), KEYSTORE_DIR_NAME)
            else -> {
                val xdg = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
                    ?: File(home, ".local/share").absolutePath
                File(File(xdg, "vaultkeep"), KEYSTORE_DIR_NAME)
            }
        }
        return dir.apply { mkdirs() }
    }

    private fun legacyLocalKeyFile(): File = File(defaultAppDataDir(), LOCAL_KEY_FILE_NAME)

    private fun currentLocalKeyFile(): File = File(localKeystoreDir(), LOCAL_KEY_FILE_NAME)

    @Synchronized
    private fun getOrCreateLocalKey(create: Boolean = true): SecretKeySpec {
        val target = currentLocalKeyFile()
        return LocalProtectionKey.load(target, legacyLocalKeyFile(), create)
    }

    override fun protectLocalSecret(plaintext: String): String {
        if (plaintext.isEmpty()) return plaintext
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateLocalKey(), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val out = ByteArrayOutputStream(12 + ct.size).apply {
            write(iv)
            write(ct)
        }.toByteArray()
        return SECRET_PREFIX + Base64.getEncoder().encodeToString(out)
    }

    override fun unprotectLocalSecret(stored: String): String {
        if (!stored.startsWith(SECRET_PREFIX)) return stored
        return runCatching {
            val payload = Base64.getDecoder().decode(stored.removePrefix(SECRET_PREFIX))
            val iv = payload.copyOfRange(0, 12)
            val ct = payload.copyOfRange(12, payload.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateLocalKey(create = false), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrDefault("")
    }

    @Synchronized
    override fun copyToClipboard(label: String, text: String, isSensitive: Boolean, autoClearSeconds: Int) {
        runCatching {
            val clipboard = Toolkit.getDefaultToolkit().systemClipboard
            clipboard.setContents(StringSelection(text), null)
            clearTask?.cancel(false)
            lastCopiedSecret = if (isSensitive) text else null
            if (isSensitive && autoClearSeconds > 0) {
                clearTask = scheduler.schedule({
                    synchronized(this) {
                        if (lastCopiedSecret == text && clearIfStillMatching(text)) lastCopiedSecret = null
                    }
                }, autoClearSeconds.toLong(), TimeUnit.SECONDS)
            }
        }.getOrThrow()
    }

    @Synchronized
    override fun clearClipboardNow() {
        clearTask?.cancel(false)
        val expected = lastCopiedSecret ?: return
        if (clearIfStillMatching(expected)) lastCopiedSecret = null
    }

    private fun clearIfStillMatching(expected: String): Boolean = runCatching {
            val clipboard = Toolkit.getDefaultToolkit().systemClipboard
            if (clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
                val current = clipboard.getData(DataFlavor.stringFlavor) as? String
                if (current == expected) {
                    clipboard.setContents(StringSelection(""), null)
                }
            }
            true
        }.getOrDefault(false)

    override fun pickOpenFile(title: String, extensions: List<String>, onResult: (File?) -> Unit) {
        SwingUtilities.invokeLater {
            val chooser = JFileChooser(defaultAppDataDir()).apply {
                dialogTitle = title
                fileSelectionMode = JFileChooser.FILES_ONLY
                if (extensions.isNotEmpty()) {
                    fileFilter = FileNameExtensionFilter(
                        extensions.joinToString(", ") { "*.$it" },
                        *extensions.toTypedArray()
                    )
                }
            }
            val result = chooser.showOpenDialog(null)
            onResult(if (result == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null)
        }
    }

    override fun pickTransientImportFile(
        title: String,
        extensions: List<String>,
        onResult: (File?, cleanup: () -> Unit) -> Unit
    ) {
        // 桌面端直接只读访问用户原文件，不产生任何额外副本，也不删除用户原文件
        pickOpenFile(title, extensions) { file ->
            onResult(file) {}
        }
    }

    override fun pickSaveFile(title: String, defaultFileName: String, onResult: (File?) -> Unit) {
        SwingUtilities.invokeLater {
            val chooser = JFileChooser(defaultAppDataDir()).apply {
                dialogTitle = title
                selectedFile = File(defaultAppDataDir(), defaultFileName)
            }
            val result = chooser.showSaveDialog(null)
            onResult(if (result == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null)
        }
    }

    override fun saveBytesToPickedFile(
        kind: ExportKind,
        protectedFiles: List<File>,
        title: String,
        defaultFileName: String,
        bytesProvider: () -> ByteArray,
        onResult: (Boolean, String) -> Unit
    ) {
        pickSaveFile(title, defaultFileName) { selected ->
            if (selected == null) return@pickSaveFile onResult(false, "已取消导出")
            val dest = if (selected.extension.isBlank()) File(selected.parentFile, selected.name + "." + kind.extension) else selected
            val overwrite = dest.exists()
            if (overwrite && javax.swing.JOptionPane.showConfirmDialog(
                    null, dest.absolutePath + "\n文件已存在，确认替换？", "确认覆盖",
                    javax.swing.JOptionPane.YES_NO_OPTION, javax.swing.JOptionPane.WARNING_MESSAGE
                ) != javax.swing.JOptionPane.YES_OPTION) return@pickSaveFile onResult(false, "已取消导出")
            fileWorker.execute {
                val result = runCatching {
                    SafeExport.write(dest, kind, protectedFiles, overwrite, bytesProvider)
                }
                SwingUtilities.invokeLater {
                    result.onSuccess { onResult(true, it) }
                        .onFailure { onResult(false, "导出失败：${it.message}") }
                }
            }
        }
    }

    override fun importOfflineUpdate(expectedHash: String, onResult: (String) -> Unit) {
        pickOpenFile("选择新版 VaultKeep Windows 压缩包", listOf("zip")) { zip ->
            if (zip == null) return@pickOpenFile onResult("已取消更新")
            pickDirectory("选择新版存放目录（将创建独立子目录）") { target ->
                if (target == null) return@pickDirectory onResult("已取消更新")
                fileWorker.execute {
                    val message = runCatching {
                        val folder = OfflineUpdate.install(zip, expectedHash, target)
                        "新版已校验并解压到 ${folder.absolutePath}。请完全退出当前版本后打开新版。"
                    }.getOrElse { "更新失败：${it.message}" }
                    SwingUtilities.invokeLater { onResult(message) }
                }
            }
        }
    }

    override fun pickDirectory(title: String, onResult: (File?) -> Unit) {
        SwingUtilities.invokeLater {
            val chooser = JFileChooser(defaultAppDataDir()).apply {
                dialogTitle = title
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                isAcceptAllFileFilterUsed = false
            }
            val result = chooser.showOpenDialog(null)
            onResult(if (result == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null)
        }
    }

    override fun hasSavedBiometricUnlock(vaultPath: String): Boolean = false

    override fun enrollBiometricUnlock(
        vaultPath: String,
        masterPassword: String,
        onResult: (Boolean, String) -> Unit
    ) {
        onResult(false, "桌面端暂不启用硬件指纹解锁，请使用主密码（+ 密钥文件）解锁")
    }

    override fun authenticateBiometricUnlock(
        vaultPath: String,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        onError("桌面端不支持指纹解锁")
    }

    override fun clearBiometricUnlock(vaultPath: String) = Unit

    override fun decodeImagePixels(file: File): Result<DecodedImagePixels> = runCatching {
        val img = ImageIO.read(file)
            ?: throw IllegalArgumentException("无法读取图片（支持 PNG / JPG / BMP / GIF）：${file.name}")
        val w = img.width
        val h = img.height
        val pixels = IntArray(w * h)
        img.getRGB(0, 0, w, h, pixels, 0, w)
        DecodedImagePixels(w, h, pixels)
    }

    override fun readMicrosoftAuthenticatorSqlite(dbFile: File): Result<List<RawMicrosoftAuthAccount>> = runCatching {
        require(dbFile.exists()) { "SQLite 文件不存在：${dbFile.name}" }
        Class.forName("org.sqlite.JDBC")
        val jdbcUrl = "jdbc:sqlite:${dbFile.absolutePath}"
        DriverManager.getConnection(jdbcUrl).use { conn ->
            val columns = mutableSetOf<String>()
            conn.createStatement().use { st ->
                st.executeQuery("PRAGMA table_info(accounts)").use { rs ->
                    while (rs.next()) {
                        columns += rs.getString("name").lowercase()
                    }
                }
            }
            require("oath_secret_key" in columns) {
                "该 SQLite 数据库中未找到 Microsoft Authenticator 的 accounts.oath_secret_key 列"
            }
            val hasAccountType = "account_type" in columns
            val sql = if (hasAccountType) {
                "SELECT name, username, oath_secret_key, account_type FROM accounts"
            } else {
                "SELECT name, username, oath_secret_key, 0 AS account_type FROM accounts"
            }
            val rows = mutableListOf<RawMicrosoftAuthAccount>()
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    while (rs.next()) {
                        val secret = rs.getString(3)?.trim().orEmpty()
                        if (secret.isBlank()) continue
                        rows += RawMicrosoftAuthAccount(
                            name = rs.getString(1)?.trim().orEmpty(),
                            username = rs.getString(2)?.trim().orEmpty(),
                            secretKey = secret,
                            accountType = rs.getInt(4)
                        )
                    }
                }
            }
            rows
        }
    }

    override fun scanQrCodeFromCamera(prompt: String, onResult: (String?, String?) -> Unit) {
        DesktopQrScannerDialog.openCameraScanner(prompt, onResult)
    }

    override fun scanQrCodeFromScreen(onResult: (String?, String?) -> Unit) {
        DesktopQrScannerDialog.scanScreenInMemory(onResult)
    }
}
