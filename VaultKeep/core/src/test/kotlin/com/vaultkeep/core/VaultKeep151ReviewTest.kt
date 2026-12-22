package com.vaultkeep.core

import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.model.*
import com.vaultkeep.core.sync.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

/** All data is synthetic. Only JUnit temp files and in-memory provider calls. */
class VaultKeep151ReviewTest {
    private val repo = KdbxVaultRepository(1024UL*1024UL,2UL,1U)
    private val creds = VaultCredentials("only-a-synthetic-fixture")
    private val empty = repo.createNewVault("Synthetic")
    private val id = empty.rootGroupUuid
    private val a = VaultEntry(groupUuid=id,title="A",notes="base",lastModifiedEpochMillis=1_700_000_000_000L)
    private val b = VaultEntry(groupUuid=id,title="B",notes="base",lastModifiedEpochMillis=a.lastModifiedEpochMillis)
    private val base = empty.copy(entries=listOf(a,b))
    private val mine = a.copy(notes="my-edit",lastModifiedEpochMillis=a.lastModifiedEpochMillis+120000)
    private val theirs = a.copy(notes="other-edit",lastModifiedEpochMillis=a.lastModifiedEpochMillis+60000)
    private val local = base.copy(entries=listOf(mine,b))
    private val other = base.copy(entries=listOf(theirs,b))
    private fun record(i:Int): VaultConflictRecord {
        val item=VaultEntry(groupUuid=id,title="test-$i",notes="version-one")
        return VaultConflictRecord(entryUuid=item.uuid,title=item.title,
            localSnapshot=item.toHistoryItem(),remoteSnapshot=item.copy(notes="version-two").toHistoryItem(),
            detectedAtEpochMillis=a.lastModifiedEpochMillis+i*1000L)
    }

    private inner class Provider(var data:VaultData,val rejectFirst:Boolean=false): SyncProvider {
        override val providerName="in-memory"
        var uploads=0
        var accepted:ByteArray?=null
        override suspend fun testConnection()=Result.success("ok")
        override suspend fun download():Result<RemoteVaultSnapshot?> =
            Result.success(RemoteVaultSnapshot(repo.encodeToBytes(data,creds),"v$uploads"))
        override suspend fun upload(bytes:ByteArray,expectedEtag:String?):Result<String?> {
            uploads++
            if (rejectFirst && uploads==1) {
                data=data.copy(entries=data.entries.map {
                    if (it.uuid==b.uuid) it.copy(notes="new-b",lastModifiedEpochMillis=b.lastModifiedEpochMillis+180000) else it
                })
                return Result.failure(IllegalStateException("SYNC_CONFLICT"))
            }
            accepted=bytes
            return Result.success("ok-$uploads")
        }
    }
    private suspend fun concurrentEdits(dir:Path, retry:Boolean) {
        val file=dir.resolve("local.kdbx").toFile()
        val backup=RollingBackupManager(dir.resolve("history").toFile())
        val initial=repo.saveToFile(file,local,creds)
        val p=Provider(other,retry)
        val result=SyncCoordinator(repo,backup).sync(file,local,creds,p,baseVault=base,
            expectedLocalDiskSha256=backup.sha256Hex(initial))
        assertTrue(result.success)
        val uploaded=repo.decodeBytes(assertNotNull(p.accepted),creds)
        val onDisk=repo.loadFromFile(file,creds)
        for (v in listOf(uploaded,onDisk)) {
            val entry=v.entries.single { it.uuid==a.uuid }
            assertEquals("my-edit",entry.notes)
            assertTrue(entry.history.any { it.notes=="other-edit" })
            if (retry) assertEquals("new-b",v.entries.single {it.uuid==b.uuid}.notes)
        }
        assertEquals(1,result.conflicts.count { it.entryUuid==a.uuid },
            "same-entry conflict must be reported once across ${p.uploads} upload attempt(s)")
    }
    @Test fun ordinarySameEntryConflict(@TempDir dir:Path)=runTest { concurrentEdits(dir,false) }
    @Test fun conflictSurvivesRetryWithIndependentRemoteEdit(@TempDir dir:Path)=runTest { concurrentEdits(dir,true) }

    @Test fun concurrentDiskConflictReachesInbox(@TempDir dir:Path)=runTest {
        val file=dir.resolve("local.kdbx").toFile()
        val backup=RollingBackupManager(dir.resolve("history").toFile())
        val first=repo.saveToFile(file,local,creds)
        repo.saveToFile(file,other,creds,backup)
        val result=SyncCoordinator(repo,backup).sync(file,local,creds,Provider(base),baseVault=base,
            expectedLocalDiskSha256=backup.sha256Hex(first))
        if (result.success) {
            val current=repo.loadFromFile(file,creds).entries.single { it.uuid==a.uuid }
            assertTrue(current.history.any { it.notes=="other-edit" })
            assertEquals(1,result.conflicts.count { it.entryUuid==a.uuid },"same-entry local reconciliation conflict")
        } else assertEquals("other-edit",repo.loadFromFile(file,creds).entries.single { it.uuid==a.uuid }.notes)
    }

    @Test fun damagedMainAndOverflowRecoverAfterRestart(@TempDir dir:Path) {
        val root=dir.toFile()
        val store=SyncConflictStore(root)
        val first=record(1)
        val next=record(2)
        val last=record(3)
        store.addConflicts(id,listOf(first),creds)
        val main=root.listFiles()!!.single { it.name.endsWith(".vkenc") }
        val original=main.readBytes()
        main.writeBytes(original.copyOf(original.size-5))
        store.addConflicts(id,listOf(next),creds)
        val restart=SyncConflictStore(root)
        val state=restart.loadDetailed(id,credentials=creds)
        assertNotNull(state.warningMessage)
        assertEquals(next.id,state.records.single().id)
        main.writeBytes(original)
        restart.addConflicts(id,listOf(last),creds)
        val final=SyncConflictStore(root).loadDetailed(id,credentials=creds)
        assertNull(final.warningMessage)
        assertEquals(setOf(first.id,next.id,last.id),final.records.map { it.id }.toSet())
    }

    @Test fun migrationPreservesPreviouslyUnresolvedItems(@TempDir dir:Path) {
        val store=SyncConflictStore(dir.toFile())
        val old=record(0)
        store.addConflicts(id,listOf(old),creds)
        val legacy=(1..50).map { record(it) }
        val file=dir.resolve("$id.conflicts.json").toFile()
        file.writeText(Json.encodeToString(legacy))
        val migration=store.migrateLegacyPlaintextIfNeeded(id,creds)
        val records=SyncConflictStore(dir.toFile()).load(id,credentials=creds)
        val remaining=records.map { it.id }.toSet()
        assertTrue(old.id in remaining,"pre-existing encrypted item lost, cleaned=${migration.legacyFileCleaned}, remaining=${remaining.size}")
        assertTrue(file.exists() || legacy.all { it.id in remaining })
    }

    @Test fun davUserAndPathBinding() {
        val cfg=SyncConfig(mode=SyncMode.WEBDAV,webDavUrl="https://EXAMPLE.org:443/Case",webDavUsername="a")
        val key=SyncBaselineStore.bindingKeyFor(cfg)
        assertEquals(key,SyncBaselineStore.bindingKeyFor(cfg.copy(webDavUrl="https://example.org/Case")))
        assertNotEquals(key,SyncBaselineStore.bindingKeyFor(cfg.copy(webDavUsername="b")))
        assertNotEquals(key,SyncBaselineStore.bindingKeyFor(cfg.copy(webDavUrl="https://example.org/case")))
    }
}
