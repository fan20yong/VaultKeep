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
class VaultKeep152ControllerTest {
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
    @Test fun sequentialSaveControl(@TempDir dir:Path){
        start(dir)
        edt { app.saveEntry(a.copy(notes="a1"),false) }
        until("first"){!app.isBusy}
        edt { app.saveEntry(b.copy(notes="b1"),false) }
        until("second"){!app.isBusy}
        val after=repo.loadFromFile(app.currentVaultFile,creds)
        assertEquals(listOf("a1","b1"),after.entries.sortedBy{it.title}.map{it.notes})
    }
    private fun editWithKey(dir:Path, input:ByteArray) {
        start(dir,input)
        edt { app.saveEntry(a.copy(notes="a1"),false) }
        until("save with selected key"){!app.isBusy}
        val f=app.currentVaultFile
        edt { app.lockVault() }
        val key=dir.resolve("key-fixture.key").toFile()
        assertTrue(input.contentEquals(key.readBytes()))
        val reopened=runCatching { repo.loadFromFile(f,VaultCredentials(creds.masterPassword,key.readBytes(),key.name)) }
        assertTrue(reopened.isSuccess,"controller-saved KDBX cannot reopen with original key file")
        assertEquals("a1",reopened.getOrThrow().entries.single {it.uuid==a.uuid}.notes)
    }
    @Test fun desktopRawKeyLifecycle(@TempDir dir:Path) = editWithKey(dir,ByteArray(32){(it+11).toByte()})
    @Test fun desktopXmlKeyLifecycleControl(@TempDir dir:Path) =
        editWithKey(dir,com.vaultkeep.core.crypto.KeyFileGenerator.generateKeyFileXmlBytes())
    @Test fun overlappingSavesMustKeepBothEdits(@TempDir dir:Path){
        start(dir)
        edt {
            app.saveEntry(a.copy(notes="a1"),false)
            app.saveEntry(b.copy(notes="b1"),false)
        }
        until("both writes acknowledged"){app.pendingLocalUploadCount>=2 && !app.isBusy}
        val after=repo.loadFromFile(app.currentVaultFile,creds)
        assertEquals(listOf("a1","b1"),after.entries.sortedBy{it.title}.map{it.notes})
    }
    @Test fun lockClearsAutofillControl(@TempDir dir:Path){
        start(dir)
        edt {
            assertTrue(InMemorySessionVault.isUnlocked())
            app.lockVault()
            assertFalse(InMemorySessionVault.isUnlocked())
            assertNull(app.vaultData)
            assertTrue(app.pendingConflicts.isEmpty())
        }
    }
    @Test fun sameUuidCopyDoesNotInheritPendingEdits(@TempDir dir:Path){
        start(dir)
        val clone=dir.resolve("copy.kdbx").toFile()
        repo.saveToFile(clone,data,creds)
        edt { app.saveEntry(a.copy(notes="a1"),false) }
        until("save"){!app.isBusy && app.pendingLocalUploadCount==1}
        edt { app.selectVaultFile(clone); app.unlockVault(creds.masterPassword) }
        until("reload"){app.isUnlocked && !app.isBusy}
        assertEquals(0,app.pendingLocalUploadCount,"no edits made in the selected copy")
    }
    @Test fun restoreMustWaitForManualApproval(@TempDir dir:Path){
        start(dir)
        val folder=dir.resolve("remote").toFile().apply{mkdirs()}
        val remote=folder.resolve("test.kdbx")
        val initial=repo.saveToFile(remote,data,creds)
        val saved=dir.resolve("snapshot.kdbx").toFile()
        repo.saveToFile(saved,data.copy(entries=listOf(a.copy(notes="from-backup",lastModifiedEpochMillis=a.lastModifiedEpochMillis+60000),b)),creds)
        edt {
            app.updateSyncConfig(SyncConfig(mode=SyncMode.LOCAL_FOLDER,localFolderPath=folder.absolutePath,
                remoteFileName=remote.name,autoSyncOnSave=true,autoPullOnUnlock=true,syncEnabled=true))
            app.syncNow()
        }
        until("baseline"){!app.isBusy && app.lastSyncEpochMillis!=null}
        edt { app.restoreFromSnapshot(BackupSnapshotInfo(saved,saved.length(),saved.lastModified())) }
        until("restore"){!app.isBusy && app.pendingLocalUploadCount>0}
        edt { assertEquals("from-backup",app.vaultData!!.entries.single{it.uuid==a.uuid}.notes) }
        val timeBefore=app.lastSyncEpochMillis
        edt { app.checkRemoteHeadAndPullIfNeeded() }
        for(i in 1..80) {
            var complete=false
            edt { complete=app.lastSyncEpochMillis!=timeBefore && !app.isBusy }
            if(complete) break
            Thread.sleep(40)
        }
        val actual=repo.loadFromFile(remote,creds).entries.single{it.uuid==a.uuid}.notes
        assertEquals("a0",actual,"automatic check changed remote content before manual approval")
    }
    @Test fun delayedResolutionChecksLatestEntry(@TempDir dir:Path){
        val store=com.vaultkeep.core.sync.SyncConflictStore(dir.resolve("conflicts").toFile())
        val pending=VaultConflictRecord(entryUuid=a.uuid,title=a.title,localSnapshot=a.toHistoryItem(),
            remoteSnapshot=a.copy(notes="other").toHistoryItem())
        store.addConflicts(blank.rootGroupUuid,listOf(pending),creds)
        start(dir)
        edt { assertEquals(1,app.pendingConflicts.size); app.saveEntry(a.copy(notes="new-after-conflict"),false) }
        until("new edit"){!app.isBusy}
        edt { app.resolveConflict(app.pendingConflicts.single(),com.vaultkeep.app.state.ConflictResolutionChoice.KEEP_REMOTE) }
        until("resolution"){!app.isBusy}
        assertEquals("new-after-conflict",repo.loadFromFile(app.currentVaultFile,creds).entries.single{it.uuid==a.uuid}.notes,
            "a later edit needs reconfirmation before applying an old decision")
    }
    @Test fun pushOnlyCanResumeAfterRestart(@TempDir dir:Path){
        start(dir)
        val folder=dir.resolve("remote").toFile().apply{mkdirs()}
        val remote=folder.resolve("push.kdbx")
        repo.saveToFile(remote,data,creds)
        edt {
            app.updateSyncConfig(SyncConfig(mode=SyncMode.LOCAL_FOLDER,localFolderPath=folder.absolutePath,
                remoteFileName=remote.name,autoSyncOnSave=true,autoPullOnUnlock=false,syncEnabled=true,autoUploadDebounceMillis=1200))
            app.syncNow()
        }
        until("baseline"){!app.isBusy && app.lastSyncEpochMillis!=null}
        edt { app.saveEntry(a.copy(notes="offline"),false) }
        until("local edit"){!app.isBusy && app.pendingLocalUploadCount==1}
        edt { app.lockVault(); app.unlockVault(creds.masterPassword) }
        until("reopen"){app.isUnlocked && !app.isBusy}
        edt { app.checkRemoteHeadAndPullIfNeeded() }
        for(i in 1..80){
            var done=false
            edt { done=app.pendingLocalUploadCount==0 }
            if(done) break
            Thread.sleep(40)
        }
        assertEquals("offline",repo.loadFromFile(remote,creds).entries.single{it.uuid==a.uuid}.notes,
            "pending push not resumed after reopen and foreground poll")
    }
}
