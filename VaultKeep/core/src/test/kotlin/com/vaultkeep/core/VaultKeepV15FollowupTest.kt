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

/** Only in-memory providers and synthetic files in JUnit temporary directories. */
class VaultKeepV15FollowupTest {
    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val creds = VaultCredentials("synthetic-review-only")
    private val empty = repo.createNewVault("Synthetic")
    private val id = empty.rootGroupUuid
    private val a = VaultEntry(groupUuid=id,title="A",notes="A0",lastModifiedEpochMillis=1_700_000_000_000L)
    private val b = a.copy(uuid=java.util.UUID.randomUUID().toString(),title="B",notes="B0")
    private val a1 = a.copy(notes="A1",lastModifiedEpochMillis=a.lastModifiedEpochMillis+60000)
    private val b1 = b.copy(notes="B1",lastModifiedEpochMillis=b.lastModifiedEpochMillis+60000)
    private val base = empty.copy(entries=listOf(a,b))
    private val mem = base.copy(entries=listOf(a1,b))
    private val disk = base.copy(entries=listOf(a,b1))
    private fun conflict(x: VaultEntry, y: VaultEntry) = VaultConflictRecord(
        entryUuid=x.uuid,title=x.title,localSnapshot=x.toHistoryItem(),remoteSnapshot=y.toHistoryItem())
    private fun values(v: VaultData) = v.entries.sortedBy { it.title }.map { it.notes }

    private inner class Remote(val onDownload: () -> Unit = {}) : SyncProvider {
        override val providerName = "in-memory"
        var captured: ByteArray? = null
        override suspend fun testConnection() = Result.success("OK")
        override suspend fun download(): Result<RemoteVaultSnapshot?> {
            onDownload()
            return Result.success(RemoteVaultSnapshot(repo.encodeToBytes(base,creds),"v1"))
        }
        override suspend fun upload(bytes:ByteArray,expectedEtag:String?):Result<String?> {
            captured=bytes
            return Result.success("v2")
        }
    }

    private suspend fun checkSync(dir: Path, saved: VaultData, expected: List<String>) {
        val local = dir.resolve("test.kdbx").toFile()
        repo.saveToFile(local,saved,creds)
        val remote=Remote()
        val snapshots=RollingBackupManager(dir.resolve("backups").toFile())
        val res=SyncCoordinator(repo,snapshots).sync(local,mem,creds,remote,baseVault=base)
        if (!res.success || !res.convergedWithRemote) {
            assertEquals(values(saved),values(repo.loadFromFile(local,creds)))
            assertNull(remote.captured,"An aborted merge must not replace the remote")
            return
        }
        val accepted=repo.decodeBytes(assertNotNull(remote.captured),creds)
        val confirmed=assertNotNull(res.confirmedRemoteVault)
        val reopened=repo.loadFromFile(local,creds)
        val all=listOf(confirmed,accepted,reopened).map { values(it) }
        assertEquals(List(3){expected},all,"confirmed model / actual uploaded KDBX / reopened local KDBX")
    }

    @Test fun ordinaryUploadAgreesWithConfirmation(@TempDir dir: Path) = runTest {
        checkSync(dir,mem,listOf("A1","B0"))
    }
    @Test fun independentMemoryAndDiskEditsAgreeAfterReportedConvergence(@TempDir dir: Path) = runTest {
        checkSync(dir,disk,listOf("A1","B1"))
    }

    @Test fun secondWriterDuringDownloadMustNotCauseFalseConvergence(@TempDir dir: Path) = runTest {
        val file=dir.resolve("shared.kdbx").toFile()
        val backups=RollingBackupManager(dir.resolve("history").toFile())
        val first=repo.saveToFile(file,mem,creds)
        val firstSha=backups.sha256Hex(first)
        val session=repo.loadFromFile(file,creds)
        val remote=Remote { repo.saveToFile(file,disk,creds,backups) }
        val result=SyncCoordinator(repo,backups).sync(file,session,creds,remote,
            baseVault=base,expectedLocalDiskSha256=firstSha)
        if (result.success && result.convergedWithRemote) {
            val confirmed=values(assertNotNull(result.confirmedRemoteVault))
            val accepted=values(repo.decodeBytes(assertNotNull(remote.captured),creds))
            val reopened=values(repo.loadFromFile(file,creds))
            assertEquals(List(3){listOf("A1","B1")},listOf(confirmed,accepted,reopened),
                "after two actual saves: confirmed / uploaded / reopened")
        } else {
            assertNull(remote.captured)
            assertEquals(values(disk),values(repo.loadFromFile(file,creds)))
        }
    }

    private fun checkDamagedInbox(dir: Path, remove: Boolean) {
        val store=SyncConflictStore(dir.toFile())
        val rec=conflict(a,a1)
        store.addConflicts(id,listOf(rec),creds)
        val file=dir.toFile().listFiles()!!.single { it.name.endsWith(".vkenc") }
        val incomplete=file.readBytes().dropLast(8).toByteArray()
        file.writeBytes(incomplete)
        runCatching {
            if (remove) store.remove(id,rec.id,credentials=creds)
            else store.addConflicts(id,listOf(conflict(b,b1)),creds)
        }
        assertTrue(dir.toFile().walkTopDown().any { it.isFile && it.readBytes().contentEquals(incomplete) },
            "Keep the unreadable original or a quarantined byte-for-byte copy")
    }

    @Test fun damagedInboxSurvivesAppend(@TempDir dir: Path) = checkDamagedInbox(dir,false)
    @Test fun damagedInboxSurvivesRemove(@TempDir dir: Path) = checkDamagedInbox(dir,true)

    @Test fun differentCaseSensitiveDavPathsDoNotShareBaseline(@TempDir dir: Path) {
        val s=SyncBaselineStore(dir.toFile())
        val cfg=SyncConfig(mode=SyncMode.WEBDAV, webDavUrl="https://dav.example/Family")
        val target=cfg.copy(webDavUrl="https://dav.example/family")
        s.saveConfirmedBaseline(id,repo.encodeToBytes(base,creds),"v1",1L,SyncBaselineStore.bindingKeyFor(cfg))
        val restored=s.loadBaselineVault(id,creds,repo,SyncBaselineStore.bindingKeyFor(target)).first
        assertTrue(restored==null,"Distinct case-sensitive paths must not reuse the same baseline")
    }

    @Test fun matchingBindingRestoresBaseline(@TempDir dir: Path) {
        val s=SyncBaselineStore(dir.toFile())
        val key=SyncBaselineStore.bindingKeyFor(SyncConfig(mode=SyncMode.WEBDAV,webDavUrl="https://dav.example/Family"))
        s.saveConfirmedBaseline(id,repo.encodeToBytes(base,creds),"v1",1L,key)
        assertEquals(values(base),values(assertNotNull(s.loadBaselineVault(id,creds,repo,key).first)))
    }
}
