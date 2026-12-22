package com.vaultkeep.core.crypto

import app.keemobile.kotpass.constants.BasicField
import app.keemobile.kotpass.constants.PredefinedIcon
import app.keemobile.kotpass.cryptography.EncryptedValue
import app.keemobile.kotpass.database.Credentials
import app.keemobile.kotpass.database.KeePassDatabase
import app.keemobile.kotpass.database.decode
import app.keemobile.kotpass.database.encode
import app.keemobile.kotpass.database.header.KdfParameters
import app.keemobile.kotpass.models.CustomDataValue
import app.keemobile.kotpass.models.DatabaseContent
import app.keemobile.kotpass.models.DeletedObject
import app.keemobile.kotpass.models.Entry
import app.keemobile.kotpass.models.EntryFields
import app.keemobile.kotpass.models.EntryValue
import app.keemobile.kotpass.models.FormatVersion
import app.keemobile.kotpass.models.Group
import app.keemobile.kotpass.models.Meta
import app.keemobile.kotpass.models.TimeData
import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.model.DeletedObjectRecord
import com.vaultkeep.core.model.EntryHistoryItem
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.model.VaultGroup
import com.vaultkeep.core.model.VaultMetadata
import com.vaultkeep.core.sync.VaultCodec
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

/**
 * 基于 Kotpass 的无损 KDBX 4.1 加密仓库实现（完全兼容 KeePassXC / KeePassDX）：
 * - 显式输出标准 KDBX 4.1 文件头（FormatVersion(4, 1) -> bytes 8..11 为 01 00 04 00）
 * - KDF：Argon2id（默认 32 MiB / 3 迭代 / 2 并行度）
 * - 无损回写：读取已有 KDBX 时在 VaultData.nativeKotpassBackup 保留原生 Kotpass 树，
 *   保存时按 UUID 局部修补，无损保留 expires/expiryTime、二进制附件、自定义图标、AutoType、受保护自定义字段与未知 customData！
 */
class KdbxVaultRepository(
    private val argon2MemoryBytes: ULong = 32UL * 1024UL * 1024UL,
    private val argon2Iterations: ULong = 3UL,
    private val argon2Parallelism: UInt = 2U
) : VaultCodec {

    private val secureRandom = SecureRandom()

    companion object {
        private const val FAVORITE_CUSTOM_DATA_KEY = "vaultkeep_favorite"
        private const val FAVORITE_TAG = "favorite"
        private val BASIC_FIELD_KEYS = setOf(
            BasicField.Title.key,
            BasicField.UserName.key,
            BasicField.Password.key,
            BasicField.Url.key,
            BasicField.Notes.key
        )
    }

    fun createNewVault(
        vaultName: String = "我的密码库",
        description: String = "VaultKeep KDBX 4.1 本地优先加密库"
    ): VaultData {
        val now = System.currentTimeMillis()
        val rootUuid = UUID.randomUUID().toString()
        val recycleUuid = UUID.randomUUID().toString()

        val defaultGroups = listOf(
            VaultGroup(uuid = rootUuid, name = vaultName, parentUuid = null, lastModifiedEpochMillis = now),
            VaultGroup(name = "社交与日常", parentUuid = rootUuid, lastModifiedEpochMillis = now),
            VaultGroup(name = "工作与开发", parentUuid = rootUuid, lastModifiedEpochMillis = now),
            VaultGroup(name = "金融与支付", parentUuid = rootUuid, lastModifiedEpochMillis = now),
            VaultGroup(name = "服务器与运维", parentUuid = rootUuid, lastModifiedEpochMillis = now),
            VaultGroup(
                uuid = recycleUuid,
                name = "回收站",
                parentUuid = rootUuid,
                isRecycleBin = true,
                lastModifiedEpochMillis = now
            )
        )

        return VaultData(
            metadata = VaultMetadata(
                name = vaultName,
                description = description,
                generator = "VaultKeep",
                recycleBinUuid = recycleUuid,
                lastModifiedEpochMillis = now
            ),
            rootGroupUuid = rootUuid,
            groups = defaultGroups,
            entries = emptyList(),
            deletedObjects = emptyList()
        )
    }

    fun loadFromFile(file: File, credentials: VaultCredentials): VaultData {
        require(file.exists()) { "密码库文件不存在：${file.absolutePath}" }
        val bytes = file.readBytes()
        return decodeBytes(bytes, credentials)
    }

    fun saveToFile(
        file: File,
        vault: VaultData,
        credentials: VaultCredentials,
        backupManager: RollingBackupManager? = null
    ): ByteArray {
        val bytes = encodeToBytes(vault, credentials)
        if (backupManager != null) {
            backupManager.atomicWriteKdbx(file, bytes, createSnapshotBeforeOverwrite = true)
        } else {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        }
        return bytes
    }

    override fun decodeBytes(bytes: ByteArray, credentials: VaultCredentials): VaultData {
        require(KeyFileGenerator.hasValidKdbxMagic(bytes)) { "文件不是有效的 KDBX 密码库格式" }
        val kotpassCreds = toKotpassCredentials(credentials)
        val db = ByteArrayInputStream(bytes).use { input ->
            KeePassDatabase.decode(input, kotpassCreds)
        }
        return fromKotpassDatabase(db)
    }

    override fun encodeToBytes(vault: VaultData, credentials: VaultCredentials): ByteArray {
        val kotpassCreds = toKotpassCredentials(credentials)
        val db = toKotpassDatabase(vault, kotpassCreds)
        val out = ByteArrayOutputStream()
        db.encode(out)
        return out.toByteArray()
    }

    private fun toKotpassCredentials(credentials: VaultCredentials): Credentials {
        val pass = EncryptedValue.fromString(credentials.masterPassword)
        val keyBytes = credentials.keyFileBytes
        val hasNamedKeyFile = !credentials.keyFileName.isNullOrBlank()
        if (keyBytes != null || hasNamedKeyFile) {
            require(keyBytes != null && keyBytes.isNotEmpty()) {
                "选中的密钥文件为空（0 字节）或不可读，拒绝回退为仅主密码保护"
            }
            // 防御性拷贝：避免底层 Kotpass 对原始 32 字节二进制密钥数组产生任何就地修改或污染
            return Credentials.from(pass, keyBytes.copyOf())
        }
        return Credentials.from(pass)
    }

    private fun fromKotpassDatabase(db: KeePassDatabase): VaultData {
        val content = db.content
        val meta = content.meta
        val rootGroup = content.group
        val recycleUuid = meta.recycleBinUuid?.toString()

        val groups = mutableListOf<VaultGroup>()
        val entries = mutableListOf<VaultEntry>()

        fun collectGroup(group: Group, parentUuid: String?) {
            val gUuid = group.uuid.toString()
            groups += VaultGroup(
                uuid = gUuid,
                name = group.name,
                parentUuid = parentUuid,
                isRecycleBin = (recycleUuid != null && gUuid == recycleUuid),
                lastModifiedEpochMillis = group.times?.lastModificationTime?.toEpochMilli()
                    ?: System.currentTimeMillis()
            )

            group.entries.forEach { e ->
                entries += fromKotpassEntry(e, gUuid)
            }
            group.groups.forEach { child ->
                collectGroup(child, gUuid)
            }
        }

        collectGroup(rootGroup, null)

        val deletedObjects = content.deletedObjects.map {
            DeletedObjectRecord(
                uuid = it.id.toString(),
                deletionEpochMillis = it.deletionTime.toEpochMilli()
            )
        }

        return VaultData(
            metadata = VaultMetadata(
                name = meta.name.ifBlank { rootGroup.name.ifBlank { "我的密码库" } },
                description = meta.description,
                generator = meta.generator.ifBlank { "VaultKeep" },
                recycleBinUuid = recycleUuid,
                lastModifiedEpochMillis = meta.settingsChanged?.toEpochMilli() ?: System.currentTimeMillis()
            ),
            rootGroupUuid = rootGroup.uuid.toString(),
            groups = groups,
            entries = entries,
            deletedObjects = deletedObjects,
            nativeKotpassBackup = db
        )
    }

    private fun fromKotpassEntry(entry: Entry, groupUuid: String): VaultEntry {
        val fields = entry.fields
        val title = fields.title?.content.orEmpty()
        val username = fields.userName?.content.orEmpty()
        val password = fields.password?.content.orEmpty()
        val url = fields.url?.content.orEmpty()
        val notes = fields.notes?.content.orEmpty()

        val customFields = linkedMapOf<String, String>()
        for ((k, v) in fields) {
            if (k !in BASIC_FIELD_KEYS) {
                customFields[k] = v.content
            }
        }

        val favByCustomData = entry.customData[FAVORITE_CUSTOM_DATA_KEY]?.value.equals("true", ignoreCase = true)
        val favByTag = entry.tags.any { it.equals(FAVORITE_TAG, ignoreCase = true) }
        val cleanTags = entry.tags.filterNot { it.equals(FAVORITE_TAG, ignoreCase = true) }

        val historyItems = entry.history.map { h ->
            val hCustom = linkedMapOf<String, String>()
            for ((k, v) in h.fields) {
                if (k !in BASIC_FIELD_KEYS) hCustom[k] = v.content
            }
            EntryHistoryItem(
                title = h.fields.title?.content.orEmpty(),
                username = h.fields.userName?.content.orEmpty(),
                password = h.fields.password?.content.orEmpty(),
                url = h.fields.url?.content.orEmpty(),
                notes = h.fields.notes?.content.orEmpty(),
                tags = h.tags.filterNot { it.equals(FAVORITE_TAG, ignoreCase = true) },
                customFields = hCustom,
                modifiedEpochMillis = h.times?.lastModificationTime?.toEpochMilli() ?: 0L
            )
        }

        val times = entry.times
        val now = System.currentTimeMillis()
        return VaultEntry(
            uuid = entry.uuid.toString(),
            groupUuid = groupUuid,
            title = title,
            username = username,
            password = password,
            url = url,
            notes = notes,
            tags = cleanTags,
            isFavorite = favByCustomData || favByTag,
            customFields = customFields,
            createdEpochMillis = times?.creationTime?.toEpochMilli() ?: now,
            lastModifiedEpochMillis = times?.lastModificationTime?.toEpochMilli() ?: now,
            lastAccessedEpochMillis = times?.lastAccessTime?.toEpochMilli() ?: now,
            expires = times?.expires ?: false,
            expiryEpochMillis = times?.expiryTime?.toEpochMilli(),
            history = historyItems
        )
    }

    private fun toKotpassDatabase(vault: VaultData, credentials: Credentials): KeePassDatabase.Ver4x {
        val originalDb = vault.nativeKotpassBackup as? KeePassDatabase
        val originalMeta = originalDb?.content?.meta
        val recycleUuid = vault.metadata.recycleBinUuid?.let { safeUuid(it) }

        val meta = if (originalMeta != null) {
            originalMeta.copy(
                generator = "VaultKeep",
                name = vault.metadata.name,
                description = vault.metadata.description,
                recycleBinEnabled = recycleUuid != null,
                recycleBinUuid = recycleUuid,
                settingsChanged = Instant.ofEpochMilli(vault.metadata.lastModifiedEpochMillis)
            )
        } else {
            Meta(
                generator = "VaultKeep",
                name = vault.metadata.name,
                description = vault.metadata.description,
                recycleBinEnabled = recycleUuid != null,
                recycleBinUuid = recycleUuid,
                settingsChanged = Instant.ofEpochMilli(vault.metadata.lastModifiedEpochMillis)
            )
        }

        // 收集原 Kotpass 数据库中的所有 Group 和 Entry，以便按 UUID 局部无损合并
        val originalGroupsByUuid = mutableMapOf<String, Group>()
        val originalEntriesByUuid = mutableMapOf<String, Entry>()
        if (originalDb != null) {
            fun indexGroup(g: Group) {
                originalGroupsByUuid[g.uuid.toString()] = g
                g.entries.forEach { e -> originalEntriesByUuid[e.uuid.toString()] = e }
                g.groups.forEach { child -> indexGroup(child) }
            }
            indexGroup(originalDb.content.group)
        }

        val baseDb = if (originalDb is KeePassDatabase.Ver4x) {
            originalDb.copy(credentials = credentials)
        } else {
            KeePassDatabase.Ver4x.create(
                vault.metadata.name,
                meta,
                credentials,
                secureRandom
            )
        }

        // 显式使用标准 KDBX 4.1 文件头（01 00 04 00）与均衡的 Argon2id 参数
        val salt = ByteArray(32).also { secureRandom.nextBytes(it) }.toByteString()
        val argon2id = KdfParameters.Argon2(
            variant = KdfParameters.Argon2.Variant.Argon2id,
            salt = salt,
            parallelism = argon2Parallelism,
            memory = argon2MemoryBytes,
            iterations = argon2Iterations,
            version = 0x13U,
            secretKey = null,
            associatedData = null
        )
        val tunedHeader = baseDb.header.copy(
            version = FormatVersion(4, 1),
            kdfParameters = argon2id
        )

        val rootGroupModel = buildKotpassGroupTree(vault, originalGroupsByUuid, originalEntriesByUuid)
        val deletedObjects = vault.deletedObjects.map {
            DeletedObject(
                id = safeUuid(it.uuid),
                deletionTime = Instant.ofEpochMilli(it.deletionEpochMillis)
            )
        }

        val content = DatabaseContent(
            meta = meta,
            group = rootGroupModel,
            deletedObjects = deletedObjects
        )

        return baseDb.copy(
            header = tunedHeader,
            content = content
        )
    }

    private fun buildKotpassGroupTree(
        vault: VaultData,
        originalGroupsByUuid: Map<String, Group>,
        originalEntriesByUuid: Map<String, Entry>
    ): Group {
        val uniqueGroupsByUuid = linkedMapOf<String, VaultGroup>()
        vault.groups.forEach { g ->
            uniqueGroupsByUuid.putIfAbsent(g.uuid, g)
        }
        val rootVaultGroup = uniqueGroupsByUuid[vault.rootGroupUuid]
            ?: VaultGroup(uuid = vault.rootGroupUuid, name = vault.metadata.name)
        uniqueGroupsByUuid[vault.rootGroupUuid] = rootVaultGroup

        // 严格保证所有非根分组从 rootGroupUuid 可达（修复环路与父节点已删除造成的孤儿分组，防止静默丢条目）
        val nonRootGroups = uniqueGroupsByUuid.values.filter { it.uuid != vault.rootGroupUuid }
        val effectiveParent = mutableMapOf<String, String>()
        val reachable = mutableSetOf(vault.rootGroupUuid)

        var progress = true
        while (progress) {
            progress = false
            for (g in nonRootGroups) {
                if (g.uuid in reachable) continue
                val p = g.parentUuid ?: vault.rootGroupUuid
                if (p in reachable) {
                    effectiveParent[g.uuid] = p
                    reachable += g.uuid
                    progress = true
                }
            }
        }

        val remaining = nonRootGroups.filter { it.uuid !in reachable }.associateBy { it.uuid }.toMutableMap()
        while (remaining.isNotEmpty()) {
            val missingParentRoots = remaining.values
                .filter { g -> g.parentUuid == null || g.parentUuid !in uniqueGroupsByUuid || g.parentUuid == g.uuid }
                .sortedBy { it.uuid }
            val rootsToAttach = if (missingParentRoots.isNotEmpty()) {
                missingParentRoots
            } else {
                // 纯环路：按 (lastModifiedEpochMillis, uuid) 确定性选取破环点挂回根节点，保持合并交换律
                listOf(
                    remaining.values.minWith(
                        compareBy<VaultGroup>({ it.lastModifiedEpochMillis }, { it.uuid })
                    )
                )
            }
            for (anchor in rootsToAttach) {
                effectiveParent[anchor.uuid] = vault.rootGroupUuid
                reachable += anchor.uuid
                remaining.remove(anchor.uuid)
            }
            var innerProgress = true
            while (innerProgress) {
                innerProgress = false
                for (g in remaining.values.sortedBy { it.uuid }) {
                    val p = g.parentUuid
                    if (p != null && p in reachable) {
                        effectiveParent[g.uuid] = p
                        reachable += g.uuid
                        remaining.remove(g.uuid)
                        innerProgress = true
                    }
                }
            }
        }

        val groupsByParent = nonRootGroups.groupBy { effectiveParent[it.uuid] ?: vault.rootGroupUuid }
        val entriesByGroup = vault.entries.groupBy { it.groupUuid }
        val knownGroupUuids = reachable
        val orphanEntries = vault.entries.filter { it.groupUuid !in knownGroupUuids }
        var writtenEntryCount = 0

        fun buildNode(group: VaultGroup, extraEntries: List<VaultEntry> = emptyList()): Group {
            val childGroups = groupsByParent[group.uuid].orEmpty().map { buildNode(it) }
            val ownEntries = (entriesByGroup[group.uuid].orEmpty() + extraEntries).map {
                writtenEntryCount++
                toKotpassEntry(it, originalEntriesByUuid[it.uuid])
            }
            val modInstant = Instant.ofEpochMilli(group.lastModifiedEpochMillis)
            val orig = originalGroupsByUuid[group.uuid]

            return if (orig != null) {
                orig.copy(
                    name = group.name,
                    times = (orig.times ?: TimeData.create(modInstant)).copy(
                        lastModificationTime = modInstant
                    ),
                    groups = childGroups,
                    entries = ownEntries
                )
            } else {
                Group(
                    uuid = safeUuid(group.uuid),
                    name = group.name,
                    icon = if (group.isRecycleBin) PredefinedIcon.TrashBin else PredefinedIcon.Folder,
                    times = TimeData(
                        creationTime = modInstant,
                        lastAccessTime = modInstant,
                        lastModificationTime = modInstant,
                        locationChanged = modInstant,
                        expiryTime = null,
                        expires = false,
                        usageCount = 0
                    ),
                    groups = childGroups,
                    entries = ownEntries
                )
            }
        }

        val builtRoot = buildNode(rootVaultGroup, orphanEntries)
        check(writtenEntryCount == vault.entries.size) {
            "KDBX 序列化一致性校验失败：预期写入 ${vault.entries.size} 条，实际仅写入 $writtenEntryCount 条"
        }
        return builtRoot
    }

    private fun toKotpassEntry(entry: VaultEntry, orig: Entry?): Entry {
        val fieldMap = linkedMapOf<String, EntryValue>(
            BasicField.Title.key to EntryValue.Plain(entry.title),
            BasicField.UserName.key to EntryValue.Plain(entry.username),
            BasicField.Password.key to EntryValue.Encrypted(EncryptedValue.fromString(entry.password)),
            BasicField.Url.key to EntryValue.Plain(entry.url),
            BasicField.Notes.key to EntryValue.Plain(entry.notes)
        )
        entry.customFields.forEach { (k, v) ->
            if (k.isNotBlank() && k !in BASIC_FIELD_KEYS) {
                // 若原 Kotpass 条目中该自定义字段为受保护加密字段（EntryValue.Encrypted），则无损保持加密形态
                val wasProtected = orig?.fields?.get(k) is EntryValue.Encrypted
                fieldMap[k] = if (wasProtected) {
                    EntryValue.Encrypted(EncryptedValue.fromString(v))
                } else {
                    EntryValue.Plain(v)
                }
            }
        }

        val mergedCustomData = (orig?.customData ?: emptyMap()).toMutableMap()
        if (entry.isFavorite) {
            mergedCustomData[FAVORITE_CUSTOM_DATA_KEY] = CustomDataValue(
                value = "true",
                lastModified = Instant.ofEpochMilli(entry.lastModifiedEpochMillis)
            )
        } else {
            mergedCustomData.remove(FAVORITE_CUSTOM_DATA_KEY)
        }

        val tags = if (entry.isFavorite && entry.tags.none { it.equals(FAVORITE_TAG, ignoreCase = true) }) {
            entry.tags + FAVORITE_TAG
        } else {
            entry.tags
        }

        val historyEntries = entry.history.map { h ->
            val hFields = linkedMapOf<String, EntryValue>(
                BasicField.Title.key to EntryValue.Plain(h.title),
                BasicField.UserName.key to EntryValue.Plain(h.username),
                BasicField.Password.key to EntryValue.Encrypted(EncryptedValue.fromString(h.password)),
                BasicField.Url.key to EntryValue.Plain(h.url),
                BasicField.Notes.key to EntryValue.Plain(h.notes)
            )
            h.customFields.forEach { (k, v) ->
                if (k.isNotBlank() && k !in BASIC_FIELD_KEYS) {
                    hFields[k] = EntryValue.Plain(v)
                }
            }
            val hTime = Instant.ofEpochMilli(h.modifiedEpochMillis)
            Entry(
                uuid = safeUuid(entry.uuid),
                times = TimeData(
                    creationTime = Instant.ofEpochMilli(entry.createdEpochMillis),
                    lastAccessTime = hTime,
                    lastModificationTime = hTime,
                    locationChanged = hTime,
                    expiryTime = null,
                    expires = false,
                    usageCount = 0
                ),
                fields = EntryFields(hFields),
                tags = h.tags
            )
        }

        val newTimes = TimeData(
            creationTime = Instant.ofEpochMilli(entry.createdEpochMillis),
            lastAccessTime = Instant.ofEpochMilli(entry.lastAccessedEpochMillis),
            lastModificationTime = Instant.ofEpochMilli(entry.lastModifiedEpochMillis),
            locationChanged = orig?.times?.locationChanged ?: Instant.ofEpochMilli(entry.lastModifiedEpochMillis),
            expiryTime = entry.expiryEpochMillis?.let { Instant.ofEpochMilli(it) },
            expires = entry.expires,
            usageCount = orig?.times?.usageCount ?: 0
        )

        return if (orig != null) {
            orig.copy(
                times = newTimes,
                fields = EntryFields(fieldMap),
                tags = tags,
                history = historyEntries,
                customData = mergedCustomData
            )
        } else {
            Entry(
                uuid = safeUuid(entry.uuid),
                times = newTimes,
                fields = EntryFields(fieldMap),
                tags = tags,
                history = historyEntries,
                customData = mergedCustomData
            )
        }
    }

    private fun safeUuid(raw: String): UUID =
        runCatching { UUID.fromString(raw) }.getOrElse { UUID.randomUUID() }
}
