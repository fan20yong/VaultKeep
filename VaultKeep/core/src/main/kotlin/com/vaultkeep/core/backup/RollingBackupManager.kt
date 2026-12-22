package com.vaultkeep.core.backup

import com.vaultkeep.core.crypto.KeyFileGenerator
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class BackupSnapshotInfo(
    val file: File,
    val sizeBytes: Long,
    val createdEpochMillis: Long
)

/**
 * 原子安全写入与滚动加密快照管理器：
 * 1. 按密码库隔离或归档滚动加密快照（按 SHA-256 去重），区分「同步」与「历史备份」；
 * 2. 写入新文件时先写 .tmp 并 fsync 落盘，再原子替换目标文件，防止异常断电导致密码库损坏；
 * 3. 恢复快照时强制先通过 validator 解密与身份核验（确认主密码/密钥文件/rootUuid 合法），失败则绝不改动现网库！
 */
class RollingBackupManager(
    private val backupDir: File,
    private val maxSnapshots: Int = 20
) {
    private val formatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS")
        .withZone(ZoneId.systemDefault())

    fun atomicWriteKdbx(targetFile: File, newBytes: ByteArray, createSnapshotBeforeOverwrite: Boolean = true) {
        require(KeyFileGenerator.hasValidKdbxMagic(newBytes)) {
            "拒绝写入无效的 KDBX 数据（魔数校验失败），保护现有密码库不被破坏"
        }
        targetFile.parentFile?.mkdirs()

        if (createSnapshotBeforeOverwrite && targetFile.exists() && targetFile.length() > 0) {
            createSnapshot(targetFile)
        }

        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp.${System.nanoTime()}")
        FileOutputStream(tmpFile).use { fos ->
            fos.write(newBytes)
            fos.flush()
            fos.fd.sync()
        }

        try {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            Files.move(
                tmpFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    fun createSnapshot(sourceFile: File, label: String = "auto"): File? {
        if (!sourceFile.exists() || sourceFile.length() == 0L) return null
        return createSnapshotFromBytes(sourceFile, sourceFile.readBytes(), label)
    }

    /** Preserve the exact encrypted remote original before replacing it during a key change. */
    fun createSnapshotFromBytes(sourceFile: File, bytes: ByteArray, label: String): File? {
        require(label.matches(Regex("[a-zA-Z0-9_-]+")))
        if (!KeyFileGenerator.hasValidKdbxMagic(bytes)) return null

        backupDir.mkdirs()
        val newHash = sha256Hex(bytes)

        val existing = listSnapshots()
        val latest = existing.firstOrNull()
        if (latest != null && sha256Hex(latest.file.readBytes()) == newHash) {
            return latest.file
        }

        val stamp = formatter.format(Instant.now())
        val baseName = sourceFile.nameWithoutExtension.ifBlank { "vault" }
        val dest = File(backupDir, "${baseName}_${label}_${stamp}.kdbx")
        dest.writeBytes(bytes)

        pruneOldSnapshots()
        return dest
    }

    fun listSnapshots(): List<BackupSnapshotInfo> {
        if (!backupDir.exists()) return emptyList()
        return backupDir.listFiles { file -> file.isFile && file.name.endsWith(".kdbx") }
            ?.map { BackupSnapshotInfo(it, it.length(), it.lastModified()) }
            ?.sortedByDescending { it.createdEpochMillis }
            ?: emptyList()
    }

    /**
     * 安全恢复快照：先执行 validator（例如完整解密并校验 rootGroupUuid），通过后才原子替换现网文件。
     * 若校验失败则抛出异常，现网文件字节保持原样不变！
     */
    fun <T> restoreSnapshotVerified(
        snapshotFile: File,
        targetVaultFile: File,
        validator: (ByteArray) -> T
    ): T {
        require(snapshotFile.exists()) { "备份文件不存在: ${snapshotFile.absolutePath}" }
        val bytes = snapshotFile.readBytes()
        require(KeyFileGenerator.hasValidKdbxMagic(bytes)) { "备份文件不是有效的 KDBX 格式" }
        val verified = validator(bytes)
        atomicWriteKdbx(targetVaultFile, bytes, createSnapshotBeforeOverwrite = true)
        return verified
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun pruneOldSnapshots() {
        val all = listSnapshots()
        if (all.size > maxSnapshots) {
            all.drop(maxSnapshots).forEach { it.file.delete() }
        }
    }
}
