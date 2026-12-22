package com.vaultkeep.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import java.util.UUID

/**
 * 密码库核心领域模型（与具体存储实现解耦，底层映射到 KDBX 4.1）。
 */
@Serializable
data class VaultMetadata(
    val name: String = "我的密码库",
    val description: String = "Created by VaultKeep",
    val generator: String = "VaultKeep",
    val recycleBinUuid: String? = null,
    val lastModifiedEpochMillis: Long = System.currentTimeMillis()
)

@Serializable
data class VaultGroup(
    val uuid: String = UUID.randomUUID().toString(),
    val name: String,
    val parentUuid: String? = null,
    val isRecycleBin: Boolean = false,
    val lastModifiedEpochMillis: Long = System.currentTimeMillis()
)

@Serializable
data class EntryHistoryItem(
    val title: String,
    val username: String,
    val password: String,
    val url: String,
    val notes: String,
    val tags: List<String> = emptyList(),
    val customFields: Map<String, String> = emptyMap(),
    val modifiedEpochMillis: Long,
    val groupUuid: String? = null,
    val isFavorite: Boolean? = null,
    val expires: Boolean? = null,
    val expiryEpochMillis: Long? = null,
    val isDeleted: Boolean = false
)

@Serializable
data class VaultEntry(
    val uuid: String = UUID.randomUUID().toString(),
    val groupUuid: String,
    val title: String,
    val username: String = "",
    val password: String = "",
    val url: String = "",
    val notes: String = "",
    val tags: List<String> = emptyList(),
    val isFavorite: Boolean = false,
    val customFields: Map<String, String> = emptyMap(),
    val createdEpochMillis: Long = System.currentTimeMillis(),
    val lastModifiedEpochMillis: Long = System.currentTimeMillis(),
    val lastAccessedEpochMillis: Long = System.currentTimeMillis(),
    val expires: Boolean = false,
    val expiryEpochMillis: Long? = null,
    val history: List<EntryHistoryItem> = emptyList()
) {
    /**
     * 兼容 KeePassXC 标准的 TOTP 配置字段（customFields["otp"]）。
     */
    val totpUri: String?
        get() = customFields["otp"]?.takeIf { it.isNotBlank() }
            ?: customFields["TOTP"]?.takeIf { it.isNotBlank() }

    val hasTotp: Boolean
        get() = totpUri != null

    /**
     * 是否配置了跨端邮箱取件账户（KDBX 4.1 自定义字段 [CUSTOM_FIELD_MAILBOX_CONFIG]）。
     */
    val isMailboxAccount: Boolean
        get() = !customFields[CUSTOM_FIELD_MAILBOX_CONFIG].isNullOrBlank()

    /**
     * 最近一次确认改密的 Unix 毫秒时间戳（仅当条目显式记录了确认改密时间时可用）；
     * 缺失时健康体检只能退化为参考「最后编辑时间」。
     */
    val passwordChangedAtEpochMillis: Long?
        get() = customFields[CUSTOM_FIELD_PWD_CHANGED_AT]?.toLongOrNull()

    /**
     * 用于判断是否发生实质性内容变更（忽略访问时间）。
     */
    fun hasSameContentAs(other: VaultEntry): Boolean {
        return title == other.title &&
            username == other.username &&
            password == other.password &&
            url == other.url &&
            notes == other.notes &&
            tags == other.tags &&
            isFavorite == other.isFavorite &&
            groupUuid == other.groupUuid &&
            expires == other.expires &&
            expiryEpochMillis == other.expiryEpochMillis &&
            customFields == other.customFields
    }

    fun toHistoryItem(): EntryHistoryItem = EntryHistoryItem(
        title = title,
        username = username,
        password = password,
        url = url,
        notes = notes,
        tags = tags,
        customFields = customFields,
        modifiedEpochMillis = lastModifiedEpochMillis,
        groupUuid = groupUuid,
        isFavorite = isFavorite,
        expires = expires,
        expiryEpochMillis = expiryEpochMillis
    )

    companion object {
        /** 记录「最近一次确认改密时间」（Unix 毫秒）的自定义字段键。 */
        const val CUSTOM_FIELD_PWD_CHANGED_AT = "vk_pwd_changed_at"

        /** 一次性恢复码清单（JSON 数组，含已用/已用时间状态），存放在加密 KDBX 自定义字段中。 */
        const val CUSTOM_FIELD_RECOVERY_CODES = "vk_recovery_codes"

        /** 安全改密助手的旧/新密码双版本暂存（JSON），崩溃后仍可在解锁时恢复未完成的改密流程。 */
        const val CUSTOM_FIELD_PENDING_ROTATION = "vk_pending_rotation"

        /** Passkey 凭据元数据清单（JSON 数组），为系统凭据架构演进预留 KDBX 持久化格式。 */
        const val CUSTOM_FIELD_PASSKEYS = "vk_passkeys_json"

        /** 标记该条目属于应急联系人/关键凭据（值为 "1"/"true" 时生效），供应急访问流程优先展示。 */
        const val CUSTOM_FIELD_EMERGENCY_CRITICAL = "vk_emergency_critical"

        /** 跨端邮箱取件账户配置（JSON，见 com.vaultkeep.core.mail.MailboxAccountConfig），存放于加密 KDBX 自定义字段。 */
        const val CUSTOM_FIELD_MAILBOX_CONFIG = "vk_mailbox_config"
    }
}

@Serializable
data class DeletedObjectRecord(
    val uuid: String,
    val deletionEpochMillis: Long
)

@Serializable
data class VaultData(
    val metadata: VaultMetadata,
    val rootGroupUuid: String,
    val groups: List<VaultGroup>,
    val entries: List<VaultEntry>,
    val deletedObjects: List<DeletedObjectRecord> = emptyList(),
    @Transient
    val nativeKotpassBackup: Any? = null
) {
    /**
     * 递归收集回收站根分组及其全部子孙分组 UUID（防环路 BFS），
     * 确保回收站子目录下的条目绝不会被误判为活跃账号。
     */
    fun recycleBinGroupUuids(): Set<String> {
        val roots = buildSet {
            metadata.recycleBinUuid?.takeIf { it.isNotBlank() }?.let { add(it) }
            groups.filter { it.isRecycleBin }.forEach { add(it.uuid) }
        }
        if (roots.isEmpty()) return emptySet()
        val childrenByParent = groups.groupBy { it.parentUuid }
        val result = LinkedHashSet<String>(roots)
        val queue = ArrayDeque<String>(roots)
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (child in childrenByParent[cur].orEmpty()) {
                if (result.add(child.uuid)) {
                    queue.addLast(child.uuid)
                }
            }
        }
        return result
    }

    fun activeGroups(): List<VaultGroup> {
        val recycleUuids = recycleBinGroupUuids()
        return if (recycleUuids.isEmpty()) groups else groups.filter { it.uuid !in recycleUuids }
    }

    fun defaultActiveGroupUuid(): String {
        val active = activeGroups()
        return active.firstOrNull { it.uuid != rootGroupUuid }?.uuid
            ?: active.firstOrNull()?.uuid
            ?: rootGroupUuid
    }

    fun activeEntries(): List<VaultEntry> {
        val recycleUuids = recycleBinGroupUuids()
        return if (recycleUuids.isEmpty()) entries else entries.filter { it.groupUuid !in recycleUuids }
    }

    fun recycleBinEntries(): List<VaultEntry> {
        val recycleUuids = recycleBinGroupUuids()
        return if (recycleUuids.isEmpty()) emptyList() else entries.filter { it.groupUuid in recycleUuids }
    }

    /**
     * 业务内容一致性比较（忽略访问时间、元刷新时间及加密随机盐，用于消除无变更空同步重复写盘）。
     */
    fun hasSameSemanticContentAs(other: VaultData): Boolean {
        if (rootGroupUuid != other.rootGroupUuid) return false
        if (metadata.name != other.metadata.name || metadata.description != other.metadata.description) return false
        if (metadata.recycleBinUuid != other.metadata.recycleBinUuid) return false

        val g1 = groups.associateBy { it.uuid }
        val g2 = other.groups.associateBy { it.uuid }
        if (g1.keys != g2.keys) return false
        for ((id, groupA) in g1) {
            val groupB = g2[id] ?: return false
            if (groupA.name != groupB.name || groupA.parentUuid != groupB.parentUuid || groupA.isRecycleBin != groupB.isRecycleBin) {
                return false
            }
        }

        val e1 = entries.associateBy { it.uuid }
        val e2 = other.entries.associateBy { it.uuid }
        if (e1.keys != e2.keys) return false
        for ((id, entryA) in e1) {
            val entryB = e2[id] ?: return false
            if (!entryA.hasSameContentAs(entryB)) return false
            if (entryA.history != entryB.history) return false
        }

        val d1 = deletedObjects.associate { it.uuid to it.deletionEpochMillis }
        val d2 = other.deletedObjects.associate { it.uuid to it.deletionEpochMillis }
        return d1 == d2
    }
}

/**
 * 复合凭据：支持「仅主密码」或「主密码 + 密钥文件(.keyx) 物理分离」。
 */
data class VaultCredentials(
    val masterPassword: String,
    val keyFileBytes: ByteArray? = null,
    val keyFileName: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VaultCredentials) return false
        return masterPassword == other.masterPassword &&
            keyFileName == other.keyFileName &&
            keyFileBytes.contentEquals(other.keyFileBytes)
    }

    override fun hashCode(): Int {
        var result = masterPassword.hashCode()
        result = 31 * result + (keyFileBytes?.contentHashCode() ?: 0)
        result = 31 * result + (keyFileName?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "VaultCredentials(masterPassword=***, hasKeyFile=${keyFileBytes != null}, keyFileName=$keyFileName)"
}

enum class PasswordStrengthLevel(val label: String, val scoreWeight: Int) {
    VERY_WEAK("极弱", 15),
    WEAK("较弱", 35),
    FAIR("一般", 60),
    STRONG("强", 85),
    VERY_STRONG("极强", 100)
}

data class PasswordStrength(
    val entropyBits: Double,
    val level: PasswordStrengthLevel,
    val hints: List<String>
)

data class PasswordGeneratorOptions(
    val length: Int = 16,
    val includeUppercase: Boolean = true,
    val includeLowercase: Boolean = true,
    val includeDigits: Boolean = true,
    val includeSymbols: Boolean = true,
    val excludeAmbiguous: Boolean = true
)

data class PassphraseOptions(
    val wordCount: Int = 4,
    val separator: String = "-",
    val capitalize: Boolean = true,
    val includeNumber: Boolean = true
)

enum class SecurityIssueType(val label: String) {
    WEAK_PASSWORD("弱密码"),
    REUSED_PASSWORD("重复密码"),
    OLD_PASSWORD("长期未编辑 / 待核对"),
    EMPTY_PASSWORD("密码为空")
}

data class SecurityIssue(
    val entryUuid: String,
    val entryTitle: String,
    val username: String,
    val type: SecurityIssueType,
    val detail: String
)

data class SecurityAuditReport(
    val totalActiveEntries: Int,
    val healthScore: Int,
    val weakCount: Int,
    val reusedCount: Int,
    val oldCount: Int,
    val issues: List<SecurityIssue>
)

@Serializable
enum class SyncMode(val displayName: String, val description: String) {
    LOCAL_ONLY("纯本地离线", "仅保存在本机加密库，可手动导出/导入加密备份"),
    PRIVATE_SYNC_V1("方案 B · 私人实时同步服（推荐）", "Go + SQLite + WebSocket 1-2 秒实时推送、单设备独立授权与吊销"),
    LOCAL_FOLDER("本地文件夹 / 网盘目录", "同步到本机指定目录（适配 Syncthing / OneDrive / NAS 挂载盘）"),
    WEBDAV("WebDAV（坚果云 / NAS / Nextcloud）", "通过标准 WebDAV 协议同步 .kdbx 密文"),
    SELF_HOSTED_SERVER("自建 WebDAV（兼容模式）", "连接自建 Caddy/WebDAV 同步服（支持证书指纹锁定）"),
    LAN_DIRECT("局域网 Wi-Fi 直连同步", "手机与电脑在同一 Wi-Fi 下通过 5 分钟有效的随机密钥加密直连，不经过外网")
}

@Serializable
data class SyncConfig(
    val mode: SyncMode = SyncMode.LOCAL_ONLY,
    val localFolderPath: String = "",
    val webDavUrl: String = "",
    val webDavUsername: String = "",
    val webDavPassword: String = "",
    val remoteFileName: String = "vault.kdbx",
    val tlsCertSha256Pin: String = "",
    val customHeaders: Map<String, String> = emptyMap(),
    val lanPeerHost: String = "",
    val lanPeerPort: Int = 18443,
    val lanPairingCode: String = "",
    // 方案 B（PRIVATE_SYNC_V1）专属字段
    val privateSyncUrl: String = "",
    val privateSyncCertPin: String = "",
    val privateSyncVaultId: String = "",
    val privateSyncDeviceId: String = "",
    val privateSyncDeviceName: String = "",
    val privateSyncAccessToken: String = "",
    val privateSyncServerId: String = "",
    val privateSyncServerName: String = "",
    val syncEnabled: Boolean = true,
    val autoSyncOnSave: Boolean = true,
    val autoPullOnUnlock: Boolean = true,
    val realtimePushEnabled: Boolean = true,
    val autoUploadDebounceMillis: Long = 1500L,
    val foregroundPollSeconds: Int = 60,
    val androidPeriodicMinutes: Int = 30,
    val wifiOnlyOnMetered: Boolean = false
)

@Serializable
data class VaultConflictRecord(
    val id: String = UUID.randomUUID().toString(),
    val entryUuid: String,
    val title: String,
    val localSnapshot: EntryHistoryItem,
    val remoteSnapshot: EntryHistoryItem,
    val changedFields: List<String> = emptyList(),
    val detectedAtEpochMillis: Long = System.currentTimeMillis(),
    val localSnapshotSha256: String = "",
    val remoteSnapshotSha256: String = "",
    val localSourceLabel: String = "本机版本",
    val remoteSourceLabel: String = "远端版本"
)

data class MergeStats(
    val entriesAddedFromRemote: Int = 0,
    val entriesUpdatedFromRemote: Int = 0,
    val entriesDeletedByTombstone: Int = 0,
    val conflictsPreservedInHistory: Int = 0
)

data class SyncResult(
    val success: Boolean,
    val message: String,
    val mergedVault: VaultData? = null,
    val mergeStats: MergeStats = MergeStats(),
    val conflicts: List<VaultConflictRecord> = emptyList(),
    val remoteEtag: String? = null,
    val convergedWithRemote: Boolean = false,
    val timestampEpochMillis: Long = System.currentTimeMillis(),
    val confirmedRemoteBytes: ByteArray? = null,
    val confirmedRemoteVault: VaultData? = null,
    val localChangedDuringUpload: Boolean = false
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SyncResult) return false
        return success == other.success &&
            message == other.message &&
            mergedVault == other.mergedVault &&
            mergeStats == other.mergeStats &&
            conflicts == other.conflicts &&
            remoteEtag == other.remoteEtag &&
            convergedWithRemote == other.convergedWithRemote &&
            timestampEpochMillis == other.timestampEpochMillis &&
            confirmedRemoteBytes.contentEquals(other.confirmedRemoteBytes) &&
            confirmedRemoteVault == other.confirmedRemoteVault &&
            localChangedDuringUpload == other.localChangedDuringUpload
    }

    override fun hashCode(): Int {
        var result = success.hashCode()
        result = 31 * result + message.hashCode()
        result = 31 * result + (mergedVault?.hashCode() ?: 0)
        result = 31 * result + mergeStats.hashCode()
        result = 31 * result + conflicts.hashCode()
        result = 31 * result + (remoteEtag?.hashCode() ?: 0)
        result = 31 * result + convergedWithRemote.hashCode()
        result = 31 * result + timestampEpochMillis.hashCode()
        result = 31 * result + (confirmedRemoteBytes?.contentHashCode() ?: 0)
        result = 31 * result + (confirmedRemoteVault?.hashCode() ?: 0)
        result = 31 * result + localChangedDuringUpload.hashCode()
        return result
    }
}
