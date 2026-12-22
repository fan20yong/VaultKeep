package com.vaultkeep.core.backup

import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.merge.VaultMerger
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.sync.VaultCodec
import java.io.File
import java.security.MessageDigest

enum class BackupCheckStatus(val label: String) {
    HEALTHY("完整可用"),
    CORRUPTED_MAGIC("文件损坏（非法 KDBX 头）"),
    DECRYPT_FAILED("主密码或密钥文件不匹配"),
    DIFFERENT_VAULT("属于另一个密码库（UUID 不一致）"),
    MISSING("文件不存在")
}

data class SnapshotIntegrityItem(
    val snapshot: BackupSnapshotInfo,
    val status: BackupCheckStatus,
    val entryCount: Int = 0,
    val totpCount: Int = 0,
    val sha256Short: String = "",
    val detail: String = ""
)

data class VaultIntegrityReport(
    val checkedAtEpochMillis: Long,
    val liveVaultHealthy: Boolean,
    val liveVaultStatus: BackupCheckStatus,
    val liveVaultSha256Short: String,
    val liveFormatVersion: String,
    val keyFilePresent: Boolean,
    val keyFileMatched: Boolean,
    val keyFileSha256Short: String,
    val totalSnapshots: Int,
    val healthySnapshots: Int,
    val snapshotResults: List<SnapshotIntegrityItem>
)

data class RecoveryDryRunResult(
    val success: Boolean,
    val fileName: String,
    val formatVersion: String = "",
    val vaultName: String = "",
    val rootGroupUuid: String = "",
    val entryCount: Int = 0,
    val totpCount: Int = 0,
    val groupCount: Int = 0,
    val lastModifiedEpochMillis: Long = 0L,
    val sha256Short: String = "",
    val errorMessage: String? = null
)

data class SnapshotEntryDiff(
    val entryUuid: String,
    val title: String,
    val username: String,
    val changedFields: List<String>,
    /** 快照中的条目原文，供差异预览展示改密时间等细节（F03），旧调用方无需传值。 */
    val snapshotEntry: VaultEntry? = null,
    /** 现网（当前密码库）中的条目原文，与 `snapshotEntry` 配对使用。 */
    val currentEntry: VaultEntry? = null
)

data class SnapshotDiffReport(
    val snapshotName: String,
    val entriesRestoredBySnapshot: List<VaultEntry>,
    val entriesLostIfRestored: List<VaultEntry>,
    val modifiedEntries: List<SnapshotEntryDiff>
) {
    val totalChanges: Int
        get() = entriesRestoredBySnapshot.size + entriesLostIfRestored.size + modifiedEntries.size
}

/**
 * 密码库恢复与体检引擎（纯只读验真，零写入、零上传）：
 * 1. 加密备份完整性与损坏检测（魔数 + 真解密 + rootGroupUuid 核验）；
 * 2. 密钥文件（.keyx）存在性与匹配检查；
 * 3. 模拟换机只读恢复预演（验证任意 .kdbx + .keyx + 主密码组合能否成功在新设备打开）；
 * 4. 历史快照与当前库的逐条字段级差异预览（不暴露明文密码）。
 */
object VaultRecoveryInspector {

    fun inspectVaultAndBackups(
        liveVaultFile: File,
        keyFile: File?,
        snapshots: List<BackupSnapshotInfo>,
        credentials: VaultCredentials,
        expectedRootUuid: String,
        codec: VaultCodec
    ): VaultIntegrityReport {
        val now = System.currentTimeMillis()
        val keyPresent = keyFile != null && keyFile.exists() && keyFile.length() > 0L
        val diskKeyBytes = if (keyPresent) runCatching { keyFile!!.readBytes() }.getOrNull() else null
        val keyShaShort = if (diskKeyBytes != null && diskKeyBytes.isNotEmpty()) sha256Short(diskKeyBytes) else ""

        val (liveHealthy, liveStatus, liveSha, liveFormat) = inspectSingleFile(
            liveVaultFile, credentials, expectedRootUuid, codec
        )

        // 真正从磁盘重新读取密钥文件字节并用其独立试解 liveVaultFile，避免只靠内存旧密钥得出假阳性
        val keyFileMatched = when {
            keyFile == null -> credentials.keyFileBytes == null || credentials.keyFileBytes.isEmpty()
            !keyPresent || diskKeyBytes == null || diskKeyBytes.isEmpty() -> false
            else -> {
                val diskKeyCreds = VaultCredentials(
                    masterPassword = credentials.masterPassword,
                    keyFileBytes = diskKeyBytes,
                    keyFileName = keyFile.name
                )
                inspectSingleFile(liveVaultFile, diskKeyCreds, expectedRootUuid, codec).healthy
            }
        }

        val snapResults = snapshots.map { snap ->
            val (ok, st, sha, _, decoded) = inspectSingleFileDetailed(snap.file, credentials, expectedRootUuid, codec)
            SnapshotIntegrityItem(
                snapshot = snap,
                status = st,
                entryCount = decoded?.activeEntries()?.size ?: 0,
                totpCount = decoded?.activeEntries()?.count { it.hasTotp } ?: 0,
                sha256Short = sha,
                detail = if (ok) "解密与身份验真通过" else st.label
            )
        }

        return VaultIntegrityReport(
            checkedAtEpochMillis = now,
            liveVaultHealthy = liveHealthy,
            liveVaultStatus = liveStatus,
            liveVaultSha256Short = liveSha,
            liveFormatVersion = liveFormat,
            keyFilePresent = keyPresent,
            keyFileMatched = keyFileMatched,
            keyFileSha256Short = keyShaShort,
            totalSnapshots = snapshots.size,
            healthySnapshots = snapResults.count { it.status == BackupCheckStatus.HEALTHY },
            snapshotResults = snapResults
        )
    }

    /**
     * 模拟换机只读恢复预演：绝对只读，不覆盖现用库，不触发同步。
     */
    fun dryRunRecovery(
        candidateFile: File,
        masterPassword: String,
        keyFile: File?,
        codec: VaultCodec
    ): RecoveryDryRunResult {
        if (!candidateFile.exists() || candidateFile.length() == 0L) {
            return RecoveryDryRunResult(false, candidateFile.name, errorMessage = "目标备份文件不存在或为空")
        }
        val bytes = candidateFile.readBytes()
        if (!KeyFileGenerator.hasValidKdbxMagic(bytes)) {
            return RecoveryDryRunResult(false, candidateFile.name, errorMessage = "文件头校验失败：不是有效的 KDBX 加密库文件")
        }
        val formatVer = readKdbxVersion(bytes)
        val keyBytes = if (keyFile != null) {
            if (!keyFile.exists() || keyFile.length() == 0L) {
                return RecoveryDryRunResult(
                    false,
                    candidateFile.name,
                    errorMessage = "选中的密钥文件不存在或为空（0 字节）：${keyFile.name}"
                )
            }
            keyFile.readBytes()
        } else {
            null
        }
        val creds = VaultCredentials(masterPassword, keyBytes, keyFile?.name)
        return runCatching {
            val decoded = codec.decodeBytes(bytes, creds)
            val active = decoded.activeEntries()
            RecoveryDryRunResult(
                success = true,
                fileName = candidateFile.name,
                formatVersion = formatVer,
                vaultName = decoded.metadata.name,
                rootGroupUuid = decoded.rootGroupUuid,
                entryCount = active.size,
                totpCount = active.count { it.hasTotp },
                groupCount = decoded.groups.count { !it.isRecycleBin },
                lastModifiedEpochMillis = decoded.metadata.lastModifiedEpochMillis,
                sha256Short = sha256Short(bytes)
            )
        }.getOrElse { err ->
            RecoveryDryRunResult(
                success = false,
                fileName = candidateFile.name,
                formatVersion = formatVer,
                sha256Short = sha256Short(bytes),
                errorMessage = "解密验证失败（主密码或密钥文件不匹配）：${err.message}"
            )
        }
    }

    /**
     * 计算某份历史快照与当前现网密码库的精确差异预览。
     */
    fun computeSnapshotDiff(
        snapshotName: String,
        currentVault: VaultData,
        snapshotVault: VaultData
    ): SnapshotDiffReport {
        val currentMap = currentVault.activeEntries().associateBy { it.uuid }
        val snapMap = snapshotVault.activeEntries().associateBy { it.uuid }

        val restored = snapMap.values.filter { it.uuid !in currentMap }
        val lost = currentMap.values.filter { it.uuid !in snapMap }
        val modified = mutableListOf<SnapshotEntryDiff>()

        for ((uuid, curEntry) in currentMap) {
            val snapEntry = snapMap[uuid] ?: continue
            if (!curEntry.hasSameContentAs(snapEntry)) {
                modified += SnapshotEntryDiff(
                    entryUuid = uuid,
                    title = curEntry.title.ifBlank { snapEntry.title },
                    username = curEntry.username.ifBlank { snapEntry.username },
                    changedFields = VaultMerger.diffEntryFields(curEntry, snapEntry),
                    snapshotEntry = snapEntry,
                    currentEntry = curEntry
                )
            }
        }

        return SnapshotDiffReport(
            snapshotName = snapshotName,
            entriesRestoredBySnapshot = restored,
            entriesLostIfRestored = lost,
            modifiedEntries = modified
        )
    }

    private data class FileInspection(
        val healthy: Boolean,
        val status: BackupCheckStatus,
        val shaShort: String,
        val formatVer: String,
        val decoded: VaultData? = null
    )

    private fun inspectSingleFile(
        file: File,
        creds: VaultCredentials,
        expectedRootUuid: String,
        codec: VaultCodec
    ): FileInspection = inspectSingleFileDetailed(file, creds, expectedRootUuid, codec)

    private fun inspectSingleFileDetailed(
        file: File,
        creds: VaultCredentials,
        expectedRootUuid: String,
        codec: VaultCodec
    ): FileInspection {
        if (!file.exists() || file.length() == 0L) {
            return FileInspection(false, BackupCheckStatus.MISSING, "", "")
        }
        val bytes = file.readBytes()
        val sha = sha256Short(bytes)
        if (!KeyFileGenerator.hasValidKdbxMagic(bytes)) {
            return FileInspection(false, BackupCheckStatus.CORRUPTED_MAGIC, sha, "无效格式")
        }
        val fmt = readKdbxVersion(bytes)
        val decoded = runCatching { codec.decodeBytes(bytes, creds) }.getOrNull()
            ?: return FileInspection(false, BackupCheckStatus.DECRYPT_FAILED, sha, fmt)
        if (decoded.rootGroupUuid != expectedRootUuid) {
            return FileInspection(false, BackupCheckStatus.DIFFERENT_VAULT, sha, fmt, decoded)
        }
        return FileInspection(true, BackupCheckStatus.HEALTHY, sha, fmt, decoded)
    }

    private fun readKdbxVersion(bytes: ByteArray): String {
        if (bytes.size < 12) return "KDBX"
        val minor = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
        val major = (bytes[10].toInt() and 0xFF) or ((bytes[11].toInt() and 0xFF) shl 8)
        return "KDBX $major.$minor"
    }

    private fun sha256Short(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
            .take(16)
}
