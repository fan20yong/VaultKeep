package com.vaultkeep.app.state

import com.vaultkeep.core.model.*
import java.util.UUID

internal object SnapshotRecovery {
    private fun resolveSnapshotRecoveryGroupUuid(vault: VaultData, preferred: String?): String {
        val recycleUuids = vault.recycleBinGroupUuids()
        val activeIds = vault.groups.filter { it.uuid !in recycleUuids }.map { it.uuid }.toSet()
        if (preferred != null && preferred in activeIds) return preferred
        return vault.defaultActiveGroupUuid()
    }

    /**
     * 生成「快照恢复」全新建副本：全新 UUID（保留原 UUID 墓碑，避免与同步删除记录冲突）。
     */
    fun buildSnapshotRecoveryCopy(vault: VaultData, snapEntry: VaultEntry, now: Long): VaultEntry {
        val nextCustom = snapEntry.customFields.toMutableMap()
        if (snapEntry.password.isNotEmpty()) {
            nextCustom[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT] = now.toString()
        } else {
            nextCustom.remove(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT)
        }
        return snapEntry.copy(
            uuid = UUID.randomUUID().toString(),
            groupUuid = resolveSnapshotRecoveryGroupUuid(vault, snapEntry.groupUuid),
            title = if (snapEntry.title.endsWith("（快照恢复）")) snapEntry.title else "${snapEntry.title}（快照恢复）",
            tags = (snapEntry.tags + "快照恢复").distinct(),
            customFields = nextCustom,
            createdEpochMillis = now,
            lastModifiedEpochMillis = now,
            lastAccessedEpochMillis = now,
            history = emptyList()
        )
    }

    /**
     * 用快照条目整体覆盖现有条目：保留原 UUID 与创建时间，旧版本压入历史。
     */
    fun buildSnapshotOverwriteEntry(
        vault: VaultData,
        snapEntry: VaultEntry,
        existing: VaultEntry,
        now: Long
    ): VaultEntry {
        val nextCustom = snapEntry.customFields.toMutableMap()
        if (snapEntry.password != existing.password) {
            if (snapEntry.password.isNotEmpty()) {
                nextCustom[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT] = now.toString()
            } else {
                nextCustom.remove(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT)
            }
        } else {
            val keptStamp = existing.customFields[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT]
            if (keptStamp != null) {
                nextCustom[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT] = keptStamp
            } else {
                nextCustom.remove(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT)
            }
        }
        return snapEntry.copy(
            uuid = existing.uuid,
            groupUuid = resolveSnapshotRecoveryGroupUuid(vault, snapEntry.groupUuid),
            customFields = nextCustom,
            createdEpochMillis = existing.createdEpochMillis,
            lastModifiedEpochMillis = maxOf(now, existing.lastModifiedEpochMillis + 1L),
            lastAccessedEpochMillis = now,
            history = (listOf(existing.toHistoryItem()) + existing.history).take(20)
        )
    }

    /**
     * 仅恢复用户显式选择字段；其余字段、其他条目与改密时间戳均丝毫不动。
     */
    fun buildSnapshotFieldRestoreEntry(
        snapEntry: VaultEntry,
        existing: VaultEntry,
        selectedFields: Set<String>,
        now: Long
    ): VaultEntry {
        val wants = selectedFields.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        fun wantsAny(vararg keys: String): Boolean = keys.any { it in wants }

        var title = existing.title
        var username = existing.username
        var password = existing.password
        var url = existing.url
        var notes = existing.notes
        var tags = existing.tags
        var passwordRestored = false
        val custom = existing.customFields.toMutableMap()

        if (wantsAny("title", "标题")) title = snapEntry.title
        if (wantsAny("username", "账号")) username = snapEntry.username
        if (wantsAny("password", "密码")) {
            if (password != snapEntry.password) {
                password = snapEntry.password
                passwordRestored = true
            }
        }
        if (wantsAny("url", "网址")) url = snapEntry.url
        if (wantsAny("notes", "备注")) notes = snapEntry.notes
        if (wantsAny("tags", "标签")) tags = snapEntry.tags
        if (wantsAny("totp", "2fa 密钥", "2fa密钥", "2fa")) {
            val snapTotp = snapEntry.totpUri
            if (snapTotp != null) {
                val key = if (snapEntry.customFields.containsKey("otp")) "otp" else "TOTP"
                custom[key] = snapTotp
            } else {
                custom.remove("otp")
                custom.remove("TOTP")
            }
        }

        if (passwordRestored) {
            if (password.isNotEmpty()) {
                custom[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT] = now.toString()
            } else {
                custom.remove(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT)
            }
        } else {
            val keptStamp = existing.customFields[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT]
            if (keptStamp != null) {
                custom[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT] = keptStamp
            } else {
                custom.remove(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT)
            }
        }

        return existing.copy(
            title = title,
            username = username,
            password = password,
            url = url,
            notes = notes,
            tags = tags,
            customFields = custom,
            lastModifiedEpochMillis = maxOf(now, existing.lastModifiedEpochMillis + 1L),
            history = (listOf(existing.toHistoryItem()) + existing.history).take(20)
        )
    }
}
