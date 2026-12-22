package com.vaultkeep.core.sync

import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.merge.VaultMerger
import com.vaultkeep.core.model.MergeStats
import com.vaultkeep.core.model.SyncConfig
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.SyncResult
import com.vaultkeep.core.model.VaultConflictRecord
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 密码库编解码抽象（由 KdbxVaultRepository 实现）。
 */
interface VaultCodec {
    fun decodeBytes(bytes: ByteArray, credentials: VaultCredentials): VaultData
    fun encodeToBytes(vault: VaultData, credentials: VaultCredentials): ByteArray
}

/**
 * 根据用户所选的同步模式创建对应的 SyncProvider。
 */
object SyncProviderFactory {
    fun create(config: SyncConfig): SyncProvider? = when (config.mode) {
        SyncMode.LOCAL_ONLY -> null
        SyncMode.PRIVATE_SYNC_V1 -> PrivateSyncClient(
            baseUrl = config.privateSyncUrl,
            accessToken = config.privateSyncAccessToken,
            vaultId = config.privateSyncVaultId,
            tlsCertSha256Pin = config.privateSyncCertPin
        )
        SyncMode.LOCAL_FOLDER -> LocalFolderSyncProvider(
            folderPath = config.localFolderPath,
            fileName = config.remoteFileName
        )
        SyncMode.WEBDAV -> WebDavSyncProvider(
            baseUrl = config.webDavUrl,
            username = config.webDavUsername,
            password = config.webDavPassword,
            remoteFileName = config.remoteFileName,
            tlsCertSha256Pin = config.tlsCertSha256Pin,
            customHeaders = config.customHeaders,
            providerName = "WebDAV 同步"
        )
        SyncMode.SELF_HOSTED_SERVER -> WebDavSyncProvider(
            baseUrl = config.webDavUrl,
            username = config.webDavUsername,
            password = config.webDavPassword,
            remoteFileName = config.remoteFileName,
            tlsCertSha256Pin = config.tlsCertSha256Pin,
            customHeaders = config.customHeaders,
            providerName = "自建 2C2G 零知识同步服"
        )
        SyncMode.LAN_DIRECT -> LanSyncProvider(
            host = config.lanPeerHost,
            port = config.lanPeerPort,
            pairingCode = config.lanPairingCode
        )
    }
}

/**
 * 强固零知识安全同步协调器（v1.5.1 磁盘模型/工作模型严格隔离版）：
 * 1. 所有解密、编码与磁盘 I/O 均在 Dispatchers.IO 执行，网络 I/O 始终置于文件互斥锁之外；
 * 2. 严格区分「磁盘实际已验证模型 `verifiedDiskVault` + 摘要 `verifiedDiskSha`」与「内存合并工作模型 `workingVault`」：
 *    - 每轮启动前、下载返回后及 412 重试时，只要磁盘摘要变化就重新解码 `verifiedDiskVault` 并与 `workingVault` 合并；
 *    - 判断是否需要写回磁盘、或能否复用原磁盘密文字节时，**一律拿最终合并结果 `mergedVault` 与 `verifiedDiskVault` 比较**，
 *      绝不误用已融合内存改动的 `workingVault` 推导出「磁盘无需写回」导致假收敛或丢失一端修改！
 * 3. 若磁盘密文与最终 `mergedVault` 存在任何语义差异，统一重新编码一次、原子落盘并上传同一份密文字节，
 *    确保 `confirmedRemoteVault`、实际上传密文与重新打开的本地文件 100% 一致；
 * 4. 上传成功后再次在互斥锁内核验磁盘摘要：若上传途中又有并发本地保存，精确保留实际上传密文作为 `confirmedRemoteBytes`，
 *    并置 `convergedWithRemote = false`、`localChangedDuringUpload = true` 驱动后续继续同步最新版本。
 */
class SyncCoordinator(
    private val codec: VaultCodec,
    private val backupManager: RollingBackupManager
) {
    companion object {
        private val fileLocks = ConcurrentHashMap<String, Any>()

        fun lockForFile(file: File): Any =
            fileLocks.computeIfAbsent(file.canonicalFile.absolutePath.lowercase()) { Any() }
    }

    private sealed class DiskReconcileOutcome {
        data class Ready(
            val workingVault: VaultData,
            val diskVault: VaultData?,
            val diskBytes: ByteArray?,
            val diskSha: String?,
            val detectedConflicts: List<VaultConflictRecord> = emptyList()
        ) : DiskReconcileOutcome()

        data class Error(val message: String) : DiskReconcileOutcome()
    }

    private fun mergeConflictList(
        accumulated: MutableList<VaultConflictRecord>,
        incoming: List<VaultConflictRecord>
    ) {
        for (c in incoming) {
            val lSha = c.localSnapshotSha256.ifBlank { VaultMerger.historyItemDigest(c.localSnapshot) }
            val rSha = c.remoteSnapshotSha256.ifBlank { VaultMerger.historyItemDigest(c.remoteSnapshot) }
            val pairKey = setOf(lSha, rSha)
            val alreadyTracked = accumulated.any { prev ->
                val pL = prev.localSnapshotSha256.ifBlank { VaultMerger.historyItemDigest(prev.localSnapshot) }
                val pR = prev.remoteSnapshotSha256.ifBlank { VaultMerger.historyItemDigest(prev.remoteSnapshot) }
                prev.entryUuid == c.entryUuid && setOf(pL, pR) == pairKey
            }
            if (!alreadyTracked) {
                accumulated += c.copy(localSnapshotSha256 = lSha, remoteSnapshotSha256 = rSha)
            }
        }
    }

    private fun reconcileDiskLocked(
        localVaultFile: File,
        workingVault: VaultData,
        verifiedDiskVault: VaultData?,
        verifiedDiskSha: String?,
        credentials: VaultCredentials,
        baseVault: VaultData?
    ): DiskReconcileOutcome {
        val diskBytes = localVaultFile.takeIf { it.exists() && it.length() > 0L }?.readBytes()
            ?: return DiskReconcileOutcome.Ready(
                workingVault = workingVault,
                diskVault = null,
                diskBytes = null,
                diskSha = null
            )
        val diskSha = backupManager.sha256Hex(diskBytes)

        // 仅当已有与当前磁盘摘要严格对应的 verifiedDiskVault 时才跳过 Argon2 解密
        if (verifiedDiskVault != null && verifiedDiskSha != null && diskSha == verifiedDiskSha) {
            return DiskReconcileOutcome.Ready(
                workingVault = workingVault,
                diskVault = verifiedDiskVault,
                diskBytes = diskBytes,
                diskSha = diskSha
            )
        }

        if (!KeyFileGenerator.hasValidKdbxMagic(diskBytes)) {
            return DiskReconcileOutcome.Error("安全拦截：本地磁盘密码库不是有效的 KDBX 文件，已保护原文件不被覆盖")
        }
        val diskVault = try {
            codec.decodeBytes(diskBytes, credentials)
        } catch (e: Exception) {
            return DiskReconcileOutcome.Error("安全拦截：本地磁盘密码库无法解密校验（已保留原状）：${e.message}")
        }
        if (diskVault.rootGroupUuid != workingVault.rootGroupUuid) {
            return DiskReconcileOutcome.Error("安全拦截：本地磁盘文件已指向另一个密码库（rootUuid 不一致），已中止同步")
        }

        val (reconciledWorking, localConflicts) = if (diskVault.hasSameSemanticContentAs(workingVault)) {
            diskVault to emptyList()
        } else {
            val mergeRes = VaultMerger.mergeThreeWay(baseVault, workingVault, diskVault)
            val labeled = mergeRes.detectedConflicts.map { rec ->
                rec.copy(
                    localSourceLabel = "当前编辑版本",
                    remoteSourceLabel = "磁盘版本"
                )
            }
            mergeRes.mergedVault to labeled
        }
        return DiskReconcileOutcome.Ready(
            workingVault = reconciledWorking,
            diskVault = diskVault,
            diskBytes = diskBytes,
            diskSha = diskSha,
            detectedConflicts = localConflicts
        )
    }

    suspend fun sync(
        localVaultFile: File,
        currentLocalVault: VaultData,
        credentials: VaultCredentials,
        provider: SyncProvider,
        allowUpload: Boolean = true,
        allowPull: Boolean = true,
        baseVault: VaultData? = null,
        maxRetries: Int = 2,
        vaultLock: Any = lockForFile(localVaultFile),
        expectedLocalDiskSha256: String? = null,
        onConflictsPersistedLocally: ((List<VaultConflictRecord>) -> Unit)? = null,
        shouldContinue: () -> Boolean = { true }
    ): SyncResult = withContext(Dispatchers.IO) {
        if (!shouldContinue()) {
            return@withContext SyncResult(success = false, message = "会话已切换或已锁定，同步已安全中止", convergedWithRemote = false)
        }
        var attempt = 0
        var workingVault = currentLocalVault
        // 若调用方显式提供了与 currentLocalVault 匹配的磁盘摘要，作为初始已验证磁盘状态；否则置空强制首轮解码核验
        var verifiedDiskVault: VaultData? = if (expectedLocalDiskSha256 != null) currentLocalVault else null
        var verifiedDiskSha: String? = expectedLocalDiskSha256
        val accumulatedConflicts = mutableListOf<VaultConflictRecord>()
        var lastError: String? = null

        // 同步启动前即核对内存与磁盘版本：防止旧内存覆写已落盘改动，同时准确记录 diskVault、workingVault 与本地并发冲突
        val initialCheck = synchronized(vaultLock) {
            reconcileDiskLocked(
                localVaultFile = localVaultFile,
                workingVault = workingVault,
                verifiedDiskVault = verifiedDiskVault,
                verifiedDiskSha = verifiedDiskSha,
                credentials = credentials,
                baseVault = baseVault
            )
        }
        when (initialCheck) {
            is DiskReconcileOutcome.Error -> {
                return@withContext SyncResult(success = false, message = initialCheck.message)
            }
            is DiskReconcileOutcome.Ready -> {
                workingVault = initialCheck.workingVault
                verifiedDiskVault = initialCheck.diskVault
                verifiedDiskSha = initialCheck.diskSha
                mergeConflictList(accumulatedConflicts, initialCheck.detectedConflicts)
            }
        }

        while (attempt <= maxRetries) {
            attempt++

            // 网络下载始终置于互斥锁之外，避免阻塞并发的本地保存
            val downloadResult = provider.download()
            if (downloadResult.isFailure) {
                return@withContext SyncResult(
                    success = false,
                    message = "下载远端失败：${downloadResult.exceptionOrNull()?.message ?: "未知错误"}"
                )
            }
            val remoteSnapshot = downloadResult.getOrNull()

            // 安全防毁校验 1 & 2（锁外完成 CPU 密集型 Argon2id 解密验真）
            val remoteVault: VaultData? = if (remoteSnapshot != null) {
                if (!KeyFileGenerator.hasValidKdbxMagic(remoteSnapshot.bytes)) {
                    return@withContext SyncResult(
                        success = false,
                        message = "安全拦截：远端文件不是有效的 KDBX 密码库（可能已被篡改或损坏），已保护本地库不被覆盖！"
                    )
                }
                try {
                    codec.decodeBytes(remoteSnapshot.bytes, credentials)
                } catch (e: Exception) {
                    return@withContext SyncResult(
                        success = false,
                        message = "远端库无法解锁，同步已停止。若近期换过密码或密钥，请在「安全 → 密码与密钥」跟随或修复。否则请核对库和备份。"
                    )
                }
            } else {
                null
            }

            // 在每库互斥锁内完成「会话有效核验 -> 并发落盘核验 -> 三方合并 -> 严格对照 verifiedDiskVault 决定是否重写/复用 -> 原子写盘」
            val phase = synchronized(vaultLock) {
                if (!shouldContinue()) {
                    return@synchronized CommitPhase.Done(
                        SyncResult(success = false, message = "会话已切换或已锁定，同步已安全中止（未修改磁盘）", convergedWithRemote = false)
                    )
                }
                val diskCheck = reconcileDiskLocked(
                    localVaultFile = localVaultFile,
                    workingVault = workingVault,
                    verifiedDiskVault = verifiedDiskVault,
                    verifiedDiskSha = verifiedDiskSha,
                    credentials = credentials,
                    baseVault = baseVault
                )
                val postDownloadBytes: ByteArray?
                val postDownloadSha: String?
                when (diskCheck) {
                    is DiskReconcileOutcome.Error -> {
                        return@synchronized CommitPhase.Done(
                            SyncResult(success = false, message = diskCheck.message)
                        )
                    }
                    is DiskReconcileOutcome.Ready -> {
                        workingVault = diskCheck.workingVault
                        verifiedDiskVault = diskCheck.diskVault
                        verifiedDiskSha = diskCheck.diskSha
                        postDownloadBytes = diskCheck.diskBytes
                        postDownloadSha = diskCheck.diskSha
                        mergeConflictList(accumulatedConflicts, diskCheck.detectedConflicts)
                    }
                }

                // 快速路径 1：只有当磁盘字节、磁盘模型、工作模型与远端三者全部一致时，才零写入/零快照/零上传
                if (remoteSnapshot != null && remoteVault != null && postDownloadBytes != null &&
                    verifiedDiskVault != null &&
                    backupManager.sha256Hex(remoteSnapshot.bytes) == postDownloadSha &&
                    workingVault.hasSameSemanticContentAs(remoteVault) &&
                    verifiedDiskVault!!.hasSameSemanticContentAs(remoteVault)
                ) {
                    return@synchronized CommitPhase.Done(
                        SyncResult(
                            success = true,
                            message = "本地与远端已完全一致，无需写入（${provider.providerName}）",
                            mergedVault = workingVault,
                            mergeStats = MergeStats(),
                            conflicts = accumulatedConflicts.toList(),
                            remoteEtag = remoteSnapshot.etag,
                            convergedWithRemote = true,
                            confirmedRemoteBytes = remoteSnapshot.bytes,
                            confirmedRemoteVault = remoteVault
                        )
                    )
                }

                val mergedVault: VaultData
                val stats: MergeStats
                var detectedConflicts: List<VaultConflictRecord> = emptyList()
                var needLocalWrite: Boolean
                var needRemoteUpload: Boolean
                var exactRemoteBytesToWriteLocally: ByteArray? = null

                if (remoteSnapshot == null || remoteVault == null) {
                    if (!allowUpload) {
                        return@synchronized CommitPhase.Done(
                            SyncResult(
                                success = true,
                                message = "远端尚无密码库（当前已关闭上传，仅保留本地）",
                                mergedVault = workingVault,
                                convergedWithRemote = false
                            )
                        )
                    }
                    mergedVault = workingVault
                    stats = MergeStats()
                    val diskAlreadyMatches = verifiedDiskVault != null &&
                        localVaultFile.exists() &&
                        verifiedDiskVault!!.hasSameSemanticContentAs(mergedVault)
                    needLocalWrite = !diskAlreadyMatches
                    needRemoteUpload = true
                } else {
                    // 安全防毁校验 3：严禁把两个毫不相干的密码库静默合并或覆盖！
                    if (workingVault.rootGroupUuid != remoteVault.rootGroupUuid) {
                        return@synchronized CommitPhase.Done(
                            SyncResult(
                                success = false,
                                message = "安全拦截：远端密码库（${remoteVault.metadata.name}）与本地库（${workingVault.metadata.name}）不是同一个密码库（rootUuid 不一致），拒绝静默合并或覆盖！"
                            )
                        )
                    }

                    // 语义完全一致：必须同时验证磁盘原件也与远端一致，才可跳过写盘；否则将远端确切字节落盘同步
                    if (workingVault.hasSameSemanticContentAs(remoteVault)) {
                        val diskMatchesRemote = verifiedDiskVault != null &&
                            localVaultFile.exists() &&
                            verifiedDiskVault!!.hasSameSemanticContentAs(remoteVault)
                        if (diskMatchesRemote) {
                            return@synchronized CommitPhase.Done(
                                SyncResult(
                                    success = true,
                                    message = "内容已是最新，无需重复写入或上传（${provider.providerName}）",
                                    mergedVault = workingVault,
                                    mergeStats = MergeStats(),
                                    conflicts = accumulatedConflicts.toList(),
                                    remoteEtag = remoteSnapshot.etag,
                                    convergedWithRemote = true,
                                    confirmedRemoteBytes = remoteSnapshot.bytes,
                                    confirmedRemoteVault = remoteVault
                                )
                            )
                        } else {
                            mergedVault = remoteVault
                            stats = MergeStats()
                            needLocalWrite = true
                            needRemoteUpload = false
                            exactRemoteBytesToWriteLocally = remoteSnapshot.bytes
                        }
                    } else if (!allowPull) {
                        // 关闭自动拉取时的独立纯推判断：仅当远端相对共同基线未变化时允许带 If-Match 条件上传
                        val remoteUnchangedSinceBase = baseVault != null && remoteVault.hasSameSemanticContentAs(baseVault)
                        if (allowUpload && remoteUnchangedSinceBase) {
                            mergedVault = workingVault
                            stats = MergeStats()
                            val diskAlreadyMatches = verifiedDiskVault != null &&
                                localVaultFile.exists() &&
                                verifiedDiskVault!!.hasSameSemanticContentAs(mergedVault)
                            needLocalWrite = !diskAlreadyMatches
                            needRemoteUpload = true
                        } else {
                            return@synchronized CommitPhase.Done(
                                SyncResult(
                                    success = false,
                                    message = "检测到远端已更新或缺少可信基线，但当前已关闭自动拉取；为防覆盖远端改动，请先手动拉取合并",
                                    mergedVault = workingVault,
                                    convergedWithRemote = false
                                )
                            )
                        }
                    } else {
                        val mergeOutcome = VaultMerger.mergeThreeWay(baseVault, workingVault, remoteVault)
                        mergedVault = mergeOutcome.mergedVault
                        stats = mergeOutcome.stats
                        mergeConflictList(accumulatedConflicts, mergeOutcome.detectedConflicts)
                        detectedConflicts = accumulatedConflicts.toList()

                        // 关键修复（P0）：判断是否需要写回本地，必须对照「磁盘实际模型 verifiedDiskVault」，而非已融合内存改动的 workingVault！
                        val diskAlreadyMatchesMerged = verifiedDiskVault != null &&
                            localVaultFile.exists() &&
                            verifiedDiskVault!!.hasSameSemanticContentAs(mergedVault)
                        val remoteUnchanged = mergedVault.hasSameSemanticContentAs(remoteVault)

                        needLocalWrite = !diskAlreadyMatchesMerged
                        needRemoteUpload = !remoteUnchanged && allowUpload
                        if (remoteUnchanged && !diskAlreadyMatchesMerged) {
                            exactRemoteBytesToWriteLocally = remoteSnapshot.bytes
                        }
                    }
                }

                var preUploadDiskSha: String? = postDownloadSha
                val bytesToUpload: ByteArray? = when {
                    !needLocalWrite && !needRemoteUpload -> null
                    exactRemoteBytesToWriteLocally != null -> {
                        backupManager.createSnapshot(localVaultFile, label = "presync")
                        backupManager.atomicWriteKdbx(
                            localVaultFile,
                            exactRemoteBytesToWriteLocally,
                            createSnapshotBeforeOverwrite = false
                        )
                        workingVault = mergedVault
                        verifiedDiskVault = mergedVault
                        verifiedDiskSha = backupManager.sha256Hex(exactRemoteBytesToWriteLocally)
                        preUploadDiskSha = verifiedDiskSha
                        if (accumulatedConflicts.isNotEmpty()) {
                            runCatching { onConflictsPersistedLocally?.invoke(accumulatedConflicts.toList()) }
                        }
                        null
                    }
                    else -> {
                        // 只有当磁盘原件已通过 verifiedDiskVault 证明与 mergedVault 完全等价时才允许复用磁盘密文，
                        // 否则必须统一编码一份新密文，先原子落盘再上传这同一份字节！
                        val canReuseDiskBytes = !needLocalWrite &&
                            postDownloadBytes != null &&
                            verifiedDiskVault != null &&
                            verifiedDiskVault!!.hasSameSemanticContentAs(mergedVault)

                        val encoded = if (canReuseDiskBytes) {
                            postDownloadBytes!!
                        } else {
                            try {
                                codec.encodeToBytes(mergedVault, credentials)
                            } catch (e: Exception) {
                                return@synchronized CommitPhase.Done(
                                    SyncResult(false, "编码合并后密码库失败：${e.message}", mergedVault = workingVault)
                                )
                            }
                        }

                        if (needLocalWrite) {
                            backupManager.createSnapshot(localVaultFile, label = "presync")
                            backupManager.atomicWriteKdbx(localVaultFile, encoded, createSnapshotBeforeOverwrite = false)
                            workingVault = mergedVault
                            verifiedDiskVault = mergedVault
                            verifiedDiskSha = backupManager.sha256Hex(encoded)
                            preUploadDiskSha = verifiedDiskSha
                            if (accumulatedConflicts.isNotEmpty()) {
                                runCatching { onConflictsPersistedLocally?.invoke(accumulatedConflicts.toList()) }
                            }
                        }
                        if (needRemoteUpload) encoded else null
                    }
                }

                val allConflictsSoFar = accumulatedConflicts.toList()
                if (bytesToUpload == null) {
                    val converged = remoteVault != null &&
                        workingVault.hasSameSemanticContentAs(remoteVault) &&
                        verifiedDiskVault != null &&
                        verifiedDiskVault!!.hasSameSemanticContentAs(remoteVault)
                    CommitPhase.Done(
                        SyncResult(
                            success = true,
                            message = buildSummary(provider.providerName, stats, pulledOnly = true),
                            mergedVault = workingVault,
                            mergeStats = stats,
                            conflicts = allConflictsSoFar,
                            remoteEtag = remoteSnapshot?.etag,
                            convergedWithRemote = converged,
                            confirmedRemoteBytes = if (converged) remoteSnapshot?.bytes else null,
                            confirmedRemoteVault = if (converged) remoteVault else null
                        )
                    )
                } else {
                    CommitPhase.NeedUpload(
                        bytes = bytesToUpload,
                        expectedEtag = remoteSnapshot?.etag,
                        preUploadDiskSha = preUploadDiskSha,
                        vault = mergedVault,
                        stats = stats,
                        conflicts = allConflictsSoFar
                    )
                }
            }

            when (phase) {
                is CommitPhase.Done -> return@withContext phase.result
                is CommitPhase.NeedUpload -> {
                    if (!shouldContinue()) {
                        return@withContext SyncResult(
                            success = false,
                            message = "会话已切换或已锁定，已中止上传远端",
                            convergedWithRemote = false
                        )
                    }
                    val uploadResult = provider.upload(phase.bytes, expectedEtag = phase.expectedEtag)
                    if (uploadResult.isSuccess) {
                        val postUploadState = synchronized(vaultLock) {
                            val currentBytes = localVaultFile.takeIf { it.exists() && it.length() > 0L }?.readBytes()
                            val currentSha = currentBytes?.let { backupManager.sha256Hex(it) }
                            val changedDuringUpload = currentSha != phase.preUploadDiskSha
                            val latestVault = if (changedDuringUpload && currentBytes != null) {
                                runCatching { codec.decodeBytes(currentBytes, credentials) }
                                    .getOrNull()
                                    ?.takeIf { it.rootGroupUuid == phase.vault.rootGroupUuid }
                                    ?: phase.vault
                            } else {
                                phase.vault
                            }
                            changedDuringUpload to latestVault
                        }
                        val (changedDuringUpload, latestLocalVault) = postUploadState
                        return@withContext SyncResult(
                            success = true,
                            message = buildSummary(provider.providerName, phase.stats, pulledOnly = false) +
                                if (changedDuringUpload) "（上传期间检测到新的本地修改，将继续同步最新版本）" else "",
                            mergedVault = latestLocalVault,
                            mergeStats = phase.stats,
                            conflicts = phase.conflicts,
                            remoteEtag = uploadResult.getOrNull(),
                            convergedWithRemote = !changedDuringUpload,
                            confirmedRemoteBytes = phase.bytes,
                            confirmedRemoteVault = phase.vault,
                            localChangedDuringUpload = changedDuringUpload
                        )
                    }

                    val errMsg = uploadResult.exceptionOrNull()?.message ?: "上传失败"
                    lastError = errMsg
                    if (!errMsg.contains("SYNC_CONFLICT")) {
                        return@withContext SyncResult(
                            success = false,
                            message = "本地已安全保存，但上传远端失败：$errMsg",
                            mergedVault = phase.vault,
                            mergeStats = phase.stats,
                            conflicts = phase.conflicts,
                            convergedWithRemote = false
                        )
                    }
                    // 命中 412 SYNC_CONFLICT 时保留 verifiedDiskVault/verifiedDiskSha：
                    // 下一轮 reconcileDiskLocked 会准确发现上传期新落盘并重新编码/写回！
                }
            }
        }

        SyncResult(
            success = false,
            message = "多次并发冲突未能完成上传（本地合并已保存）：$lastError",
            mergedVault = workingVault,
            conflicts = accumulatedConflicts.toList(),
            convergedWithRemote = false
        )
    }

    private sealed class CommitPhase {
        data class Done(val result: SyncResult) : CommitPhase()
        data class NeedUpload(
            val bytes: ByteArray,
            val expectedEtag: String?,
            val preUploadDiskSha: String?,
            val vault: VaultData,
            val stats: MergeStats,
            val conflicts: List<VaultConflictRecord> = emptyList()
        ) : CommitPhase()
    }

    private fun buildSummary(providerName: String, stats: MergeStats, pulledOnly: Boolean): String {
        val prefix = if (pulledOnly) "已拉取最新更新（$providerName）" else "双向同步完成（$providerName）"
        val details = mutableListOf<String>()
        if (stats.entriesAddedFromRemote > 0) details += "新增 ${stats.entriesAddedFromRemote} 条"
        if (stats.entriesUpdatedFromRemote > 0) details += "更新 ${stats.entriesUpdatedFromRemote} 条"
        if (stats.entriesDeletedByTombstone > 0) details += "同步删除 ${stats.entriesDeletedByTombstone} 条"
        if (stats.conflictsPreservedInHistory > 0) details += "${stats.conflictsPreservedInHistory} 处冲突旧版已保留在历史记录"
        return if (details.isEmpty()) prefix else "$prefix：${details.joinToString("，")}"
    }
}
