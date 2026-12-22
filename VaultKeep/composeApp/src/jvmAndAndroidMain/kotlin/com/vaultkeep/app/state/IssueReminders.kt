package com.vaultkeep.app.state

import com.vaultkeep.core.model.SecurityIssue
import com.vaultkeep.core.model.SecurityIssueType
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import java.security.MessageDigest
import java.util.Base64

/** Local reminders only. Never persist passwords, password digests, titles or account names. */
internal class IssueReminders(private val profile: String, private val vault: VaultData) {
    private val entries = vault.activeEntries().associateBy { it.uuid }
    private val reuseGroups by lazy {
        entries.values.filter { it.password.isNotEmpty() }.groupBy { it.password }.values
            .filter { it.size > 1 }.flatMap { group ->
                val members = id(group.map { it.uuid }.sorted())
                group.map { it.uuid to members }
            }.toMap()
    }

    private fun id(parts: List<String>): String {
        val encoded = parts.joinToString("") { "${it.length}:$it" }.toByteArray()
        return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(encoded))
    }

    private fun key(issue: SecurityIssue) =
        id(listOf(profile, vault.rootGroupUuid, issue.entryUuid, issue.type.name))

    private fun revision(issue: SecurityIssue, entry: VaultEntry): String {
        val peers = if (issue.type == SecurityIssueType.REUSED_PASSWORD) reuseGroups[entry.uuid].orEmpty() else ""
        // KDBX round-trips modification times at second precision. A password change
        // also has its own millisecond marker, independent of that timestamp.
        return id(listOf((entry.lastModifiedEpochMillis / 1000L).toString(),
            entry.passwordChangedAtEpochMillis.toString(), entry.history.size.toString(), peers))
    }

    fun ignored(issue: SecurityIssue, saved: Map<String, String>): Boolean {
        if (saved.isEmpty()) return false
        val stamp = saved[key(issue)] ?: return false
        val entry = entries[issue.entryUuid] ?: return false
        return stamp == revision(issue, entry)
    }

    fun update(issue: SecurityIssue, saved: Map<String, String>, ignore: Boolean): Map<String, String> {
        val entry = entries[issue.entryUuid] ?: return saved
        return if (ignore) saved + (key(issue) to revision(issue, entry)) else saved - key(issue)
    }
}
