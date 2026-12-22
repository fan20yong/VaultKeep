package com.vaultkeep.core

import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.model.*
import com.vaultkeep.core.sync.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

/** Only synthetic vaults, local temp files and an in-memory provider. No external service. */
class VaultKeepResyncReviewTest {
    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val c = VaultCredentials("synthetic-only")
    private val empty = repo.createNewVault("Synthetic")
    private val row = VaultEntry(groupUuid = empty.rootGroupUuid, title = "item",
        notes = "original", lastModifiedEpochMillis = 1_700_000_000_000L)
    private val original = empty.copy(entries = listOf(row))
    private val edited = empty.copy(entries = listOf(row.copy(notes = "offline",
        lastModifiedEpochMillis = row.lastModifiedEpochMillis + 60000)))
    private fun engine(dir: Path) = SyncCoordinator(repo, RollingBackupManager(dir.resolve("snapshots").toFile()))

    private class Remote(private val data: ByteArray, val onDownload: () -> Unit = {}) : SyncProvider {
        override val providerName = "synthetic"
        var uploads = 0
        override suspend fun testConnection() = Result.success("OK")
        override suspend fun download(): Result<RemoteVaultSnapshot?> {
            onDownload()
            return Result.success(RemoteVaultSnapshot(data, "v1"))
        }
        override suspend fun upload(bytes: ByteArray, expectedEtag: String?): Result<String?> {
            uploads++
            return Result.success("v2")
        }
    }

    @Test fun restartMustKeepOfflineEdit(@TempDir dir: Path) = runTest {
        val local = dir.resolve("restart.kdbx").toFile()
        repo.saveToFile(local, edited, c)
        val reopened = repo.loadFromFile(local, c)
        // Current controller uses the freshly loaded vault as its baseline on unlock.
        val remote = Remote(repo.encodeToBytes(original, c))
        val res = engine(dir).sync(local, reopened, c, remote, allowUpload = false, baseVault = reopened)
        val disk = repo.loadFromFile(local, c)
        assertEquals("offline", disk.entries.single().notes, "pull success=${res.success}, active note after reopen")
    }

    @Test fun trueCommonBasePreservesOfflineEdit(@TempDir dir: Path) = runTest {
        val local = dir.resolve("control.kdbx").toFile()
        repo.saveToFile(local, edited, c)
        val remote = Remote(repo.encodeToBytes(original, c))
        engine(dir).sync(local, repo.loadFromFile(local,c), c, remote, allowUpload=false, baseVault=original)
        assertEquals("offline",repo.loadFromFile(local,c).entries.single().notes)
        assertEquals(0,remote.uploads)
    }

    @Test fun interveningSaveMustSurviveSync(@TempDir dir: Path) = runTest {
        val local = dir.resolve("concurrent.kdbx").toFile()
        repo.saveToFile(local, original, c)
        val upstream = original.copy(entries = original.entries + VaultEntry(groupUuid=empty.rootGroupUuid,title="remote"))
        val remote = Remote(repo.encodeToBytes(upstream,c)) { repo.saveToFile(local, edited, c) }
        val res = engine(dir).sync(local, original, c, remote, allowUpload=false, baseVault=original)
        assertEquals("offline", repo.loadFromFile(local,c).entries.first { it.uuid == row.uuid }.notes,
            "A new local save landed during download, sync success=${res.success}")
    }

    @Test fun pushOnlyWorksAgainstUnchangedServer(@TempDir dir: Path) = runTest {
        val local = dir.resolve("push.kdbx").toFile()
        repo.saveToFile(local, edited, c)
        val remote = Remote(repo.encodeToBytes(original,c))
        val res = engine(dir).sync(local, edited, c, remote, allowUpload=true, allowPull=false, baseVault=original)
        assertEquals(1,remote.uploads, "remote is identical to base, success=${res.success}")
    }

    @Test fun differentVaultRestoreRejectedBeforeCommit(@TempDir dir: Path) {
        val local = dir.resolve("active.kdbx").toFile()
        val before = repo.saveToFile(local,original,c)
        val backup = dir.resolve("other.kdbx").toFile()
        repo.saveToFile(backup,repo.createNewVault("Other"),c)
        val manager = RollingBackupManager(dir.resolve("history").toFile())
        assertFailsWith<IllegalArgumentException> {
            manager.restoreSnapshotVerified(backup,local) {
                require(repo.decodeBytes(it,c).rootGroupUuid == original.rootGroupUuid)
            }
        }
        assertTrue(before.contentEquals(local.readBytes()))
    }

    @Test fun configTransferExcludesUnrelatedDeviceFields() {
        // Mirrors switching from the private provider to WebDAV via cfg.copy(mode=...).
        val settings = SyncConfig(mode=SyncMode.PRIVATE_SYNC_V1,
            privateSyncAccessToken="dummy",privateSyncDeviceId="test-device")
        val dav = settings.copy(mode=SyncMode.WEBDAV)
        val pin = SyncConfigShareCodec.generatePin()
        val copied = SyncConfigShareCodec.decode(SyncConfigShareCodec.encode(dav,pin),pin)
        assertTrue(copied.privateSyncAccessToken.isEmpty() && copied.privateSyncDeviceId.isEmpty(),
            "WebDAV transfer should not carry private device fields")
    }
}
