package com.vaultkeep.core

import app.keemobile.kotpass.cryptography.EncryptedValue
import app.keemobile.kotpass.database.Credentials
import app.keemobile.kotpass.database.KeePassDatabase
import app.keemobile.kotpass.database.decode
import app.keemobile.kotpass.database.encode
import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.merge.VaultMerger
import com.vaultkeep.core.model.*
import com.vaultkeep.core.sync.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

/** Synthetic data only. Expected behavior after corrections. */
class VaultKeepReviewTest {
    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val creds = VaultCredentials("temporary-test-fixture")
    private val a = repo.createNewVault("A")
    private val b = repo.createNewVault("B")

    @Test fun existingKeyIsNeverOverwritten(@TempDir dir: Path) {
        val key = dir.resolve("new.keyx").toFile()
        val original = KeyFileGenerator.generateAndSave(key)
        runCatching { KeyFileGenerator.generateAndSave(key) }
        assertTrue(original.contentEquals(key.readBytes()), "Existing key file changed")
    }

    @Test fun unrelatedVaultCannotSilentlyReplaceOrMerge(@TempDir dir: Path) = runTest {
        val local = dir.resolve("a.kdbx").toFile()
        val remote = dir.resolve("b.kdbx").toFile()
        val a1 = a.copy(entries = listOf(VaultEntry(groupUuid = a.rootGroupUuid, title = "entry-A")))
        val b1 = b.copy(entries = listOf(VaultEntry(groupUuid = b.groups[1].uuid, title = "entry-B")))
        val beforeLocal = repo.saveToFile(local, a1, creds)
        val beforeRemote = repo.saveToFile(remote, b1, creds)
        val manager = RollingBackupManager(dir.resolve("snapshots").toFile())
        val result = SyncCoordinator(repo, manager).sync(local, a1, creds,
            LocalFolderSyncProvider(dir.toString(), remote.name))
        val inMemory = result.mergedVault?.entries?.size
        val diskEntries = repo.loadFromFile(remote, creds).entries.map { it.title }
        assertTrue(!result.success && beforeLocal.contentEquals(local.readBytes()) &&
                   beforeRemote.contentEquals(remote.readBytes()),
                   "success=${result.success}, merged count=$inMemory, remote reopened=$diskEntries")
    }

    @Test fun rejectedRestoreKeepsOriginal(@TempDir dir: Path) {
        val current = dir.resolve("live.kdbx").toFile()
        val backup = dir.resolve("other.kdbx").toFile()
        val manager = RollingBackupManager(dir.resolve("snapshots").toFile())
        val original = repo.saveToFile(current, a, creds)
        repo.saveToFile(backup, b, VaultCredentials("another-synthetic-fixture"))
        // The old restoreSnapshot overload has been removed. Use the verified entry point.
        val result = runCatching {
            manager.restoreSnapshotVerified(backup, current) { bytes ->
                repo.decodeBytes(bytes, creds).also { require(it.rootGroupUuid == a.rootGroupUuid) }
            }
        }
        assertTrue(result.isFailure)
        assertTrue(original.contentEquals(current.readBytes()), "Restore failed but live file was changed")
    }

    @Test fun equalTimeMergesConvergeOrExplicitlyConflict() {
        val one = VaultEntry(groupUuid = a.rootGroupUuid, title = "one")
        val left = a.copy(entries = listOf(one))
        val right = a.copy(entries = listOf(one.copy(title = "two")))
        val ab = VaultMerger.merge(left, right).mergedVault
        val ba = VaultMerger.merge(right, left).mergedVault
        assertEquals(ab.entries.single().title, ba.entries.single().title)
    }

    @Test fun historyRetainsDifferentNotes() {
        val e = VaultEntry(groupUuid = a.rootGroupUuid, title = "test")
        val left = a.copy(entries = listOf(e.copy(history = listOf(e.copy(notes = "alpha").toHistoryItem()))))
        val right = a.copy(entries = listOf(e.copy(history = listOf(e.copy(notes = "beta").toHistoryItem()))))
        val merged = VaultMerger.merge(left, right).mergedVault
        assertEquals(setOf("alpha","beta"), merged.entries.single().history.map { it.notes }.toSet())
    }

    @Test fun sameVaultRoundTripRetainsRecords() {
        val e = VaultEntry(groupUuid = a.groups[1].uuid, title = "control")
        val v = a.copy(entries = listOf(e))
        val decoded = repo.decodeBytes(repo.encodeToBytes(v, creds), creds)
        assertEquals(v.rootGroupUuid, decoded.rootGroupUuid)
        assertEquals(e.uuid, decoded.entries.single().uuid)
    }

    @Test fun retainsExpirySetInKotpass() {
        val c = Credentials.from(EncryptedValue.fromString(creds.masterPassword))
        val record = VaultEntry(groupUuid = a.rootGroupUuid, title = "expiry")
        val raw = repo.encodeToBytes(a.copy(entries = listOf(record)), creds)
        val model = KeePassDatabase.decode(raw.inputStream(), c) as KeePassDatabase.Ver4x
        val root = model.content.group
        val old = root.entries.single()
        val updated = old.copy(times = old.times!!.copy(expires = true, expiryTime = java.time.Instant.ofEpochSecond(2_000_000_000L)))
        val external = model.copy(content = model.content.copy(group = root.copy(entries = listOf(updated))))
        val out = java.io.ByteArrayOutputStream()
        external.encode(out)
        val input = out.toByteArray()
        assertTrue(KeePassDatabase.decode(input.inputStream(), c).content.group.entries.single().times!!.expires)
        val saved = repo.encodeToBytes(repo.decodeBytes(input, creds), creds)
        val reopened = KeePassDatabase.decode(saved.inputStream(), c)
        assertTrue(reopened.content.group.entries.single().times!!.expires, "Expiration flag lost")
    }

    @Test fun outputHeaderIsKdbx41() {
        val raw = repo.encodeToBytes(a, creds)
        assertEquals(listOf(1,0,4,0), raw.slice(8..11).map { it.toInt() and 255 })
    }

    @Test fun idleSyncDoesNotRewriteBothVaults(@TempDir dir: Path) = runTest {
        val local = dir.resolve("local.kdbx").toFile()
        val remote = dir.resolve("remote.kdbx").toFile()
        val vault = a.copy(entries = listOf(VaultEntry(groupUuid = a.rootGroupUuid, title = "test")))
        val before = repo.saveToFile(local, vault, creds)
        remote.writeBytes(before)
        val manager = RollingBackupManager(dir.resolve("history").toFile())
        val result = SyncCoordinator(repo, manager).sync(local, repo.loadFromFile(local, creds), creds,
            LocalFolderSyncProvider(dir.toString(), remote.name))
        assertTrue(result.success)
        assertTrue(before.contentEquals(local.readBytes()) && before.contentEquals(remote.readBytes()),
                   "Identical inputs were re-encoded and snapshots=${manager.listSnapshots().size}")
    }
}
