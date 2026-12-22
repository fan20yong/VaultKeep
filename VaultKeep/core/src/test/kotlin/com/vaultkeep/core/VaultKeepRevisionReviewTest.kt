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

/** Synthetic KDBX files and a memory provider only. No access to production data. */
class VaultKeepRevisionReviewTest {
    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val c = VaultCredentials("synthetic-only")
    private val empty = repo.createNewVault("Synthetic")
    private val row = VaultEntry(groupUuid = empty.rootGroupUuid, title = "item",
        notes = "original", lastModifiedEpochMillis = 1_700_000_000_000L)
    private val id = empty.rootGroupUuid
    private val original = empty.copy(entries = listOf(row))
    private fun edited(n: Int) = empty.copy(entries = listOf(row.copy(notes = "revision-$n",
        lastModifiedEpochMillis = row.lastModifiedEpochMillis + n * 60000L)))
    private val other = original.copy(entries = original.entries + VaultEntry(groupUuid=id, title="other"))
    private fun engine(dir: Path) = SyncCoordinator(repo, RollingBackupManager(dir.resolve("snapshots").toFile()))
    private fun note(v: VaultData) = v.entries.single { it.uuid == row.uuid }.notes
    private inner class Remote(var data: VaultData = original) : SyncProvider {
        override val providerName = "memory"
        var count = 0
        var accept: (ByteArray) -> Result<String?> = { Result.success("v2") }
        override suspend fun testConnection() = Result.success("OK")
        override suspend fun download(): Result<RemoteVaultSnapshot?> =
            Result.success(RemoteVaultSnapshot(repo.encodeToBytes(data,c), "version-$count"))
        override suspend fun upload(bytes: ByteArray, expectedEtag: String?): Result<String?> {
            count++
            return accept(bytes)
        }
    }

    @Test fun restartWithPersistedBase(@TempDir dir: Path) = runTest {
        val local = dir.resolve("local.kdbx").toFile()
        val folder = dir.resolve("state").toFile()
        val store = SyncBaselineStore(folder)
        store.saveConfirmedBaseline(id, repo.encodeToBytes(original,c), "v1", 0L)
        repo.saveToFile(local, edited(1), c)
        store.recordLocalMutation(id)
        val base = assertNotNull(SyncBaselineStore(folder).loadBaselineVault(id,c,repo).first)
        val res = engine(dir).sync(local,repo.loadFromFile(local,c),c,Remote(),allowUpload=false,baseVault=base)
        assertTrue(res.success)
        assertFalse(res.convergedWithRemote)
        assertEquals("revision-1",note(repo.loadFromFile(local,c)))
    }

    @Test fun pushOnlyMustPauseOnRemoteChange(@TempDir dir: Path) = runTest {
        val local = dir.resolve("local.kdbx").toFile()
        repo.saveToFile(local,edited(1),c)
        val remote = Remote(other)
        val res = engine(dir).sync(local,edited(1),c,remote,allowPull=false,baseVault=original)
        assertFalse(res.success)
        assertEquals(0,remote.count)
        assertEquals("revision-1",note(repo.loadFromFile(local,c)))
    }

    @Test fun alreadySavedChangeSurvivesStaleMemory(@TempDir dir: Path) = runTest {
        val local = dir.resolve("local.kdbx").toFile()
        repo.saveToFile(local,edited(1),c)
        engine(dir).sync(local,original,c,Remote(other),allowUpload=false,baseVault=original)
        assertEquals("revision-1",note(repo.loadFromFile(local,c)))
    }

    @Test fun retryMustPreserveSaveDuringFirstUpload(@TempDir dir: Path) = runTest {
        val local = dir.resolve("local.kdbx").toFile()
        repo.saveToFile(local,edited(1),c)
        val remote = Remote()
        remote.accept = {
            if (remote.count == 1) {
                repo.saveToFile(local,edited(2),c)
                remote.data = other
                Result.failure(IllegalStateException("SYNC_CONFLICT"))
            } else Result.success("v3")
        }
        val res = engine(dir).sync(local,edited(1),c,remote,baseVault=original)
        assertEquals("revision-2",note(repo.loadFromFile(local,c)), "success=${res.success}, uploads=${remote.count}")
    }

    @Test fun confirmedBaselineMustMatchUploadedContent(@TempDir dir: Path) = runTest {
        val local = dir.resolve("local.kdbx").toFile()
        val store = SyncBaselineStore(dir.resolve("state").toFile())
        store.saveConfirmedBaseline(id,repo.encodeToBytes(original,c),"v1",0L)
        repo.saveToFile(local,edited(1),c)
        val start = store.recordLocalMutation(id).localRevision
        val remote = Remote()
        var accepted = ""
        remote.accept = {
            accepted = note(repo.decodeBytes(it,c))
            repo.saveToFile(local,edited(2),c)
            store.recordLocalMutation(id)
            Result.success("v2")
        }
        val res = engine(dir).sync(local,edited(1),c,remote,baseVault=original)
        assertEquals("revision-1",accepted)
        assertEquals("revision-2",note(repo.loadFromFile(local,c)))
        // Mirror the baseline write in VaultAppController. This does not instantiate the UI.
        if (res.success && res.convergedWithRemote) {
            store.saveConfirmedBaseline(id,local.readBytes(),res.remoteEtag,start)
            assertEquals(accepted,note(assertNotNull(store.loadBaselineVault(id,c,repo).first)))
        } else assertFalse(res.convergedWithRemote)
    }
}
