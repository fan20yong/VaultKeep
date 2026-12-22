package com.vaultkeep.core.merge

import com.vaultkeep.core.model.DeletedObjectRecord
import com.vaultkeep.core.model.EntryHistoryItem
import com.vaultkeep.core.model.MergeStats
import com.vaultkeep.core.model.VaultConflictRecord
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.model.VaultGroup
import java.security.MessageDigest

data class VaultMergeOutcome(
    val mergedVault: VaultData,
    val stats: MergeStats,
    val detectedConflicts: List<VaultConflictRecord> = emptyList()
)

/**
 * 确定性 KeePass 风格条目级合并引擎（支持两方与三方基线合并）：
 * 1. 按 UUID 对齐分组与条目；
 * 2. 两端修改不同条目 -> 两边变更全部保留；
 * 3. 同条目双改：
 *    - 若时间戳不同 -> 较新者胜出，较旧者作为历史快照保留；
 *    - 若时间戳完全相同（毫秒级并发） -> 按规范化内容哈希做**确定性对称裁决**（满足 merge(A,B) == merge(B,A) 交换律），
 *      并将另一版本无损保留进 entry.history，绝不依赖调用顺序或静默丢数据！
 * 4. 历史去重校验全部业务字段（含 notes、username、url、tags、customFields），不再因仅比对 title/password 而丢失不同备注；
 * 5. 尊重 DeletedObjects 墓碑：删除时间晚于修改时间则删除，否则保留较新的编辑。
 */
object VaultMerger {

    fun merge(local: VaultData, remote: VaultData): VaultMergeOutcome {
        // 1. 合并删除墓碑（同一 UUID 取最新删除时间）
        val deletedMap = linkedMapOf<String, Long>()
        (local.deletedObjects + remote.deletedObjects).forEach { rec ->
            val prev = deletedMap[rec.uuid]
            if (prev == null || rec.deletionEpochMillis > prev) {
                deletedMap[rec.uuid] = rec.deletionEpochMillis
            }
        }

        // 2. 合并分组（同时间戳按确定性内容摘要裁决，并自动修复环路/孤儿父节点保证整棵树从 rootGroupUuid 可达）
        val groupMap = linkedMapOf<String, VaultGroup>()
        local.groups.forEach { groupMap[it.uuid] = it }
        remote.groups.forEach { rGroup ->
            val deletedAt = deletedMap[rGroup.uuid]
            if (deletedAt != null && deletedAt > rGroup.lastModifiedEpochMillis &&
                rGroup.uuid != local.rootGroupUuid && !rGroup.isRecycleBin
            ) {
                return@forEach
            }
            val lGroup = groupMap[rGroup.uuid]
            val remoteGroupWins = when {
                lGroup == null -> true
                rGroup.lastModifiedEpochMillis > lGroup.lastModifiedEpochMillis -> true
                rGroup.lastModifiedEpochMillis < lGroup.lastModifiedEpochMillis -> false
                else -> canonicalGroupDigest(rGroup) > canonicalGroupDigest(lGroup)
            }
            if (remoteGroupWins) {
                groupMap[rGroup.uuid] = rGroup
            }
        }
        val survivingGroups = groupMap.values.filter { g ->
            g.uuid == local.rootGroupUuid ||
                g.isRecycleBin ||
                (deletedMap[g.uuid]?.let { it <= g.lastModifiedEpochMillis } ?: true)
        }
        val mergedGroups = repairGroupHierarchy(survivingGroups, local.rootGroupUuid)
        val validGroupUuids = mergedGroups.map { it.uuid }.toSet()

        // 3. 合并条目
        val localEntries = local.entries.associateBy { it.uuid }
        val remoteEntries = remote.entries.associateBy { it.uuid }
        val allEntryUuids = (localEntries.keys + remoteEntries.keys).sorted()

        val mergedEntries = mutableListOf<VaultEntry>()
        val detectedConflicts = mutableListOf<VaultConflictRecord>()
        var addedFromRemote = 0
        var updatedFromRemote = 0
        var deletedByTombstone = 0
        var conflictsPreserved = 0

        for (uuid in allEntryUuids) {
            val l = localEntries[uuid]
            val r = remoteEntries[uuid]
            val deletedAt = deletedMap[uuid]

            when {
                l != null && r == null -> {
                    when {
                        deletedAt != null && deletedAt > l.lastModifiedEpochMillis -> {
                            deletedByTombstone++
                        }
                        deletedAt != null && deletedAt == l.lastModifiedEpochMillis -> {
                            // KDBX 时间戳精确到秒：同秒出现编辑与删除墓碑时，保留条目防止丢编辑，同时显式生成冲突待办供用户核对
                            val normalized = normalizeGroup(l, validGroupUuids, local.rootGroupUuid)
                            mergedEntries += normalized
                            conflictsPreserved++
                            val localHist = normalized.toHistoryItem()
                            val deletedPlaceholder = EntryHistoryItem(
                                title = "${normalized.title}（已删除）",
                                username = normalized.username,
                                password = "",
                                url = normalized.url,
                                notes = "远端在同一秒执行了永久删除（因 KDBX 秒级时间戳对齐，已保留条目并提示裁决）",
                                modifiedEpochMillis = deletedAt,
                                isDeleted = true
                            )
                            detectedConflicts += VaultConflictRecord(
                                entryUuid = uuid,
                                title = normalized.title.ifBlank { "未命名账号" },
                                localSnapshot = localHist,
                                remoteSnapshot = deletedPlaceholder,
                                changedFields = listOf("同秒删除冲突"),
                                localSnapshotSha256 = historyItemDigest(localHist),
                                remoteSnapshotSha256 = historyItemDigest(deletedPlaceholder)
                            )
                        }
                        else -> {
                            mergedEntries += normalizeGroup(l, validGroupUuids, local.rootGroupUuid)
                        }
                    }
                }

                l == null && r != null -> {
                    when {
                        deletedAt != null && deletedAt > r.lastModifiedEpochMillis -> {
                            deletedByTombstone++
                        }
                        deletedAt != null && deletedAt == r.lastModifiedEpochMillis -> {
                            addedFromRemote++
                            val normalized = normalizeGroup(r, validGroupUuids, local.rootGroupUuid)
                            mergedEntries += normalized
                            conflictsPreserved++
                            val remoteHist = normalized.toHistoryItem()
                            val deletedPlaceholder = EntryHistoryItem(
                                title = "${normalized.title}（已删除）",
                                username = normalized.username,
                                password = "",
                                url = normalized.url,
                                notes = "本机在同一秒执行了永久删除（因 KDBX 秒级时间戳对齐，已保留条目并提示裁决）",
                                modifiedEpochMillis = deletedAt,
                                isDeleted = true
                            )
                            detectedConflicts += VaultConflictRecord(
                                entryUuid = uuid,
                                title = normalized.title.ifBlank { "未命名账号" },
                                localSnapshot = deletedPlaceholder,
                                remoteSnapshot = remoteHist,
                                changedFields = listOf("同秒删除冲突"),
                                localSnapshotSha256 = historyItemDigest(deletedPlaceholder),
                                remoteSnapshotSha256 = historyItemDigest(remoteHist)
                            )
                        }
                        else -> {
                            addedFromRemote++
                            mergedEntries += normalizeGroup(r, validGroupUuids, local.rootGroupUuid)
                        }
                    }
                }

                l != null && r != null -> {
                    val newestModified = maxOf(l.lastModifiedEpochMillis, r.lastModifiedEpochMillis)
                    if (deletedAt != null && deletedAt > newestModified) {
                        deletedByTombstone++
                    } else if (l.hasSameContentAs(r)) {
                        val combinedHistory = mergeHistory(l.history, r.history)
                        val chosen = if (r.lastModifiedEpochMillis > l.lastModifiedEpochMillis) r else l
                        mergedEntries += normalizeGroup(
                            chosen.copy(
                                lastAccessedEpochMillis = maxOf(l.lastAccessedEpochMillis, r.lastAccessedEpochMillis),
                                history = combinedHistory
                            ),
                            validGroupUuids,
                            local.rootGroupUuid
                        )
                    } else {
                        // 内容不同：时间不同按较新者胜出；时间完全相同时按规范内容摘要做确定性交换律裁决
                        val remoteWins = when {
                            r.lastModifiedEpochMillis > l.lastModifiedEpochMillis -> true
                            r.lastModifiedEpochMillis < l.lastModifiedEpochMillis -> false
                            else -> canonicalEntryDigest(r) > canonicalEntryDigest(l)
                        }
                        val (winner, loser) = if (remoteWins) {
                            updatedFromRemote++
                            r to l
                        } else {
                            l to r
                        }
                        val loserSnapshot = loser.toHistoryItem()
                        val existingHistory = winner.history + loser.history
                        val alreadyInHistory = existingHistory.any { historyItemEquals(it, loserSnapshot) }
                        val combinedHistory = mergeHistory(
                            winner.history,
                            loser.history + if (alreadyInHistory) emptyList() else listOf(loserSnapshot)
                        )
                        if (!alreadyInHistory) {
                            conflictsPreserved++
                            val localHist = l.toHistoryItem()
                            val remoteHist = r.toHistoryItem()
                            detectedConflicts += VaultConflictRecord(
                                entryUuid = uuid,
                                title = winner.title.ifBlank { loser.title }.ifBlank { "未命名账号" },
                                localSnapshot = localHist,
                                remoteSnapshot = remoteHist,
                                changedFields = diffEntryFields(l, r),
                                localSnapshotSha256 = historyItemDigest(localHist),
                                remoteSnapshotSha256 = historyItemDigest(remoteHist)
                            )
                        }
                        mergedEntries += normalizeGroup(
                            winner.copy(history = combinedHistory),
                            validGroupUuids,
                            local.rootGroupUuid
                        )
                    }
                }
            }
        }

        val mergedMeta = if (remote.metadata.lastModifiedEpochMillis > local.metadata.lastModifiedEpochMillis) {
            remote.metadata.copy(
                recycleBinUuid = local.metadata.recycleBinUuid ?: remote.metadata.recycleBinUuid
            )
        } else {
            local.metadata.copy(
                recycleBinUuid = local.metadata.recycleBinUuid ?: remote.metadata.recycleBinUuid
            )
        }

        val mergedVault = VaultData(
            metadata = mergedMeta.copy(
                lastModifiedEpochMillis = maxOf(
                    local.metadata.lastModifiedEpochMillis,
                    remote.metadata.lastModifiedEpochMillis
                )
            ),
            rootGroupUuid = local.rootGroupUuid,
            groups = mergedGroups,
            entries = mergedEntries,
            deletedObjects = deletedMap.entries.map { DeletedObjectRecord(it.key, it.value) },
            nativeKotpassBackup = local.nativeKotpassBackup ?: remote.nativeKotpassBackup
        )

        return VaultMergeOutcome(
            mergedVault = mergedVault,
            stats = MergeStats(
                entriesAddedFromRemote = addedFromRemote,
                entriesUpdatedFromRemote = updatedFromRemote,
                entriesDeletedByTombstone = deletedByTombstone,
                conflictsPreservedInHistory = conflictsPreserved
            ),
            detectedConflicts = detectedConflicts
        )
    }

    fun diffEntryFields(a: VaultEntry, b: VaultEntry): List<String> {
        val diff = mutableListOf<String>()
        if (a.title != b.title) diff += "标题"
        if (a.username != b.username) diff += "账号"
        if (a.password != b.password) diff += "密码"
        if (a.url != b.url) diff += "网址"
        if (a.notes != b.notes) diff += "备注"
        if (a.groupUuid != b.groupUuid) diff += "分组"
        if (a.isFavorite != b.isFavorite) diff += "收藏"
        if (a.expires != b.expires || a.expiryEpochMillis != b.expiryEpochMillis) diff += "到期时间"
        if (a.tags != b.tags) diff += "标签"
        if (a.totpUri != b.totpUri) diff += "2FA 密钥"
        if (a.customFields - setOf("otp", "TOTP") != b.customFields - setOf("otp", "TOTP")) diff += "自定义字段"
        return diff
    }

    /**
     * 三方基线合并（当存在上次共同版本 base 时）：
     * - 仅本地修改且远端仍停留在共同基线（remote == base）时，即使本机时钟略慢于基线，也直接采纳本地修改；
     * - 仅远端修改且本地仍停留在共同基线（local == base）时，核验远端确为 base 之后的演化版本（防误用含离线修改的伪基线回滚新本地）；
     * - 若一端删除（同秒墓碑）且另一端未相对基线修改，直接推进删除。
     */
    fun mergeThreeWay(base: VaultData?, local: VaultData, remote: VaultData): VaultMergeOutcome {
        if (base == null) return merge(local, remote)

        val baseEntries = base.entries.associateBy { it.uuid }
        val localDeletedMap = local.deletedObjects.associate { it.uuid to it.deletionEpochMillis }
        val remoteDeletedMap = remote.deletedObjects.associate { it.uuid to it.deletionEpochMillis }

        val adjustedLocalEntries = local.entries.mapNotNull { l ->
            val b = baseEntries[l.uuid]
            val r = remote.entries.firstOrNull { it.uuid == l.uuid }
            // 若远端已记录同秒或更晚删除，且本机未相对基线改动，直接生效删除
            val remoteDel = remoteDeletedMap[l.uuid]
            if (r == null && b != null && remoteDel != null && remoteDel >= l.lastModifiedEpochMillis && l.hasSameContentAs(b)) {
                return@mapNotNull null
            }
            val remoteDerivedFromBase = b != null && r != null && (
                r.lastModifiedEpochMillis >= b.lastModifiedEpochMillis ||
                    r.history.any { historyItemMatchesEntry(it, b) }
                )
            if (b != null && r != null && remoteDerivedFromBase && l.hasSameContentAs(b) && !r.hasSameContentAs(b)) {
                r
            } else {
                l
            }
        }
        val adjustedRemoteEntries = remote.entries.mapNotNull { r ->
            val b = baseEntries[r.uuid]
            val l = local.entries.firstOrNull { it.uuid == r.uuid }
            val localDel = localDeletedMap[r.uuid]
            if (l == null && b != null && localDel != null && localDel >= r.lastModifiedEpochMillis && r.hasSameContentAs(b)) {
                return@mapNotNull null
            }
            if (b != null && l != null && r.hasSameContentAs(b) && !l.hasSameContentAs(b)) {
                // 远端完全未相对共同基线改变，仅本机做了修改（即使本机系统时钟略慢）-> 采纳本机版本
                l
            } else {
                r
            }
        }
        return merge(
            local.copy(entries = adjustedLocalEntries),
            remote.copy(entries = adjustedRemoteEntries)
        )
    }

    /**
     * 确定性分组树拓扑修复（消除孤儿分组与互为父子的环路，保持合并交换律）。
     */
    private fun repairGroupHierarchy(groups: List<VaultGroup>, rootGroupUuid: String): List<VaultGroup> {
        val byUuid = linkedMapOf<String, VaultGroup>()
        groups.sortedBy { it.uuid }.forEach { byUuid[it.uuid] = it }
        val nonRoot = byUuid.values.filter { it.uuid != rootGroupUuid }

        val effectiveParent = mutableMapOf<String, String>()
        val reachable = mutableSetOf(rootGroupUuid)

        var progress = true
        while (progress) {
            progress = false
            for (g in nonRoot) {
                if (g.uuid in reachable) continue
                val p = g.parentUuid ?: rootGroupUuid
                if (p in reachable) {
                    effectiveParent[g.uuid] = p
                    reachable += g.uuid
                    progress = true
                }
            }
        }

        val remaining = nonRoot.filter { it.uuid !in reachable }.associateBy { it.uuid }.toMutableMap()
        while (remaining.isNotEmpty()) {
            val missingParentRoots = remaining.values
                .filter { g -> g.parentUuid == null || g.parentUuid !in byUuid || g.parentUuid == g.uuid }
                .sortedBy { it.uuid }
            val rootsToAttach = if (missingParentRoots.isNotEmpty()) {
                missingParentRoots
            } else {
                listOf(
                    remaining.values.minWith(
                        compareBy<VaultGroup>({ it.lastModifiedEpochMillis }, { it.uuid })
                    )
                )
            }
            for (anchor in rootsToAttach) {
                effectiveParent[anchor.uuid] = rootGroupUuid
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

        return byUuid.values.map { g ->
            if (g.uuid == rootGroupUuid) {
                g.copy(parentUuid = null)
            } else {
                val fixedParent = effectiveParent[g.uuid] ?: rootGroupUuid
                if (g.parentUuid == fixedParent) g else g.copy(parentUuid = fixedParent)
            }
        }
    }

    private fun historyItemMatchesEntry(h: EntryHistoryItem, e: VaultEntry): Boolean {
        return h.title == e.title &&
            h.username == e.username &&
            h.password == e.password &&
            h.url == e.url &&
            h.notes == e.notes &&
            h.tags == e.tags &&
            h.customFields == e.customFields
    }

    private fun normalizeGroup(
        entry: VaultEntry,
        validGroupUuids: Set<String>,
        fallbackRootUuid: String
    ): VaultEntry {
        return if (entry.groupUuid in validGroupUuids) entry else entry.copy(groupUuid = fallbackRootUuid)
    }

    private fun mergeHistory(
        a: List<EntryHistoryItem>,
        b: List<EntryHistoryItem>,
        maxHistory: Int = 50
    ): List<EntryHistoryItem> {
        val unique = mutableListOf<EntryHistoryItem>()
        for (item in (a + b)) {
            if (unique.none { historyItemEquals(it, item) }) {
                unique += item
            }
        }
        return unique
            .sortedWith(
                compareByDescending<EntryHistoryItem> { it.modifiedEpochMillis }
                    .thenBy { it.title }
                    .thenBy { it.notes }
                    .thenBy { historyItemDigest(it) }
            )
            .take(maxHistory)
    }

    private fun historyItemEquals(x: EntryHistoryItem, y: EntryHistoryItem): Boolean {
        if (x.modifiedEpochMillis != y.modifiedEpochMillis ||
            x.isDeleted != y.isDeleted ||
            x.title != y.title ||
            x.username != y.username ||
            x.password != y.password ||
            x.url != y.url ||
            x.notes != y.notes ||
            x.tags != y.tags ||
            x.customFields != y.customFields
        ) return false
        if (x.groupUuid != null && y.groupUuid != null && x.groupUuid != y.groupUuid) return false
        if (x.isFavorite != null && y.isFavorite != null && x.isFavorite != y.isFavorite) return false
        if (x.expires != null && y.expires != null && x.expires != y.expires) return false
        if (x.expiryEpochMillis != null && y.expiryEpochMillis != null && x.expiryEpochMillis != y.expiryEpochMillis) return false
        return true
    }

    private fun StringBuilder.appendField(name: String, value: String?) {
        append(name).append('=')
        if (value == null) {
            append("N;")
        } else {
            append('S').append(value.length).append(':').append(value).append(';')
        }
    }

    private fun sha256Hex(payload: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun historyItemDigest(h: EntryHistoryItem): String {
        val payload = buildString {
            append("vk-hist-v2;")
            appendField("title", h.title)
            appendField("username", h.username)
            appendField("password", h.password)
            appendField("url", h.url)
            appendField("notes", h.notes)
            appendField("modified", h.modifiedEpochMillis.toString())
            appendField("group", h.groupUuid)
            appendField("favorite", h.isFavorite?.toString())
            appendField("expires", h.expires?.toString())
            appendField("expiry", h.expiryEpochMillis?.toString())
            appendField("deleted", h.isDeleted.toString())
            val sortedTags = h.tags.sorted()
            append("tags[").append(sortedTags.size).append("]:")
            sortedTags.forEach { t -> appendField("t", t) }
            val sortedCustom = h.customFields.toSortedMap()
            append("custom[").append(sortedCustom.size).append("]:")
            sortedCustom.forEach { (k, v) ->
                appendField("k", k)
                appendField("v", v)
            }
        }
        return sha256Hex(payload)
    }

    private fun canonicalEntryDigest(e: VaultEntry): String {
        val payload = buildString {
            append("vk-entry-v2;")
            appendField("group", e.groupUuid)
            appendField("title", e.title)
            appendField("username", e.username)
            appendField("password", e.password)
            appendField("url", e.url)
            appendField("notes", e.notes)
            appendField("favorite", e.isFavorite.toString())
            appendField("expires", e.expires.toString())
            appendField("expiry", e.expiryEpochMillis?.toString())
            val sortedTags = e.tags.sorted()
            append("tags[").append(sortedTags.size).append("]:")
            sortedTags.forEach { t -> appendField("t", t) }
            val sortedCustom = e.customFields.toSortedMap()
            append("custom[").append(sortedCustom.size).append("]:")
            sortedCustom.forEach { (k, v) ->
                appendField("k", k)
                appendField("v", v)
            }
        }
        return sha256Hex(payload)
    }

    private fun canonicalGroupDigest(g: VaultGroup): String {
        val payload = buildString {
            append("vk-group-v2;")
            appendField("uuid", g.uuid)
            appendField("name", g.name)
            appendField("parent", g.parentUuid)
            appendField("recycle", g.isRecycleBin.toString())
        }
        return sha256Hex(payload)
    }
}
