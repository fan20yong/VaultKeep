package com.vaultkeep.core.sync

import com.vaultkeep.core.crypto.KeyFileGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * 本地目录 / 第三方同步盘目录同步器（适配 Syncthing、OneDrive 文件夹、SMB/NAS 挂载目录、U 盘等）。
 */
class LocalFolderSyncProvider(
    private val folderPath: String,
    private val fileName: String = "vault.kdbx"
) : SyncProvider {

    override val providerName: String = "本地文件夹同步"

    private fun targetFile(): File {
        val dir = File(folderPath.trim())
        val safeName = fileName.trim().ifBlank { "vault.kdbx" }
        return File(dir, safeName)
    }

    override suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(folderPath.trim())
            require(folderPath.isNotBlank()) { "请先填写本地同步目录路径" }
            if (!dir.exists()) {
                require(dir.mkdirs()) { "无法创建同步目录：${dir.absolutePath}" }
            }
            require(dir.isDirectory && dir.canWrite()) { "目录不可写：${dir.absolutePath}" }
            val target = targetFile()
            if (target.exists()) {
                "目录可用，检测到已有同步文件（${target.length()} 字节）"
            } else {
                "目录可用，首次同步将自动创建 ${target.name}"
            }
        }
    }

    override suspend fun headEtag(): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            val file = targetFile()
            if (!file.exists() || file.length() == 0L) null else sha256Hex(file.readBytes())
        }
    }

    override suspend fun download(): Result<RemoteVaultSnapshot?> = withContext(Dispatchers.IO) {
        runCatching {
            val file = targetFile()
            if (!file.exists() || file.length() == 0L) {
                return@runCatching null
            }
            val bytes = file.readBytes()
            RemoteVaultSnapshot(bytes = bytes, etag = sha256Hex(bytes))
        }
    }

    override suspend fun upload(bytes: ByteArray, expectedEtag: String?): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            require(KeyFileGenerator.hasValidKdbxMagic(bytes)) { "拒绝上传非法的 KDBX 数据" }
            val file = targetFile()
            val dir = file.parentFile ?: File(".")
            dir.mkdirs()

            // JVM 进程内互斥 + 跨进程 FileChannel 独占锁，严格保障目录条件写原子性（A08）
            synchronized(SyncCoordinator.lockForFile(file)) {
                val lockFile = File(dir, ".${file.name}.vaultkeep.lock")
                RandomAccessFile(lockFile, "rw").use { raf ->
                    raf.channel.lock().use {
                        if (expectedEtag == null) {
                            // 首次创建：若另一端已先创建非空文件，严禁静默覆盖
                            if (file.exists() && file.length() > 0L) {
                                throw IllegalStateException("SYNC_CONFLICT: 目标目录已出现其他设备新建的密码库，已拒绝覆盖")
                            }
                        } else {
                            // 条件更新：若文件在读取后被移走/删除或内容已被修改，严禁静默重建或覆盖
                            if (!file.exists() || file.length() == 0L) {
                                throw IllegalStateException("SYNC_CONFLICT: 目标密码库在读取后被移走或删除，已拒绝静默重建")
                            }
                            val currentHash = sha256Hex(file.readBytes())
                            if (currentHash != expectedEtag) {
                                throw IllegalStateException("SYNC_CONFLICT: 同步目录中的文件已被其他设备修改，请重新合并")
                            }
                        }

                        val tmp = File(dir, "${file.name}.sync.tmp.${System.nanoTime()}")
                        try {
                            FileOutputStream(tmp).use { fos ->
                                fos.write(bytes)
                                fos.flush()
                                fos.fd.sync()
                            }
                            if (expectedEtag == null) {
                                try {
                                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
                                } catch (_: Exception) {
                                    if (file.exists() && file.length() > 0L) {
                                        throw IllegalStateException("SYNC_CONFLICT: 目标目录在写入瞬间出现新建密码库，已拒绝覆盖")
                                    }
                                    Files.move(tmp.toPath(), file.toPath())
                                }
                            } else {
                                try {
                                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                                } catch (_: Exception) {
                                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                                }
                            }
                        } finally {
                            if (tmp.exists()) runCatching { tmp.delete() }
                        }
                        sha256Hex(bytes)
                    }
                }
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
