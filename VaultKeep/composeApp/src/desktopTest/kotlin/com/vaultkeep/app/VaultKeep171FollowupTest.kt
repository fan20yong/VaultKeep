package com.vaultkeep.app

import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.platform.InMemorySessionVault
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.core.backup.BackupSnapshotInfo
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.model.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Assertions.*
import java.lang.reflect.Proxy
import java.nio.file.Path
import javax.swing.SwingUtilities

/** Real controller and KDBX, fake platform, local temp storage, no external service. */
class VaultKeep171FollowupTest {
    private val repo=KdbxVaultRepository(1024UL*1024UL,2UL,1U)
    private val creds=VaultCredentials("only-a-synthetic-fixture")
    private val blank=repo.createNewVault("Synthetic")
    private val a=VaultEntry(groupUuid=blank.rootGroupUuid,title="A",notes="a0",lastModifiedEpochMillis=1700000000000L)
    private val b=VaultEntry(groupUuid=blank.rootGroupUuid,title="B",notes="b0",lastModifiedEpochMillis=1700000000000L)
    private val data=blank.copy(entries=listOf(a,b))
    private lateinit var app:VaultAppController
    private fun edt(f:()->Unit) = SwingUtilities.invokeAndWait { f() }
    private fun until(reason:String, ok:()->Boolean) {
        val limit=System.nanoTime()+20_000_000_000L
        while(System.nanoTime()<limit) {
            var yes=false
            edt { yes=ok() }
            if(yes) return
            Thread.sleep(25)
        }
        throw AssertionError("timeout: "+reason)
    }
    private fun start(dir:Path,key:ByteArray?=null) {
        val platform=Proxy.newProxyInstance(PlatformBridge::class.java.classLoader,arrayOf(PlatformBridge::class.java)) { _,m,p ->
            when(m.name) {
                "defaultAppDataDir" -> dir.toFile()
                "getPlatformName" -> "isolated"
                "protectLocalSecret", "unprotectLocalSecret" -> p!![0]
                "isDesktop","getIsDesktop","getSupportsBiometric","hasSavedBiometricUnlock" -> false
                "clearClipboardNow" -> null
                else -> error("unexpected test platform operation: "+m.name)
            }
        } as PlatformBridge
        val local=dir.resolve("local.kdbx").toFile()
        val keyFile=key?.let { input -> dir.resolve("key-fixture.key").toFile().apply { writeBytes(input) } }
        repo.saveToFile(local,data,VaultCredentials(creds.masterPassword,key?.copyOf(),keyFile?.name))
        edt {
            app=VaultAppController(platform)
            app.selectVaultFile(local)
            if(keyFile!=null) app.selectKeyFile(keyFile)
            app.unlockVault(creds.masterPassword)
        }
        until("unlock"){ app.isUnlocked && !app.isBusy }
    }
    @AfterEach fun finish(){
        if(::app.isInitialized) edt { app.lockVault() }
    }
    private fun save(e:VaultEntry) {
        edt { app.saveEntry(e,false) }
        until("local save"){ !app.isBusy }
    }
    private fun reload()=repo.loadFromFile(app.currentVaultFile,creds)
    private fun storage()=com.vaultkeep.core.sync.SyncBaselineStore.storageKeyFor(data.rootGroupUuid,app.currentVaultFile)
    private fun meta(dir:Path)=com.vaultkeep.core.sync.SyncBaselineStore(dir.resolve("sync_baselines").toFile())
    private fun restore(dir:Path) {
        val f=dir.resolve("snapshot.kdbx").toFile()
        repo.saveToFile(f,data.copy(entries=listOf(a.copy(notes="from-test-backup"),b)),creds)
        edt { app.restoreFromSnapshot(BackupSnapshotInfo(f,f.length(),f.lastModified())) }
        until("restore completed"){!app.isBusy}
    }
    @Test fun ordinarySaveRetainsOtherWriter(@TempDir dir:Path) {
        start(dir)
        repo.saveToFile(app.currentVaultFile,data.copy(entries=listOf(a,b.copy(notes="external"))),creds)
        assertEquals("external",reload().entries.single{it.uuid==b.uuid}.notes)
        save(a.copy(notes="local"))
        assertEquals("external",reload().entries.single{it.uuid==b.uuid}.notes,"a local edit must merge or stop when the disk has changed")
    }
    @Test fun replacedVaultMustNotBeOverwritten(@TempDir dir:Path) {
        start(dir)
        val newVault=repo.createNewVault("Other synthetic file")
        repo.saveToFile(app.currentVaultFile,newVault,creds)
        assertEquals(newVault.rootGroupUuid,reload().rootGroupUuid)
        save(a.copy(notes="old-window"))
        assertEquals(newVault.rootGroupUuid,reload().rootGroupUuid,"editing the previous model must not replace the new vault")
    }
    @Test fun staleFormMustNotResetNewerPassword(@TempDir dir:Path) {
        start(dir)
        val form=app.vaultData!!.entries.single{it.uuid==a.uuid}
        save(form.copy(password="fixture-updated"))
        assertTrue(reload().entries.single{it.uuid==a.uuid}.password=="fixture-updated")
        save(form.copy(notes="only-note-changed"))
        assertTrue(reload().entries.single{it.uuid==a.uuid}.password=="fixture-updated","stale form reset the newer field")
    }
    @Test fun missingEntryMustNotReportUpdate(@TempDir dir:Path) {
        start(dir)
        val stale=a.copy(uuid=java.util.UUID.randomUUID().toString())
        save(stale)
        assertFalse(app.pendingLocalUploadCount>0 && reload().entries.none{it.uuid==stale.uuid},
            "missing update target counted as a mutation: "+app.snackbarMessage)
    }
    @Test fun restoreApprovalSurvivesRelockControl(@TempDir dir:Path) {
        start(dir)
        restore(dir)
        assertTrue(app.awaitingRestoreApproval)
        edt { app.lockVault(); app.unlockVault(creds.masterPassword) }
        until("reopen"){app.isUnlocked && !app.isBusy}
        assertTrue(app.awaitingRestoreApproval)
    }
    @Test fun oldConfirmationCannotApproveLaterRestore(@TempDir dir:Path) {
        start(dir)
        val oldBytes=app.currentVaultFile.readBytes()
        val key=storage()
        val s=meta(dir)
        val before=s.loadMetadata(data.rootGroupUuid,key)
        restore(dir)
        assertTrue(s.loadMetadata(data.rootGroupUuid,key).awaitingRestoreApproval)
        s.commitSyncResult(data.rootGroupUuid,SyncResult(success=true,message="earlier sync",
            confirmedRemoteBytes=oldBytes,localChangedDuringUpload=true),before.localRevision,storageKey=key)
        val after=s.loadMetadata(data.rootGroupUuid,key)
        assertTrue(after.awaitingRestoreApproval,"old confirmation cleared the approval flag of a later restore")
    }
    @Test fun restoreWithUnavailableMetadataIsConsistent(@TempDir dir:Path) {
        start(dir)
        val path=dir.resolve("sync_baselines").resolve(storage()+".meta.json").toFile()
        assertTrue(path.mkdirs())
        path.resolve("synthetic-marker").writeText("test")
        restore(dir)
        val disk=reload().entries.single{it.uuid==a.uuid}.notes
        val ui=app.vaultData!!.entries.single{it.uuid==a.uuid}.notes
        assertTrue(disk=="a0" || (ui==disk && app.awaitingRestoreApproval),
            "disk="+disk+" ui="+ui+" hold="+app.awaitingRestoreApproval+" msg="+app.snackbarMessage)
    }
    @Test fun oldLayoutPendingMustNotSilentlyDisappear(@TempDir dir:Path) {
        start(dir)
        edt { app.lockVault() }
        val s=meta(dir)
        s.recordLocalMutation(data.rootGroupUuid)
        assertEquals(1,s.loadMetadata(data.rootGroupUuid).pendingMutationCount.toInt())
        edt { app.unlockVault(creds.masterPassword) }
        until("upgrade"){app.isUnlocked && !app.isBusy}
        assertTrue(app.pendingLocalUploadCount>0 || app.snackbarMessage?.contains("迁移")==true,
            "legacy pending edit neither surfaced nor flagged for migration")
    }
    @Test fun freshConfirmedRestoreControl(@TempDir dir:Path) {
        start(dir)
        restore(dir)
        val key=storage()
        val s=meta(dir)
        val m=s.loadMetadata(data.rootGroupUuid,key)
        assertTrue(m.awaitingRestoreApproval)
        s.commitSyncResult(data.rootGroupUuid,SyncResult(success=true,message="current manual sync",
            confirmedRemoteBytes=app.currentVaultFile.readBytes()),m.localRevision,storageKey=key)
        assertFalse(s.loadMetadata(data.rootGroupUuid,key).awaitingRestoreApproval)
    }
    @Test fun invalidSelectedKeyCannotCreateControl(@TempDir dir:Path) {
        start(dir)
        val selected=dir.resolve("empty.key").toFile().apply { writeBytes(byteArrayOf()) }
        val original=app.currentVaultFile.readBytes()
        edt { app.lockVault();app.selectKeyFile(selected);app.createNewVault("synthetic",creds.masterPassword) }
        until("rejected"){!app.isBusy}
        assertFalse(app.isUnlocked)
        assertFalse(app.unlockError.isNullOrBlank())
        assertTrue(original.contentEquals(app.currentVaultFile.readBytes()))
    }
    @Test fun slowerRemoteEditWithCommonBase(@TempDir dir:Path) {
        val slow=data.copy(entries=listOf(a.copy(notes="offline",lastModifiedEpochMillis=a.lastModifiedEpochMillis-60000),b))
        val forward=com.vaultkeep.core.merge.VaultMerger.mergeThreeWay(data,slow,data)
        val reverse=com.vaultkeep.core.merge.VaultMerger.mergeThreeWay(data,data,slow)
        assertEquals("offline",forward.mergedVault.entries.single{it.uuid==a.uuid}.notes)
        assertTrue(reverse.mergedVault.entries.single{it.uuid==a.uuid}.notes=="offline" ||
            reverse.detectedConflicts.any{it.entryUuid==a.uuid},"remote-only edit was silently lost")
    }
    @Test fun deletionChoiceMustNotWritePlaceholder(@TempDir dir:Path) {
        start(dir)
        save(a.copy(password="synthetic-nonempty"))
        val vaulted=reload()
        val existing=vaulted.entries.single{it.uuid==a.uuid}
        val deleted=vaulted.copy(entries=vaulted.entries.filter{it.uuid!=a.uuid},
           deletedObjects=listOf(DeletedObjectRecord(a.uuid,existing.lastModifiedEpochMillis)))
        val result=com.vaultkeep.core.merge.VaultMerger.merge(vaulted,deleted)
        val conflict=result.detectedConflicts.single{it.entryUuid==a.uuid}
        edt { app.resolveConflict(conflict,com.vaultkeep.app.state.ConflictResolutionChoice.KEEP_REMOTE,true) }
        until("resolve deletion"){!app.isBusy}
        val after=reload()
        assertFalse(after.activeEntries().any{it.uuid==a.uuid && it.password.isBlank()},
            "choosing the deleted version wrote a live entry with an empty password")
    }
    @Test fun approvalAfterCorruptMetadata(@TempDir dir:Path) {
        start(dir)
        restore(dir)
        assertTrue(app.awaitingRestoreApproval)
        val path=dir.resolve("sync_baselines").resolve(storage()+".meta.json").toFile()
        edt { app.lockVault() }
        assertTrue(path.exists())
        path.writeText("{")
        edt { app.unlockVault(creds.masterPassword) }
        until("check damaged metadata"){!app.isBusy}
        assertTrue(!app.isUnlocked || app.awaitingRestoreApproval,
            "restored vault reopened without hold after truncated metadata")
    }
    @Test fun csvTargetOutsideNestedRecycle(@TempDir dir:Path){
        val hidden=VaultGroup(name="浏览器导入",parentUuid=blank.metadata.recycleBinUuid!!)
        val before=blank.copy(groups=blank.groups+hidden)
        val csv="name,url,username,password\nSynthetic,https://example.test,demo,fixture"
        val result=com.vaultkeep.core.importer.BrowserCsvImporter.importText(csv,before)
        assertTrue(result.updatedVault.entries.isNotEmpty())
        assertTrue(result.updatedVault.activeEntries().isNotEmpty(),"imported entry landed under a recycled ancestor")
    }
    @Test fun legacyKeyReferenceMustSurviveRestart(@TempDir dir:Path){
        start(dir)
        val missing=dir.resolve("configured-but-missing.key").toFile()
        edt {
            app.lockVault()
            app.selectKeyFile(missing)
            app=VaultAppController(app.platformBridge)
        }
        assertEquals(missing.absolutePath,app.preferences.lastKeyFilePath)
        edt { app.createNewVault("New synthetic",creds.masterPassword) }
        until("creation stopped or explicit confirmation needed"){!app.isBusy}
        assertFalse(app.isUnlocked && runCatching { reload() }.isSuccess,
            "missing configured key on startup allowed a new password-only vault")
    }
    @Test fun sameRootConflictQueueIsolation(@TempDir dir:Path){
        val store=com.vaultkeep.core.sync.SyncConflictStore(dir.resolve("conflicts").toFile())
        val pending=VaultConflictRecord(entryUuid=a.uuid,title=a.title,localSnapshot=a.toHistoryItem(),
            remoteSnapshot=a.copy(notes="other").toHistoryItem())
        store.addConflicts(blank.rootGroupUuid,listOf(pending),creds)
        start(dir)
        assertEquals(1,app.pendingConflicts.size)
        val clone=dir.resolve("clone.kdbx").toFile()
        repo.saveToFile(clone,data,creds)
        edt { app.selectVaultFile(clone); app.unlockVault(creds.masterPassword) }
        until("reopen clone"){app.isUnlocked && !app.isBusy}
        assertTrue(app.pendingConflicts.isEmpty(),"conflict inbox followed the root UUID to a different local file")
    }
    @Test fun switchingTargetBeforeUnlockFinishes(@TempDir dir:Path){
        start(dir)
        val next=dir.resolve("second.kdbx").toFile()
        val other=repo.createNewVault("Second")
        repo.saveToFile(next,other,creds)
        edt {
            app.lockVault()
            app.unlockVault(creds.masterPassword)
            app.selectVaultFile(next)
        }
        val limit=System.nanoTime()+5_000_000_000L
        var busy=true
        while(busy && System.nanoTime()<limit) {
            Thread.sleep(35)
            edt { busy=app.isBusy }
        }
        assertFalse(app.isUnlocked,"old vault published after switching")
        assertEquals(other.rootGroupUuid,repo.loadFromFile(next,creds).rootGroupUuid)
        assertFalse(busy,"newly selected locked vault remains busy after the old unlock was invalidated")
    }
}

