package com.vaultkeep.core.sync

import com.vaultkeep.core.merge.VaultMerger
import com.vaultkeep.core.model.EntryHistoryItem
import com.vaultkeep.core.model.VaultConflictRecord
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 零明文冲突指针：仅保存用于定位 KDBX 内部历史版本的非敏感索引与内容摘要，
 * 绝不持久化任何明文密码、账号、备注、网址或 2FA/OTP 自定义字段！
 */
@Serializable
data class PersistedConflictPointer(
    val id: String,
    val entryUuid: String,
    val title: String,
    val changedFields: List<String> = emptyList(),
    val detectedAtEpochMillis: Long = 0L,
    val localModifiedEpochMillis: Long = 0L,
    val localSnapshotSha256: String = "",
    val remoteModifiedEpochMillis: Long = 0L,
    val remoteSnapshotSha256: String = ""
)

data class LegacyConflictMigrationResult(
    val migratedCount: Int = 0,
    val legacyFilePresent: Boolean = false,
    val legacyFileCleaned: Boolean = false,
    val error: String? = null
)

data class ConflictLoadResult(
    val records: List<VaultConflictRecord> = emptyList(),
    val damagedFiles: List<File> = emptyList(),
    val warningMessage: String? = null
)

/**
 * 强固加密的每库冲突收件箱存储（v1.5.1 损坏原件保护版）：
 * 1. 解锁态传入 `VaultCredentials` 时，使用 PBKDF2-HMAC-SHA256 + AES-256-GCM（AAD 绑定 vaultUuid）
 *    将冲突记录全密文持久化至 `<uuid>.conflicts.vkenc`，临时文件全程只落盘密文；
 * 2. 严格区分「不存在 / 读取成功 / 读取失败（损坏或截断）」三种状态：
 *    - 一旦主加密文件读取失败，绝不覆写或删除损坏原件，原字节原样保留供取证或恢复；
 *    - 追加新冲突时写入独立加密溢出文件 `<uuid>.conflicts.overflow*.vkenc`，防止新冲突丢失也不覆盖旧损坏文件；
 *    - 移除冲突时跳过并保护损坏原件，向上抛出明确异常或返回告警；
 * 3. 无凭据双参调用仅持久化零敏感字段的 `PersistedConflictPointer`（`<uuid>.conflict-refs.json`）；
 * 4. 旧版明文 `*.conflicts.json` 迁移先加密写入并反向解密验真，验真通过后才零字节覆写删除旧文件，可中断幂等重试。
 */
class SyncConflictStore(private val dir: File) {

    companion object {
        private val MAGIC = byteArrayOf('V'.code.toByte(), 'K'.code.toByte(), 'C'.code.toByte(), '2'.code.toByte())
        private const val SALT_LEN = 16
        private const val IV_LEN = 12
        private const val TAG_BITS = 128
        private const val KDF_ITERATIONS = 100_000
        private val random = SecureRandom()
    }

    private sealed class EncryptedFileState {
        data object Missing : EncryptedFileState()
        data class Loaded(val records: List<VaultConflictRecord>) : EncryptedFileState()
        data class Unreadable(val file: File, val reason: String) : EncryptedFileState()
    }

    private val json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun safeId(vaultUuid: String): String =
        vaultUuid.trim().replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "default" }

    private fun encryptedFileFor(storageKey: String): File = File(dir, "${safeId(storageKey)}.conflicts.vkenc")

    private fun defaultOverflowFileFor(storageKey: String): File = File(dir, "${safeId(storageKey)}.conflicts.overflow.vkenc")

    private fun overflowFilesFor(storageKey: String): List<File> {
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val prefix = "${safeId(storageKey)}.conflicts.overflow"
        return dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".vkenc") }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    private fun pointerFileFor(storageKey: String): File = File(dir, "${safeId(storageKey)}.conflict-refs.json")

    private fun legacyPlaintextFileFor(storageKey: String): File = File(dir, "${safeId(storageKey)}.conflicts.json")

    /**
     * 一次性迁移旧版按纯 `vaultUuid` 存放的冲突收件箱文件至当前文件隔离键 `targetStorageKey`（B08 修复）：
     * - 仅当 `targetStorageKey != vaultUuid`、目标路径尚无任何冲突文件且旧版文件存在时执行；
     * - 原子迁移后旧版 `<vaultUuid>.*` 文件即被移除，后续打开同 `rootGroupUuid` 的其他副本文件绝不会再继承原库冲突队列。
     */
    @Synchronized
    fun claimLegacyStorageIfNeeded(
        vaultUuid: String,
        targetStorageKey: String,
        credentials: VaultCredentials? = null
    ): Boolean {
        if (targetStorageKey == vaultUuid) return false
        val targetHasAny = encryptedFileFor(targetStorageKey).exists() ||
            overflowFilesFor(targetStorageKey).isNotEmpty() ||
            pointerFileFor(targetStorageKey).exists()
        if (targetHasAny) return false

        val legacyPrimary = encryptedFileFor(vaultUuid)
        val legacyOverflows = overflowFilesFor(vaultUuid)
        val legacyPtr = pointerFileFor(vaultUuid)
        val legacyPlain = legacyPlaintextFileFor(vaultUuid)
        if (!legacyPrimary.exists() && legacyOverflows.isEmpty() && !legacyPtr.exists() && !legacyPlain.exists()) {
            return false
        }

        dir.mkdirs()
        var movedAny = false
        fun moveFileSafe(src: File, dst: File) {
            if (!src.exists() || !src.isFile) return
            try {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            movedAny = true
        }

        if (legacyPrimary.exists()) {
            moveFileSafe(legacyPrimary, encryptedFileFor(targetStorageKey))
        }
        val oldPrefix = "${safeId(vaultUuid)}.conflicts.overflow"
        val newPrefix = "${safeId(targetStorageKey)}.conflicts.overflow"
        for (ov in legacyOverflows) {
            val newName = ov.name.replaceFirst(oldPrefix, newPrefix)
            moveFileSafe(ov, File(dir, newName))
        }
        if (legacyPtr.exists()) {
            moveFileSafe(legacyPtr, pointerFileFor(targetStorageKey))
        }
        if (legacyPlain.exists()) {
            if (credentials != null) {
                val mig = migrateLegacyPlaintextIfNeeded(vaultUuid, credentials, storageKey = targetStorageKey)
                if (mig.migratedCount > 0 || mig.legacyFileCleaned) movedAny = true
            } else {
                moveFileSafe(legacyPlain, legacyPlaintextFileFor(targetStorageKey))
            }
        }
        return movedAny
    }

    private fun readEncryptedFileState(
        vaultUuid: String,
        file: File,
        credentials: VaultCredentials
    ): EncryptedFileState {
        if (!file.exists()) return EncryptedFileState.Missing
        val raw = runCatching { file.readBytes() }.getOrElse { err ->
            return EncryptedFileState.Unreadable(file, err.message ?: "读取失败")
        }
        if (raw.isEmpty()) {
            return EncryptedFileState.Unreadable(file, "加密冲突文件为空（可能写入被中断）")
        }
        return runCatching {
            EncryptedFileState.Loaded(decryptRecords(vaultUuid, raw, credentials))
        }.getOrElse { err ->
            EncryptedFileState.Unreadable(file, err.message ?: "认证解密失败（文件可能损坏或凭据不匹配）")
        }
    }

    /**
     * 详细加载冲突收件箱：明确区分正常记录与损坏/不可读文件，供 UI 层告警提示。
     */
    @Synchronized
    fun loadDetailed(
        vaultUuid: String,
        vault: VaultData? = null,
        credentials: VaultCredentials? = null,
        storageKey: String = vaultUuid
    ): ConflictLoadResult {
        val merged = mutableListOf<VaultConflictRecord>()
        val damaged = mutableListOf<File>()
        val reasons = mutableListOf<String>()

        if (credentials != null) {
            val encFiles = listOf(encryptedFileFor(storageKey)) + overflowFilesFor(storageKey)
            for (f in encFiles) {
                when (val st = readEncryptedFileState(vaultUuid, f, credentials)) {
                    is EncryptedFileState.Missing -> Unit
                    is EncryptedFileState.Loaded -> {
                        for (rec in st.records) {
                            if (!containsDuplicate(merged, rec)) merged += rec
                        }
                    }
                    is EncryptedFileState.Unreadable -> {
                        damaged += st.file
                        reasons += "${st.file.name}（${st.reason}）"
                    }
                }
            }
        }

        val ptrFile = pointerFileFor(storageKey)
        if (ptrFile.exists() && ptrFile.length() > 0L) {
            val pointers = runCatching {
                json.decodeFromString<List<PersistedConflictPointer>>(ptrFile.readText(Charsets.UTF_8))
            }.getOrDefault(emptyList())
            for (ptr in pointers) {
                if (merged.none { it.id == ptr.id || samePointer(it, ptr) }) {
                    merged += hydratePointer(ptr, vault)
                }
            }
        }

        val warning = if (damaged.isNotEmpty()) {
            "检测到 ${damaged.size} 份加密冲突记录文件无法解密或已损坏，已原样保留原文件防止覆盖：${reasons.joinToString("；")}"
        } else {
            null
        }
        return ConflictLoadResult(
            records = merged.sortedByDescending { it.detectedAtEpochMillis },
            damagedFiles = damaged,
            warningMessage = warning
        )
    }

    /**
     * 读取冲突列表（兼容旧调用方）。
     */
    @Synchronized
    fun load(
        vaultUuid: String,
        vault: VaultData? = null,
        credentials: VaultCredentials? = null,
        storageKey: String = vaultUuid
    ): List<VaultConflictRecord> = loadDetailed(vaultUuid, vault, credentials, storageKey).records

    /**
     * 双参兼容入口（无凭据时只持久化零敏感字段的指针索引，绝不写入任何明文密码/备注/OTP）。
     */
    @Synchronized
    fun addConflicts(vaultUuid: String, incoming: List<VaultConflictRecord>): List<VaultConflictRecord> {
        return addConflicts(vaultUuid, incoming, credentials = null, storageKey = vaultUuid)
    }

    /**
     * 安全写入冲突：
     * - 传入 `credentials` 时，先核验主加密文件 `.conflicts.vkenc` 的可读性：
     *   - 若不存在或可正常解密，则安全合并并写入主加密文件；
     *   - 若主加密文件损坏/不可读，**绝不覆写或删除损坏原件**，将新冲突写入独立的加密溢出文件 `.conflicts.overflow*.vkenc`；
     * - 未传 `credentials` 时，仅写入零敏感指针索引 `.conflict-refs.json`。
     */
    @Synchronized
    fun addConflicts(
        vaultUuid: String,
        incoming: List<VaultConflictRecord>,
        credentials: VaultCredentials?,
        storageKey: String = vaultUuid
    ): List<VaultConflictRecord> {
        if (incoming.isEmpty()) return load(vaultUuid, vault = null, credentials = credentials, storageKey = storageKey)

        val normalizedIncoming = incoming.map { ensureDigests(it) }

        if (credentials != null) {
            val primaryFile = encryptedFileFor(storageKey)
            when (val primaryState = readEncryptedFileState(vaultUuid, primaryFile, credentials)) {
                is EncryptedFileState.Missing, is EncryptedFileState.Loaded -> {
                    val current = mutableListOf<VaultConflictRecord>()
                    if (primaryState is EncryptedFileState.Loaded) {
                        current.addAll(primaryState.records)
                    }
                    // 合并任何可读的溢出文件，损坏的溢出文件原样保留绝不删除
                    val mergedOverflows = mutableListOf<File>()
                    for (ov in overflowFilesFor(storageKey)) {
                        val st = readEncryptedFileState(vaultUuid, ov, credentials)
                        if (st is EncryptedFileState.Loaded) {
                            for (rec in st.records) {
                                if (!containsDuplicate(current, rec)) current.add(rec)
                            }
                            mergedOverflows += ov
                        }
                    }
                    // 合并指针索引
                    for (ptr in loadPointers(storageKey)) {
                        val hydrated = hydratePointer(ptr, vault = null)
                        if (!containsDuplicate(current, hydrated)) current.add(hydrated)
                    }
                    for (c in normalizedIncoming) {
                        if (!containsDuplicate(current, c)) {
                            current.add(0, c)
                        }
                    }
                    val combined = current.sortedByDescending { it.detectedAtEpochMillis }
                    saveEncryptedToFile(primaryFile, vaultUuid, combined, credentials)
                    mergedOverflows.forEach { it.delete() }
                    pointerFileFor(storageKey).delete()
                    return combined
                }

                is EncryptedFileState.Unreadable -> {
                    // 主加密文件损坏或不可读：绝不触碰原件！将新冲突安全加密落盘到独立的溢出加密文件
                    val targetOverflow = selectWritableOverflowFile(vaultUuid, storageKey, credentials)
                    val existingOverflow = when (val ovState = readEncryptedFileState(vaultUuid, targetOverflow, credentials)) {
                        is EncryptedFileState.Loaded -> ovState.records.toMutableList()
                        else -> mutableListOf()
                    }
                    for (c in normalizedIncoming) {
                        if (!containsDuplicate(existingOverflow, c)) {
                            existingOverflow.add(0, c)
                        }
                    }
                    val combinedOverflow = existingOverflow.sortedByDescending { it.detectedAtEpochMillis }
                    saveEncryptedToFile(targetOverflow, vaultUuid, combinedOverflow, credentials)
                    return load(vaultUuid, vault = null, credentials = credentials, storageKey = storageKey)
                }
            }
        } else {
            val currentPtrs = loadPointers(storageKey).toMutableList()
            for (c in normalizedIncoming) {
                val ptr = toPointer(c)
                val dup = currentPtrs.any {
                    it.id == ptr.id || (
                        it.entryUuid == ptr.entryUuid &&
                            it.localSnapshotSha256 == ptr.localSnapshotSha256 &&
                            it.remoteSnapshotSha256 == ptr.remoteSnapshotSha256
                        )
                }
                if (!dup) {
                    currentPtrs.add(0, ptr)
                }
            }
            val combinedPtrs = currentPtrs.sortedByDescending { it.detectedAtEpochMillis }
            savePointers(storageKey, combinedPtrs)
            return combinedPtrs.map { hydratePointer(it, vault = null) }
        }
    }

    /**
     * 安全移除已裁决冲突：若主加密文件损坏或不可读，绝不覆写或删除原件，仅处理可读文件并在发现损坏时明确报错。
     */
    @Synchronized
    fun remove(
        vaultUuid: String,
        conflictId: String,
        vault: VaultData? = null,
        credentials: VaultCredentials? = null,
        storageKey: String = vaultUuid
    ): List<VaultConflictRecord> {
        var removedFromAny = false
        val ptrFile = pointerFileFor(storageKey)
        if (ptrFile.exists()) {
            val prevPtrs = loadPointers(storageKey)
            val nextPtrs = prevPtrs.filterNot { it.id == conflictId }
            if (nextPtrs.size != prevPtrs.size) removedFromAny = true
            if (nextPtrs.isEmpty()) ptrFile.delete() else savePointers(storageKey, nextPtrs)
        }

        var unreadablePrimary: EncryptedFileState.Unreadable? = null
        if (credentials != null) {
            val primaryFile = encryptedFileFor(storageKey)
            when (val st = readEncryptedFileState(vaultUuid, primaryFile, credentials)) {
                is EncryptedFileState.Missing -> Unit
                is EncryptedFileState.Loaded -> {
                    val nextEnc = st.records.filterNot { it.id == conflictId }
                    if (nextEnc.size != st.records.size) removedFromAny = true
                    if (nextEnc.isEmpty()) primaryFile.delete() else saveEncryptedToFile(primaryFile, vaultUuid, nextEnc, credentials)
                }
                is EncryptedFileState.Unreadable -> {
                    // 关键保护（P1）：严禁删除或覆写无法解密/损坏的原件！
                    unreadablePrimary = st
                }
            }

            for (ov in overflowFilesFor(storageKey)) {
                when (val ovState = readEncryptedFileState(vaultUuid, ov, credentials)) {
                    is EncryptedFileState.Loaded -> {
                        val nextOv = ovState.records.filterNot { it.id == conflictId }
                        if (nextOv.size != ovState.records.size) removedFromAny = true
                        if (nextOv.isEmpty()) ov.delete() else saveEncryptedToFile(ov, vaultUuid, nextOv, credentials)
                    }
                    else -> Unit // 损坏的溢出文件同样原样保留
                }
            }
        }

        if (unreadablePrimary != null && !removedFromAny) {
            throw IllegalStateException(
                "加密冲突文件 ${unreadablePrimary.file.name} 无法解密或已损坏，已原样保留原文件，拒绝修改或删除：${unreadablePrimary.reason}"
            )
        }
        return load(vaultUuid, vault = vault, credentials = credentials, storageKey = storageKey)
    }

    @Synchronized
    fun clear(vaultUuid: String, storageKey: String = vaultUuid) {
        encryptedFileFor(storageKey).delete()
        overflowFilesFor(storageKey).forEach { it.delete() }
        pointerFileFor(storageKey).delete()
        secureDelete(legacyPlaintextFileFor(storageKey))
    }

    /**
     * 旧版明文 `*.conflicts.json` 的安全迁移（可校验、可中断重试、幂等无重复，且绝不覆写已损坏的主加密文件）：
     */
    @Synchronized
    fun migrateLegacyPlaintextIfNeeded(
        vaultUuid: String,
        credentials: VaultCredentials,
        failBeforeCleanupForTest: Boolean = false,
        storageKey: String = vaultUuid
    ): LegacyConflictMigrationResult {
        val legacy = legacyPlaintextFileFor(storageKey).takeIf { it.exists() && it.length() > 0L }
            ?: legacyPlaintextFileFor(vaultUuid).takeIf { it.exists() && it.length() > 0L }
            ?: return LegacyConflictMigrationResult(legacyFilePresent = false)
        return runCatching {
            val legacyRecords = json.decodeFromString<List<VaultConflictRecord>>(legacy.readText(Charsets.UTF_8))
                .map { ensureDigests(it) }

            val primaryFile = encryptedFileFor(storageKey)
            val targetFile = when (readEncryptedFileState(vaultUuid, primaryFile, credentials)) {
                is EncryptedFileState.Unreadable -> selectWritableOverflowFile(vaultUuid, storageKey, credentials)
                else -> primaryFile
            }
            val existingInTarget = when (val st = readEncryptedFileState(vaultUuid, targetFile, credentials)) {
                is EncryptedFileState.Loaded -> st.records.map { ensureDigests(it) }.toMutableList()
                else -> mutableListOf()
            }
            val preExistingSnapshot = existingInTarget.toList()

            var added = 0
            for (rec in legacyRecords) {
                if (!containsDuplicate(existingInTarget, rec)) {
                    existingInTarget.add(rec)
                    added++
                }
            }
            val combined = existingInTarget.sortedByDescending { it.detectedAtEpochMillis }
            saveEncryptedToFile(targetFile, vaultUuid, combined, credentials)
            if (targetFile == primaryFile) {
                pointerFileFor(storageKey).delete()
            }

            val verified = decryptRecords(vaultUuid, targetFile.readBytes(), credentials).map { ensureDigests(it) }
            val expectedFullUnion = preExistingSnapshot + legacyRecords
            val allPresent = expectedFullUnion.all { expected ->
                verified.any { vr ->
                    vr.id == expected.id || (
                        vr.entryUuid == expected.entryUuid &&
                            vr.localSnapshotSha256 == expected.localSnapshotSha256 &&
                            vr.remoteSnapshotSha256 == expected.remoteSnapshotSha256
                        )
                }
            }
            check(allPresent) { "迁移验真失败：加密文件中缺少原有或旧冲突记录，已保留原文件待重试" }

            if (failBeforeCleanupForTest) {
                throw IllegalStateException("模拟迁移中断（已加密落盘但尚未清理旧文件）")
            }

            secureDelete(legacy)
            LegacyConflictMigrationResult(
                migratedCount = added,
                legacyFilePresent = true,
                legacyFileCleaned = !legacy.exists()
            )
        }.getOrElse { err ->
            LegacyConflictMigrationResult(
                migratedCount = 0,
                legacyFilePresent = true,
                legacyFileCleaned = false,
                error = err.message ?: "迁移旧冲突文件失败"
            )
        }
    }

    private fun selectWritableOverflowFile(vaultUuid: String, storageKey: String, credentials: VaultCredentials): File {
        val defaultOv = defaultOverflowFileFor(storageKey)
        return when (readEncryptedFileState(vaultUuid, defaultOv, credentials)) {
            is EncryptedFileState.Missing, is EncryptedFileState.Loaded -> defaultOv
            is EncryptedFileState.Unreadable -> File(dir, "${safeId(storageKey)}.conflicts.overflow.${System.nanoTime()}.vkenc")
        }
    }

    private fun loadPointers(storageKey: String): List<PersistedConflictPointer> {
        val f = pointerFileFor(storageKey)
        if (!f.exists() || f.length() == 0L) return emptyList()
        return runCatching {
            json.decodeFromString<List<PersistedConflictPointer>>(f.readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    private fun savePointers(storageKey: String, pointers: List<PersistedConflictPointer>) {
        dir.mkdirs()
        val dest = pointerFileFor(storageKey)
        atomicWriteBytes(dest, json.encodeToString(pointers).toByteArray(Charsets.UTF_8))
    }

    /** Stage every authenticated queue, including overflow. Never rebuild it from a UI snapshot. */
    @Synchronized
    fun <T> withRotatedCredentials(
        vaultUuid: String, storageKey: String, old: VaultCredentials, new: VaultCredentials, commit: () -> T
    ): T {
        check(!dir.exists() || dir.listFiles() != null) { "无法读取同步冲突目录" }
        val files = (listOf(encryptedFileFor(storageKey)) + overflowFilesFor(storageKey)).filter { it.exists() }
        val originals = linkedMapOf<File, File>()
        val replaced = mutableListOf<File>()
        try {
            val staged = files.associateWith { file ->
                val bytes = file.readBytes()
                val records = decryptRecords(vaultUuid, bytes, old)
                val plain = json.encodeToString(records).toByteArray(Charsets.UTF_8)
                val encrypted = try { encryptBytes(vaultUuid, plain, new) } finally { plain.fill(0) }
                check(decryptRecords(vaultUuid, encrypted, new) == records) { "冲突记录回读校验失败" }
                val backup = File(dir, "${file.name}.rotate-old")
                check(!backup.exists()) { "上次凭据更换意外中断，请先检查冲突备份 ${backup.name}" }
                atomicWriteBytes(backup, bytes)
                originals[file] = backup
                check(backup.readBytes().contentEquals(bytes))
                encrypted
            }
            for ((file, encrypted) in staged) {
                replaced += file
                atomicWriteBytes(file, encrypted)
                check(file.readBytes().contentEquals(encrypted))
            }
            return commit()
        } catch (failure: Throwable) {
            for (file in replaced) {
                val backup = originals.remove(file) ?: continue
                try {
                    Files.move(backup.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (rollback: Exception) {
                    failure.addSuppressed(rollback) // retain the old encrypted file for recovery
                }
            }
            if (failure.suppressed.isNotEmpty()) throw IllegalStateException("回滚未完成，请保留密码库快照和 .rotate-old 冲突备份", failure)
            throw failure
        } finally {
            originals.values.forEach { runCatching { it.delete() } }
        }
    }

    private fun saveEncryptedToFile(
        dest: File,
        vaultUuid: String,
        records: List<VaultConflictRecord>,
        credentials: VaultCredentials
    ) {
        dir.mkdirs()
        val plaintext = json.encodeToString(records).toByteArray(Charsets.UTF_8)
        val ciphertext = encryptBytes(vaultUuid, plaintext, credentials)
        plaintext.fill(0)
        // 临时文件同样只写入 AES-256-GCM 密文字节，磁盘上永不出现明文临时文件
        atomicWriteBytes(dest, ciphertext)
    }

    private fun encryptBytes(vaultUuid: String, plaintext: ByteArray, credentials: VaultCredentials): ByteArray {
        val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { random.nextBytes(it) }
        val key = deriveKey(vaultUuid, credentials, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD("VaultKeep-Conflict-v2:$vaultUuid".toByteArray(Charsets.UTF_8))
        val ct = cipher.doFinal(plaintext)

        val out = ByteArrayOutputStream(MAGIC.size + SALT_LEN + IV_LEN + ct.size)
        out.write(MAGIC)
        out.write(salt)
        out.write(iv)
        out.write(ct)
        return out.toByteArray()
    }

    private fun decryptRecords(
        vaultUuid: String,
        payload: ByteArray,
        credentials: VaultCredentials
    ): List<VaultConflictRecord> {
        require(payload.size > MAGIC.size + SALT_LEN + IV_LEN + 16) { "加密冲突文件长度非法" }
        require(payload.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "加密冲突文件头不匹配" }
        val saltStart = MAGIC.size
        val ivStart = saltStart + SALT_LEN
        val ctStart = ivStart + IV_LEN
        val salt = payload.copyOfRange(saltStart, ivStart)
        val iv = payload.copyOfRange(ivStart, ctStart)
        val ct = payload.copyOfRange(ctStart, payload.size)

        val key = deriveKey(vaultUuid, credentials, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD("VaultKeep-Conflict-v2:$vaultUuid".toByteArray(Charsets.UTF_8))
        val plainBytes = cipher.doFinal(ct)
        return try {
            json.decodeFromString<List<VaultConflictRecord>>(String(plainBytes, Charsets.UTF_8))
        } finally {
            plainBytes.fill(0)
        }
    }

    private fun deriveKey(vaultUuid: String, credentials: VaultCredentials, salt: ByteArray): SecretKeySpec {
        val keyMaterial = buildString {
            append(credentials.masterPassword)
            append("|vk_conflict|")
            append(vaultUuid)
            credentials.keyFileBytes?.let { kf ->
                val kfHash = MessageDigest.getInstance("SHA-256").digest(kf).joinToString("") { "%02x".format(it) }
                append("|kf:")
                append(kfHash)
            }
        }
        val chars = keyMaterial.toCharArray()
        return try {
            val spec = PBEKeySpec(chars, salt, KDF_ITERATIONS, 256)
            val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            SecretKeySpec(derived, "AES")
        } finally {
            chars.fill('\u0000')
        }
    }

    private fun ensureDigests(record: VaultConflictRecord): VaultConflictRecord {
        val lSha = record.localSnapshotSha256.ifBlank { VaultMerger.historyItemDigest(record.localSnapshot) }
        val rSha = record.remoteSnapshotSha256.ifBlank { VaultMerger.historyItemDigest(record.remoteSnapshot) }
        return record.copy(localSnapshotSha256 = lSha, remoteSnapshotSha256 = rSha)
    }

    private fun toPointer(record: VaultConflictRecord): PersistedConflictPointer {
        val norm = ensureDigests(record)
        return PersistedConflictPointer(
            id = norm.id,
            entryUuid = norm.entryUuid,
            title = norm.title,
            changedFields = norm.changedFields,
            detectedAtEpochMillis = norm.detectedAtEpochMillis,
            localModifiedEpochMillis = norm.localSnapshot.modifiedEpochMillis,
            localSnapshotSha256 = norm.localSnapshotSha256,
            remoteModifiedEpochMillis = norm.remoteSnapshot.modifiedEpochMillis,
            remoteSnapshotSha256 = norm.remoteSnapshotSha256
        )
    }

    private fun hydratePointer(ptr: PersistedConflictPointer, vault: VaultData?): VaultConflictRecord {
        val entry = vault?.entries?.firstOrNull { it.uuid == ptr.entryUuid }
        val candidates = if (entry != null) listOf(entry.toHistoryItem()) + entry.history else emptyList()

        fun findSnapshot(expectedSha: String, expectedTime: Long): EntryHistoryItem {
            if (candidates.isNotEmpty()) {
                if (expectedSha.isNotBlank()) {
                    candidates.firstOrNull { VaultMerger.historyItemDigest(it) == expectedSha }?.let { return it }
                }
                candidates.firstOrNull { it.modifiedEpochMillis == expectedTime }?.let { return it }
            }
            return EntryHistoryItem(
                title = ptr.title,
                username = "",
                password = "",
                url = "",
                notes = "",
                modifiedEpochMillis = expectedTime
            )
        }

        return VaultConflictRecord(
            id = ptr.id,
            entryUuid = ptr.entryUuid,
            title = ptr.title,
            localSnapshot = findSnapshot(ptr.localSnapshotSha256, ptr.localModifiedEpochMillis),
            remoteSnapshot = findSnapshot(ptr.remoteSnapshotSha256, ptr.remoteModifiedEpochMillis),
            changedFields = ptr.changedFields,
            detectedAtEpochMillis = ptr.detectedAtEpochMillis,
            localSnapshotSha256 = ptr.localSnapshotSha256,
            remoteSnapshotSha256 = ptr.remoteSnapshotSha256
        )
    }

    private fun containsDuplicate(existing: List<VaultConflictRecord>, incoming: VaultConflictRecord): Boolean {
        val inc = ensureDigests(incoming)
        return existing.any { e ->
            val norm = ensureDigests(e)
            norm.id == inc.id || (
                norm.entryUuid == inc.entryUuid &&
                    norm.localSnapshotSha256 == inc.localSnapshotSha256 &&
                    norm.remoteSnapshotSha256 == inc.remoteSnapshotSha256
                )
        }
    }

    private fun samePointer(record: VaultConflictRecord, ptr: PersistedConflictPointer): Boolean {
        val norm = ensureDigests(record)
        return norm.entryUuid == ptr.entryUuid &&
            norm.localSnapshotSha256 == ptr.localSnapshotSha256 &&
            norm.remoteSnapshotSha256 == ptr.remoteSnapshotSha256
    }

    private fun atomicWriteBytes(dest: File, data: ByteArray) {
        val tmp = File(dest.parentFile, "${dest.name}.tmp.${System.nanoTime()}")
        FileOutputStream(tmp).use { fos ->
            fos.write(data)
            fos.flush()
            fos.fd.sync()
        }
        try {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun secureDelete(file: File) {
        if (!file.exists()) return
        runCatching {
            val len = file.length().toInt().coerceIn(0, 4 * 1024 * 1024)
            if (len > 0) {
                FileOutputStream(file).use { fos ->
                    fos.write(ByteArray(len))
                    fos.flush()
                    fos.fd.sync()
                }
            }
        }
        file.delete()
    }
}
