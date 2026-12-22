package com.vaultkeep.core

import com.vaultkeep.core.merge.VaultMerger
import com.vaultkeep.core.model.DeletedObjectRecord
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.model.VaultGroup
import com.vaultkeep.core.model.VaultMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VaultMergerTest {

    private val rootUuid = "00000000-0000-4000-8000-000000000001"
    private val baseGroup = VaultGroup(uuid = rootUuid, name = "Root", lastModifiedEpochMillis = 1000L)

    private fun makeVault(
        entries: List<VaultEntry>,
        deleted: List<DeletedObjectRecord> = emptyList()
    ) = VaultData(
        metadata = VaultMetadata(name = "Test", lastModifiedEpochMillis = 1000L),
        rootGroupUuid = rootUuid,
        groups = listOf(baseGroup),
        entries = entries,
        deletedObjects = deleted
    )

    @Test
    fun `offline independent edits on phone and pc are both preserved`() {
        val phoneEntry = VaultEntry(
            uuid = "10000000-0000-4000-8000-000000000001",
            groupUuid = rootUuid,
            title = "微信",
            password = "PhoneNewPass",
            lastModifiedEpochMillis = 2000L
        )
        val pcEntry = VaultEntry(
            uuid = "10000000-0000-4000-8000-000000000002",
            groupUuid = rootUuid,
            title = "企业邮箱",
            password = "PcNewPass",
            lastModifiedEpochMillis = 2500L
        )

        val outcome = VaultMerger.merge(makeVault(listOf(phoneEntry)), makeVault(listOf(pcEntry)))
        assertEquals(2, outcome.mergedVault.entries.size)
        assertEquals(1, outcome.stats.entriesAddedFromRemote)
        assertTrue(outcome.mergedVault.entries.any { it.title == "微信" && it.password == "PhoneNewPass" })
        assertTrue(outcome.mergedVault.entries.any { it.title == "企业邮箱" && it.password == "PcNewPass" })
    }

    @Test
    fun `conflicting edits on same entry keep newer active and preserve older in history`() {
        val sharedUuid = "20000000-0000-4000-8000-000000000001"
        val olderLocal = VaultEntry(
            uuid = sharedUuid,
            groupUuid = rootUuid,
            title = "GitHub",
            password = "PhonePass_Old",
            lastModifiedEpochMillis = 3000L
        )
        val newerRemote = VaultEntry(
            uuid = sharedUuid,
            groupUuid = rootUuid,
            title = "GitHub",
            password = "PcPass_New",
            lastModifiedEpochMillis = 5000L
        )

        val outcome = VaultMerger.merge(makeVault(listOf(olderLocal)), makeVault(listOf(newerRemote)))
        assertEquals(1, outcome.mergedVault.entries.size)
        val merged = outcome.mergedVault.entries.first()
        assertEquals("PcPass_New", merged.password)
        assertEquals(1, outcome.stats.conflictsPreservedInHistory)
        assertEquals(1, merged.history.size)
        assertEquals("PhonePass_Old", merged.history.first().password)
    }

    @Test
    fun `tombstone deletion removes stale entry while newer edit beats older deletion`() {
        val deletedUuid = "30000000-0000-4000-8000-000000000001"
        val revivedUuid = "30000000-0000-4000-8000-000000000002"

        val local = makeVault(
            entries = listOf(
                VaultEntry(uuid = deletedUuid, groupUuid = rootUuid, title = "旧账号", lastModifiedEpochMillis = 2000L),
                VaultEntry(uuid = revivedUuid, groupUuid = rootUuid, title = "复活账号", lastModifiedEpochMillis = 6000L)
            )
        )
        val remote = makeVault(
            entries = emptyList(),
            deleted = listOf(
                DeletedObjectRecord(deletedUuid, deletionEpochMillis = 4000L),
                DeletedObjectRecord(revivedUuid, deletionEpochMillis = 3000L)
            )
        )

        val outcome = VaultMerger.merge(local, remote)
        assertEquals(1, outcome.mergedVault.entries.size)
        assertEquals(revivedUuid, outcome.mergedVault.entries.first().uuid)
        assertEquals(1, outcome.stats.entriesDeletedByTombstone)
    }
}
