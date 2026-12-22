package com.vaultkeep.core.sync

import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.SyncConfig
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.SyncResult
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

@Serializable
data class SyncBaselineMetadata(
    val vaultUuid: String,
    val confirmedEtag: String? = null,
    val confirmedDiskSha256: String? = null,
    val localRevision: Long = 0L,
    val confirmedLocalRevision: Long = 0L,
    val updatedAtEpochMillis: Long = 0L,
    val remoteBindingKey: String = "",
    val awaitingRestoreApproval: Boolean = false,
    val restoreGeneration: Long = 0L,
    val restoreLocalRevision: Long = 0L,
    /**
     * 每条密码「已被服务器确认」的版本映射（uuid → 内容摘要 + 确认版本 + 确认时间）。
     * 默认空 Map，保证旧版 `.meta.json` 无该字段时仍可正常反序列化（100% 向后兼容）。
     */
    val entrySyncedVersions: Map<String, EntrySyncStamp> = emptyMap()
) {
    val pendingMutationCount: Int
        get() = (localRevision - confirmedLocalRevision).coerceAtLeast(0L).toInt()
}

/**
 * 单条密码的服务器确认戳：
 * - `contentSha256`：确认当时该条目业务内容的确定性摘要（忽略访问时间等易变字段）；
 * - `confirmedServerVersion`：该内容首次被服务器确认时的远端版本号（**保留最早值**，不做覆盖抬升），
 *   因此「某条密码从 V125 之后未再修改」这一事实能被精确判定为该设备已同步该条；
 * - `confirmedAtEpochMillis`：该内容首次被确认的时间。
 */
@Serializable
data class EntrySyncStamp(
    val contentSha256: String,
    val confirmedServerVersion: Long,
    val confirmedAtEpochMillis: Long = System.currentTimeMillis()
)

/**
 * 独立的恢复挂起日志（A06 修复）：存放在每个库 `.meta.json` 之外的独立目录，
 * 即使同步元数据文件被误删/截断/覆盖，仍能据此保持「快照恢复待审批」门禁，
 * 杜绝自动同步在人工确认前被悄悄重新打开。
 */
@Serializable
data class RestoreHoldJournal(
    val vaultUuid: String,
    val restoreGeneration: Long = 1L,
    val restoreLocalRevision: Long = 1L,
    val createdAtEpochMillis: Long = System.currentTimeMillis()
)

data class BaselineMetadataLoadResult(
    val metadata: SyncBaselineMetadata,
    val exists: Boolean,
    val corrupted: Boolean = false,
    val error: String? = null
)

data class LegacyBaselineMigrationResult(
    val migrated: Boolean,
    val migratedPendingCount: Int = 0,
    val metadata: SyncBaselineMetadata? = null,
    val warning: String? = null
)

data class BaselineVaultLoadResult(
    val baselineVault: VaultData?,
    val metadata: SyncBaselineMetadata,
    val metadataCorrupted: Boolean = false,
    val warningMessage: String? = null
)

/**
 * 每库独立的持久化同步共同基线仓库（v1.5 精确密文确认 + 摘要校验 + 远端绑定隔离）：
 * 1. 按 `rootGroupUuid` 持久化上次服务器已确认的加密 KDBX 副本、SHA-256 摘要、远端身份绑定键与本地修订号；
 * 2. 读取基线时强制校验文件 SHA-256 与 `confirmedDiskSha256` 及 `remoteBindingKey` 一致，防止脏基线或跨服误用；
 * 3. 统一通过 `commitSyncResult` 提交同步结果：只落盘 `result.confirmedRemoteBytes`（实际上传成功或确认一致的远端密文），
 *    绝不重读可并发变化的现网文件，彻底根除上传期并发保存导致的基线漂移！
 */
class SyncBaselineStore(private val baseDir: File) {

    companion object {
        /**
         * 遵循 RFC 3986 §6.2.2.1 规范化远端 URL：
         * 仅对协议（scheme）与主机名（host）做大小写归一化并去除默认端口，严格保留路径（path）和查询参数的大小写！
         */
        fun normalizeUrlForBinding(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            return try {
                val uri = java.net.URI(trimmed)
                val scheme = uri.scheme?.lowercase().orEmpty()
                val host = uri.host?.lowercase().orEmpty()
                if (scheme.isBlank() || host.isBlank()) {
                    return trimmed.trimEnd('/')
                }
                val port = when {
                    uri.port == -1 -> ""
                    scheme == "https" && uri.port == 443 -> ""
                    scheme == "http" && uri.port == 80 -> ""
                    else -> ":${uri.port}"
                }
                val rawPath = (uri.rawPath ?: "").trimEnd('/')
                val rawQuery = uri.rawQuery?.let { "?$it" }.orEmpty()
                "$scheme://$host$port$rawPath$rawQuery"
            } catch (_: Exception) {
                trimmed.trimEnd('/')
            }
        }

        fun bindingKeyFor(config: SyncConfig): String = when (config.mode) {
            SyncMode.LOCAL_ONLY -> "local"
            SyncMode.PRIVATE_SYNC_V1 -> listOf(
                "private",
                normalizeUrlForBinding(config.privateSyncUrl),
                config.privateSyncVaultId.trim(),
                config.privateSyncServerId.trim()
            ).joinToString("|")
            SyncMode.WEBDAV, SyncMode.SELF_HOSTED_SERVER -> listOf(
                "dav",
                normalizeUrlForBinding(config.webDavUrl),
                config.webDavUsername.trim(),
                config.remoteFileName.trim()
            ).joinToString("|")
            SyncMode.LOCAL_FOLDER -> listOf(
                "folder",
                config.localFolderPath.trim().trimEnd('/', '\\'),
                config.remoteFileName.trim()
            ).joinToString("|")
            SyncMode.LAN_DIRECT -> "lan"
        }

        /**
         * 为指定磁盘密码库文件生成隔离的持久化基线键（vaultUuid + 规范路径摘要）：
         * 避免同 rootGroupUuid 的副本文件相互继承未上传计数或误用对方基线。
         */
        fun storageKeyFor(vaultUuid: String, vaultFile: File? = null): String {
            if (vaultFile == null) return vaultUuid
            val canonical = runCatching { vaultFile.canonicalPath }.getOrElse { vaultFile.absolutePath }
            val pathHash = MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .take(16)
            return "${vaultUuid}__$pathHash"
        }
    }

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun safeKey(key: String): String =
        key.trim().replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "default" }

    private fun kdbxFile(storageKey: String): File = File(baseDir, "${safeKey(storageKey)}.baseline.kdbx")

    private fun metaFile(storageKey: String): File = File(baseDir, "${safeKey(storageKey)}.meta.json")

    /** 独立恢复挂起日志目录：刻意放在每库元数据目录之外，元数据文件丢失时仍可自救（A06）。 */
    private val holdDir: File = File(baseDir.parentFile ?: baseDir, "restore_holds")

    private fun holdFile(storageKey: String): File = File(holdDir, "${safeKey(storageKey)}.hold.json")

    private fun readHoldJournal(storageKey: String): RestoreHoldJournal? {
        val h = holdFile(storageKey)
        if (!h.exists() || h.isDirectory) return null
        return runCatching {
            json.decodeFromString<RestoreHoldJournal>(h.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    /**
     * 合并独立恢复记录：只要挂起日志文件存在（无论 JSON 是否可解析），一律强制挂起自动同步。
     * 可解析时同时抬升恢复代次/恢复修订号，防止旧同步回执误清门禁。
     */
    private fun mergeHold(
        base: SyncBaselineMetadata,
        holdExists: Boolean,
        journal: RestoreHoldJournal?
    ): SyncBaselineMetadata {
        if (!holdExists) return base
        return base.copy(
            awaitingRestoreApproval = true,
            restoreGeneration = maxOf(base.restoreGeneration, journal?.restoreGeneration ?: base.restoreGeneration),
            restoreLocalRevision = maxOf(base.restoreLocalRevision, journal?.restoreLocalRevision ?: base.restoreLocalRevision)
        )
    }

    @Synchronized
    fun loadMetadataDetailed(vaultUuid: String, storageKey: String = vaultUuid): BaselineMetadataLoadResult {
        val f = metaFile(storageKey)
        val holdExists = holdFile(storageKey).exists()
        val journal = if (holdExists) readHoldJournal(storageKey) else null

        if (!f.exists()) {
            if (!holdExists) {
                return BaselineMetadataLoadResult(
                    metadata = SyncBaselineMetadata(vaultUuid = vaultUuid),
                    exists = false
                )
            }
            // 元数据文件丢失但独立恢复记录仍在：保持挂起，绝不因元数据缺失而放开自动同步！
            return BaselineMetadataLoadResult(
                metadata = mergeHold(SyncBaselineMetadata(vaultUuid = vaultUuid), holdExists, journal),
                exists = false,
                error = "同步元数据文件缺失，已根据独立恢复记录保持暂停自动同步"
            )
        }
        if (f.isDirectory) {
            return BaselineMetadataLoadResult(
                metadata = mergeHold(
                    SyncBaselineMetadata(vaultUuid = vaultUuid, awaitingRestoreApproval = true),
                    holdExists,
                    journal
                ),
                exists = true,
                corrupted = true,
                error = "同步元数据目标路径为目录，无法读取"
            )
        }
        return runCatching {
            val decoded = json.decodeFromString<SyncBaselineMetadata>(f.readText(Charsets.UTF_8))
            BaselineMetadataLoadResult(
                metadata = mergeHold(decoded, holdExists, journal),
                exists = true,
                corrupted = false
            )
        }.getOrElse { err ->
            // fail-closed：元数据文件存在但损坏/截断时，默认挂起自动同步等待人工核对（A06 修复）
            BaselineMetadataLoadResult(
                metadata = mergeHold(
                    SyncBaselineMetadata(vaultUuid = vaultUuid, awaitingRestoreApproval = true),
                    holdExists,
                    journal
                ),
                exists = true,
                corrupted = true,
                error = err.message ?: "同步元数据 JSON 解析失败"
            )
        }
    }

    @Synchronized
    fun loadMetadata(vaultUuid: String, storageKey: String = vaultUuid): SyncBaselineMetadata =
        loadMetadataDetailed(vaultUuid, storageKey).metadata

    /**
     * 一次性迁移旧版按纯 `vaultUuid` 存放的同步基线与待上传元数据至当前文件隔离键 `targetStorageKey`（B08 修复）：
     * - 仅当 `targetStorageKey != vaultUuid`、目标元数据尚不存在且旧版元数据存在时执行；
     * - 迁移成功后立即移除旧版文件，避免后续同 rootUuid 的副本文件重复继承待上传计数或历史基线。
     */
    @Synchronized
    fun claimLegacyLayoutIfNeeded(vaultUuid: String, targetStorageKey: String): LegacyBaselineMigrationResult {
        if (targetStorageKey == vaultUuid) {
            return LegacyBaselineMigrationResult(migrated = false)
        }
        val targetMeta = metaFile(targetStorageKey)
        if (targetMeta.exists()) {
            return LegacyBaselineMigrationResult(migrated = false)
        }
        val legacyMeta = metaFile(vaultUuid)
        val legacyKdbx = kdbxFile(vaultUuid)
        if (!legacyMeta.exists() && !legacyKdbx.exists()) {
            return LegacyBaselineMigrationResult(migrated = false)
        }
        return runCatching {
            val legacyLoad = loadMetadataDetailed(vaultUuid, vaultUuid)
            val targetKdbx = kdbxFile(targetStorageKey)
            baseDir.mkdirs()
            if (legacyKdbx.exists() && legacyKdbx.isFile && legacyKdbx.length() > 0L) {
                atomicWriteBytes(targetKdbx, legacyKdbx.readBytes())
            }
            val migratedMeta = legacyLoad.metadata.copy(
                vaultUuid = vaultUuid,
                updatedAtEpochMillis = System.currentTimeMillis()
            )
            writeMetaAtomically(targetStorageKey, migratedMeta)
            if (legacyMeta.exists() && legacyMeta.isFile) legacyMeta.delete()
            if (legacyKdbx.exists() && legacyKdbx.isFile) legacyKdbx.delete()
            LegacyBaselineMigrationResult(
                migrated = true,
                migratedPendingCount = migratedMeta.pendingMutationCount,
                metadata = migratedMeta,
                warning = if (legacyLoad.corrupted) {
                    "旧版同步元数据已迁移但内容损坏，已暂停自动同步等待人工核对"
                } else null
            )
        }.getOrElse { err ->
            LegacyBaselineMigrationResult(
                migrated = false,
                warning = "旧版同步元数据迁移失败：${err.message}"
            )
        }
    }

    /**
     * 读取上次已与指定远端服务器达成一致的共同基线密码库（携带元数据损坏告警）：
     * - 校验元数据文件真实存在且未损坏、KDBX 魔数、已记录的 SHA-256 摘要以及远端绑定身份；
     * - 任一校验不通过则返回 null（安全退回两方合并）；若元数据文件本身损坏则标记 metadataCorrupted=true 且 awaitingRestoreApproval=true。
     */
    @Synchronized
    fun loadBaselineVaultDetailed(
        vaultUuid: String,
        credentials: VaultCredentials,
        codec: VaultCodec,
        expectedBindingKey: String = "",
        storageKey: String = vaultUuid
    ): BaselineVaultLoadResult {
        val metaLoad = loadMetadataDetailed(vaultUuid, storageKey)
        val meta = metaLoad.metadata
        if (metaLoad.corrupted) {
            return BaselineVaultLoadResult(
                baselineVault = null,
                metadata = meta,
                metadataCorrupted = true,
                warningMessage = "检测到同步状态元数据损坏（${metaLoad.error ?: "文件不完整"}），已暂停自动同步等待人工核对"
            )
        }
        val mFile = metaFile(storageKey)
        if (holdFile(storageKey).exists() && !mFile.exists()) {
            // 同步元数据丢失但独立恢复记录仍在：保留挂起门禁，退回两方合并（A06 修复）
            return BaselineVaultLoadResult(
                baselineVault = null,
                metadata = meta,
                metadataCorrupted = false,
                warningMessage = "检测到上次快照恢复尚未确认（同步元数据文件缺失），已根据独立恢复记录保持暂停自动同步"
            )
        }
        val metaExists = metaLoad.exists && mFile.isFile && mFile.length() > 0L
        if (expectedBindingKey.isNotBlank()) {
            if (!metaExists ||
                meta.remoteBindingKey.isBlank() ||
                meta.remoteBindingKey != expectedBindingKey ||
                meta.confirmedDiskSha256.isNullOrBlank()
            ) {
                return BaselineVaultLoadResult(baselineVault = null, metadata = meta)
            }
        }
        val file = kdbxFile(storageKey)
        if (!file.exists() || !file.isFile || file.length() == 0L) {
            return BaselineVaultLoadResult(baselineVault = null, metadata = meta)
        }
        val decoded = runCatching {
            val bytes = file.readBytes()
            if (!KeyFileGenerator.hasValidKdbxMagic(bytes)) return@runCatching null
            if (!meta.confirmedDiskSha256.isNullOrBlank() && sha256Hex(bytes) != meta.confirmedDiskSha256) {
                return@runCatching null
            }
            val v = codec.decodeBytes(bytes, credentials)
            if (v.rootGroupUuid == vaultUuid) v else null
        }.getOrNull()
        return BaselineVaultLoadResult(baselineVault = decoded, metadata = meta)
    }

    @Synchronized
    fun loadBaselineVault(
        vaultUuid: String,
        credentials: VaultCredentials,
        codec: VaultCodec,
        expectedBindingKey: String = "",
        storageKey: String = vaultUuid
    ): Pair<VaultData?, SyncBaselineMetadata> {
        val detailed = loadBaselineVaultDetailed(vaultUuid, credentials, codec, expectedBindingKey, storageKey)
        return detailed.baselineVault to detailed.metadata
    }

    /**
     * 记录一次本地已落盘修改，持久化递增 localRevision（即使重启也能准确知道存在未上传的本地变更）。
     */
    @Synchronized
    fun recordLocalMutation(
        vaultUuid: String,
        storageKey: String = vaultUuid,
        awaitingRestoreApproval: Boolean? = null
    ): SyncBaselineMetadata {
        val prev = loadMetadata(vaultUuid, storageKey)
        val nextRev = prev.localRevision + 1L
        val nextRestoreGen = if (awaitingRestoreApproval == true) prev.restoreGeneration + 1L else prev.restoreGeneration
        val nextRestoreRev = if (awaitingRestoreApproval == true) nextRev else prev.restoreLocalRevision
        val next = prev.copy(
            vaultUuid = vaultUuid,
            localRevision = nextRev,
            updatedAtEpochMillis = System.currentTimeMillis(),
            awaitingRestoreApproval = awaitingRestoreApproval ?: prev.awaitingRestoreApproval,
            restoreGeneration = nextRestoreGen,
            restoreLocalRevision = nextRestoreRev
        )
        writeMetaAtomically(storageKey, next)
        if (awaitingRestoreApproval != null) {
            syncHoldJournal(storageKey, next)
        }
        return next
    }

    /**
     * 快照恢复两阶段预提交（C14 + A06）：
     * 在替换现网 .kdbx 之前先持久化写入恢复挂起标记与递增恢复代次；
     * 若元数据路径不可写（如被目录占用/权限拒绝），在此处直接失败拦截，现网 .kdbx 毫发无损！
     * 返回 (previousMetadataOrNull, committedHoldMetadata)，便于现网替换失败时精准回滚。
     */
    @Synchronized
    fun prepareRestoreHold(
        vaultUuid: String,
        storageKey: String = vaultUuid
    ): Pair<SyncBaselineMetadata?, SyncBaselineMetadata> {
        val prevLoad = loadMetadataDetailed(vaultUuid, storageKey)
        val prev = prevLoad.metadata
        val prevToRollback = if (prevLoad.exists && !prevLoad.corrupted) prev else null
        val nextRev = prev.localRevision + 1L
        val next = prev.copy(
            vaultUuid = vaultUuid,
            localRevision = nextRev,
            updatedAtEpochMillis = System.currentTimeMillis(),
            awaitingRestoreApproval = true,
            restoreGeneration = prev.restoreGeneration + 1L,
            restoreLocalRevision = nextRev
        )
        val hadPriorHold = holdFile(storageKey).exists()
        try {
            // 先落独立恢复记录、再落元数据：任一步失败都必须恢复原先挂起状态并抛出，
            // 让调用方在替换现网 .kdbx 之前就失败退出（现网文件毫发无损）。
            writeHoldJournal(storageKey, next)
            writeMetaAtomically(storageKey, next)
        } catch (err: Exception) {
            if (hadPriorHold || prev.awaitingRestoreApproval) {
                runCatching { writeHoldJournal(storageKey, prev) }
            } else {
                deleteHoldQuietly(storageKey)
            }
            throw err
        }
        return prevToRollback to next
    }

    @Synchronized
    fun rollbackRestoreHold(
        storageKey: String,
        previousMetadata: SyncBaselineMetadata?
    ) {
        runCatching {
            val f = metaFile(storageKey)
            if (previousMetadata == null) {
                if (f.exists() && f.isFile) f.delete()
            } else {
                writeMetaAtomically(storageKey, previousMetadata)
            }
            if (previousMetadata == null || !previousMetadata.awaitingRestoreApproval) {
                deleteHoldQuietly(storageKey)
            } else {
                writeHoldJournal(storageKey, previousMetadata)
            }
        }
    }

    /**
     * 普通保存两阶段预提交（C14）：在调用方覆盖现网 .kdbx 之前先持久化递增本地修订号，
     * 元数据路径被目录占用/不可写时立即失败拦截，绝不让磁盘内容与同步计数脱节。
     * 返回 (previousMetadataOrNull, committedMetadata)，供现网写入失败时回滚。
     */
    @Synchronized
    fun prepareLocalMutation(
        vaultUuid: String,
        storageKey: String = vaultUuid
    ): Pair<SyncBaselineMetadata?, SyncBaselineMetadata> {
        val dest = metaFile(storageKey)
        if (dest.exists() && dest.isDirectory) {
            throw java.io.IOException("同步元数据文件被目录占用，无法写入：${dest.name}")
        }
        if (dest.exists() && !dest.canWrite()) {
            throw java.io.IOException("同步元数据文件不可写：${dest.name}")
        }
        baseDir.mkdirs()
        if (!baseDir.canWrite()) {
            throw java.io.IOException("同步元数据目录不可写：${baseDir.absolutePath}")
        }
        val prevLoad = loadMetadataDetailed(vaultUuid, storageKey)
        val prev = prevLoad.metadata
        val prevToRollback = if (prevLoad.exists && !prevLoad.corrupted) prev else null
        val next = prev.copy(
            vaultUuid = vaultUuid,
            localRevision = prev.localRevision + 1L,
            updatedAtEpochMillis = System.currentTimeMillis()
        )
        writeMetaAtomically(storageKey, next)
        return prevToRollback to next
    }

    @Synchronized
    fun rollbackLocalMutation(
        storageKey: String,
        previousMetadata: SyncBaselineMetadata?
    ) {
        runCatching {
            val f = metaFile(storageKey)
            if (previousMetadata != null) {
                writeMetaAtomically(storageKey, previousMetadata)
            } else {
                if (f.exists() && f.isFile) f.delete()
            }
        }
    }

    @Synchronized
    fun setAwaitingRestoreApproval(
        vaultUuid: String,
        awaiting: Boolean,
        storageKey: String = vaultUuid,
        expectedRestoreGeneration: Long? = null
    ): SyncBaselineMetadata {
        val prev = loadMetadata(vaultUuid, storageKey)
        if (!awaiting && expectedRestoreGeneration != null && expectedRestoreGeneration < prev.restoreGeneration) {
            return prev
        }
        val next = prev.copy(
            vaultUuid = vaultUuid,
            awaitingRestoreApproval = awaiting,
            updatedAtEpochMillis = System.currentTimeMillis()
        )
        writeMetaAtomically(storageKey, next)
        syncHoldJournal(storageKey, next)
        return next
    }

    /**
     * 权威基线提交方法（控制器与回归测试共用）：
     * 仅使用 `result.confirmedRemoteBytes`（实际上传成功或确认一致的远端密文）更新持久化基线，
     * 并校验恢复代次与修订号，防止早于快照恢复发起的在途同步误清后续恢复的待审批门禁（A06 修复）。
     */
    @Synchronized
    fun commitSyncResult(
        vaultUuid: String,
        result: SyncResult,
        startedLocalRevision: Long,
        remoteBindingKey: String = "",
        storageKey: String = vaultUuid,
        startedRestoreGeneration: Long? = null
    ): SyncBaselineMetadata? {
        if (!result.success) return null
        val confirmedBytes = result.confirmedRemoteBytes ?: return null
        return saveConfirmedBaseline(
            vaultUuid = vaultUuid,
            confirmedKdbxBytes = confirmedBytes,
            remoteEtag = result.remoteEtag,
            confirmedRevision = startedLocalRevision,
            remoteBindingKey = remoteBindingKey,
            storageKey = storageKey,
            approvedRestoreGeneration = startedRestoreGeneration,
            localChangedDuringUpload = result.localChangedDuringUpload,
            // 只有「服务器实际持有并已确认」的库模型才能作为单条确认依据；
            // 下载后与本地合并得到的 mergedVault 仅在服务器确认一致（无待上传变更）时代表远端内容。
            confirmedVault = result.confirmedRemoteVault ?: result.mergedVault
        )
    }

    /**
     * 推进持久化共同基线；`confirmedRevision` 为发起本次同步前捕获的本地修订号：
     * - 若上传途中又有新本地写入（prev.localRevision > confirmedRevision），未上传计数不会错误清零；
     * - 若存在未确认的快照恢复（awaitingRestoreApproval），仅当本次同步覆盖了该次恢复修订且未发生上传期并发变更、
     *   且恢复代次匹配时才解除审批门禁，绝不被旧同步回执误清！
     */
    @Synchronized
    fun saveConfirmedBaseline(
        vaultUuid: String,
        confirmedKdbxBytes: ByteArray,
        remoteEtag: String?,
        confirmedRevision: Long,
        remoteBindingKey: String = "",
        storageKey: String = vaultUuid,
        approvedRestoreGeneration: Long? = null,
        localChangedDuringUpload: Boolean = false,
        confirmedVault: VaultData? = null
    ): SyncBaselineMetadata {
        require(KeyFileGenerator.hasValidKdbxMagic(confirmedKdbxBytes)) { "基线文件必须是有效的 KDBX 密文" }
        baseDir.mkdirs()
        atomicWriteBytes(kdbxFile(storageKey), confirmedKdbxBytes)

        val prev = loadMetadata(vaultUuid, storageKey)
        val effectiveLocalRev = maxOf(prev.localRevision, confirmedRevision)
        val effectiveConfirmedRev = maxOf(prev.confirmedLocalRevision, confirmedRevision)
        val effectiveBinding = remoteBindingKey.ifBlank { prev.remoteBindingKey }
        val nextAwaitingRestore = if (!prev.awaitingRestoreApproval) {
            false
        } else {
            val generationMatches = approvedRestoreGeneration == null || approvedRestoreGeneration >= prev.restoreGeneration
            val revisionCoversRestore = confirmedRevision >= prev.restoreLocalRevision && confirmedRevision >= prev.localRevision
            val canClear = !localChangedDuringUpload && generationMatches && revisionCoversRestore
            !canClear
        }
        val nextEntrySyncedVersions = if (confirmedVault == null) {
            // 未提供已确认库模型时（如仅做密文级确认的旧调用路径），原样保留既有单条确认映射。
            prev.entrySyncedVersions
        } else {
            buildEntrySyncStamps(
                confirmedVault = confirmedVault,
                previous = prev.entrySyncedVersions,
                serverVersion = parseServerVersion(remoteEtag)
            )
        }
        val next = prev.copy(
            vaultUuid = vaultUuid,
            confirmedEtag = remoteEtag ?: prev.confirmedEtag,
            confirmedDiskSha256 = sha256Hex(confirmedKdbxBytes),
            localRevision = effectiveLocalRev,
            confirmedLocalRevision = effectiveConfirmedRev,
            updatedAtEpochMillis = System.currentTimeMillis(),
            remoteBindingKey = effectiveBinding,
            awaitingRestoreApproval = nextAwaitingRestore,
            entrySyncedVersions = nextEntrySyncedVersions
        )
        writeMetaAtomically(storageKey, next)
        syncHoldJournal(storageKey, next)
        return next
    }

    /**
     * 从远端 ETag / 版本串解析服务器版本号，兼容 `v123`、`"v123"`（含引号）、`W/"v123"` 与纯数字 `123`；
     * 无法解析时回退 `0L`（表示「版本未知」，绝不被误判为某个具体已同步版本）。
     */
    fun parseServerVersion(remoteEtag: String?): Long {
        val raw = remoteEtag?.trim().orEmpty()
        if (raw.isEmpty()) return 0L
        val cleaned = raw.trim('"', '\'', 'W', '/', ' ', '\t')
        val digits = cleaned.removePrefix("v").removePrefix("V")
        if (digits.isNotEmpty() && digits.all { it.isDigit() }) {
            return digits.toLongOrNull() ?: 0L
        }
        // 兜底：从任意形如 v123 的片段中提取版本号
        return Regex("[vV](\\d+)").find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
    }

    /**
     * 构建「每条密码的真实服务器确认版本映射」：
     * - 内容摘要与上次确认一致且上次已有正版本号 → **保留原先最早确认的版本号**（不随每次同步抬升）；
     * - 内容已变更或首次确认 → 写入本次服务器版本号；
     * - 已不在确认库中的条目（被删除/回收）→ 从映射中移除，避免旧条目污染新库。
     * 绝不把一次整库回执当成「所有条目都已同步」：只有实际出现在确认库里的条目才会获得确认戳。
     */
    private fun buildEntrySyncStamps(
        confirmedVault: VaultData,
        previous: Map<String, EntrySyncStamp>,
        serverVersion: Long,
        nowEpochMillis: Long = System.currentTimeMillis()
    ): Map<String, EntrySyncStamp> {
        val result = LinkedHashMap<String, EntrySyncStamp>(confirmedVault.entries.size)
        for (entry in confirmedVault.entries) {
            val hash = EntryExtensions.computeContentSha256(entry)
            val prevStamp = previous[entry.uuid]
            val stamp = if (prevStamp != null && prevStamp.contentSha256 == hash && prevStamp.confirmedServerVersion > 0L) {
                // 该条目内容自上次确认后未再修改：保留最早确认的版本号与时间
                prevStamp
            } else {
                EntrySyncStamp(
                    contentSha256 = hash,
                    confirmedServerVersion = serverVersion,
                    confirmedAtEpochMillis = nowEpochMillis
                )
            }
            result[entry.uuid] = stamp
        }
        return result
    }

    /**
     * 切换远端服务器或重新绑定时清理旧的远端基线（保留本地修改计数，强制重新建立可信共同版本）。
     * 同时清空单条同步确认映射：换服后旧服务器的版本号毫无意义，绝不沿用。
     */
    @Synchronized
    fun clearRemoteBinding(vaultUuid: String, newBindingKey: String = "", storageKey: String = vaultUuid) {
        kdbxFile(storageKey).delete()
        val prev = loadMetadata(vaultUuid, storageKey)
        writeMetaAtomically(
            storageKey,
            prev.copy(
                vaultUuid = vaultUuid,
                confirmedEtag = null,
                confirmedDiskSha256 = null,
                confirmedLocalRevision = 0L,
                updatedAtEpochMillis = System.currentTimeMillis(),
                remoteBindingKey = newBindingKey,
                entrySyncedVersions = emptyMap()
            )
        )
    }

    private fun writeMetaAtomically(storageKey: String, meta: SyncBaselineMetadata) {
        baseDir.mkdirs()
        val dest = metaFile(storageKey)
        if (dest.isDirectory) {
            throw java.io.IOException("同步元数据文件被目录占用，无法写入：${dest.name}")
        }
        atomicWriteBytes(dest, json.encodeToString(meta).toByteArray(Charsets.UTF_8))
    }

    private fun writeHoldJournal(storageKey: String, meta: SyncBaselineMetadata) {
        holdDir.mkdirs()
        val dest = holdFile(storageKey)
        val journal = RestoreHoldJournal(
            vaultUuid = meta.vaultUuid,
            restoreGeneration = meta.restoreGeneration,
            restoreLocalRevision = meta.restoreLocalRevision
        )
        atomicWriteBytes(dest, json.encodeToString(journal).toByteArray(Charsets.UTF_8))
    }

    /** 元数据写盘成功后同步独立恢复记录：已解除挂起则删除旧日志，仍挂起则刷新代次。 */
    private fun syncHoldJournal(storageKey: String, meta: SyncBaselineMetadata) {
        if (meta.awaitingRestoreApproval) {
            runCatching { writeHoldJournal(storageKey, meta) }
        } else {
            deleteHoldQuietly(storageKey)
        }
    }

    private fun deleteHoldQuietly(storageKey: String) {
        runCatching {
            val h = holdFile(storageKey)
            if (h.exists() && h.isFile) h.delete()
        }
    }

    private fun atomicWriteBytes(dest: File, data: ByteArray) {
        if (dest.isDirectory) {
            throw java.io.IOException("目标路径为目录，拒绝覆盖：${dest.absolutePath}")
        }
        val tmp = File(dest.parentFile, "${dest.name}.tmp.${System.nanoTime()}")
        try {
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
        } catch (err: Exception) {
            runCatching { tmp.delete() }
            throw err
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
