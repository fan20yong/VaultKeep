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
class VaultKeep180ReviewTest {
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
    @Test fun restoreMustNotReplaceAnotherRoot(@TempDir dir:Path) {
        start(dir)
        val other=repo.createNewVault("synthetic-second-vault")
        repo.saveToFile(app.currentVaultFile,other,creds)
        assertEquals(other.rootGroupUuid,reload().rootGroupUuid)
        restore(dir)
        assertEquals(other.rootGroupUuid,reload().rootGroupUuid,"restore replaced the other vault at the current path")
    }
    @Test fun restoreMissingMetaShouldStayPaused(@TempDir dir:Path) {
        start(dir)
        restore(dir)
        assertTrue(app.awaitingRestoreApproval)
        val path=dir.resolve("sync_baselines").resolve(storage()+".meta.json").toFile()
        edt {app.lockVault()}
        assertTrue(path.renameTo(dir.resolve("simulated-metadata-loss.bak").toFile()))
        edt {app.unlockVault(creds.masterPassword)}
        until("reopen"){!app.isBusy}
        assertTrue(!app.isUnlocked || app.awaitingRestoreApproval,"missing metadata removed the restore hold")
    }
    @Test fun editsShouldNotRecreateMovedFile(@TempDir dir:Path) {
        start(dir)
        val current=app.currentVaultFile
        assertTrue(current.renameTo(dir.resolve("moved.kdbx").toFile()))
        save(a.copy(notes="edit"))
        assertFalse(current.exists(),"old editor silently recreated moved file")
    }
    @Test fun ordinarySaveMetadataFailure(@TempDir dir:Path) {
        start(dir)
        val path=dir.resolve("sync_baselines").resolve(storage()+".meta.json").toFile()
        assertTrue(path.mkdirs())
        path.resolve("marker").writeText("fixture")
        save(a.copy(notes="new"))
        val onDisk=reload().entries.single{it.uuid==a.uuid}.notes
        val inUi=app.vaultData?.entries?.single{it.uuid==a.uuid}?.notes
        assertTrue(onDisk=="a0" || (!app.isUnlocked || (onDisk==inUi && (app.pendingLocalUploadCount>0 || app.awaitingRestoreApproval))),
            "disk="+onDisk+" UI="+inUi+" pending="+app.pendingLocalUploadCount)
    }
    @Test fun sameSecondFormAfterExternalReconcile(@TempDir dir:Path) {
        start(dir)
        val oldForm=app.vaultData!!.entries.single{it.uuid==a.uuid}
        val other=reload()
        repo.saveToFile(app.currentVaultFile,other.copy(entries=other.entries.map {
            if(it.uuid==a.uuid) it.copy(password="fixture-changed") else it
        }),creds)
        save(b.copy(notes="new-b"))
        val fresh=reload().entries.single{it.uuid==a.uuid}
        assertTrue(fresh.password=="fixture-changed" && fresh.lastModifiedEpochMillis==oldForm.lastModifiedEpochMillis)
        save(oldForm.copy(notes="note-only"))
        assertTrue(reload().entries.single{it.uuid==a.uuid}.password=="fixture-changed",
            "stale same-second form reset newer password")
    }
    @Test fun sameSecondImmediateEditControl(@TempDir dir:Path) {
        start(dir)
        val oldForm=app.vaultData!!.entries.single{it.uuid==a.uuid}
        val other=reload()
        repo.saveToFile(app.currentVaultFile,other.copy(entries=other.entries.map {
            if(it.uuid==a.uuid) it.copy(password="fixture-changed") else it
        }),creds)
        save(oldForm.copy(notes="note-only"))
        assertTrue(reload().entries.single{it.uuid==a.uuid}.password=="fixture-changed")
    }
    @Test fun duplicateNewSubmission(@TempDir dir:Path) {
        start(dir)
        val e=VaultEntry(groupUuid=data.rootGroupUuid,title="synthetic")
        edt {app.saveEntry(e,true);app.saveEntry(e,true)}
        until("double submit"){!app.isBusy}
        assertEquals(1,reload().entries.count{it.uuid==e.uuid},"two creates with the same ID produced more than one entry")
    }
    @Test fun restoreControl(@TempDir dir:Path) {
        start(dir)
        restore(dir)
        assertEquals("from-test-backup",reload().entries.single{it.uuid==a.uuid}.notes)
        assertTrue(app.awaitingRestoreApproval)
    }
}

