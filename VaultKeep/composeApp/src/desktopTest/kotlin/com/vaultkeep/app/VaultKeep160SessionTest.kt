package com.vaultkeep.app

import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.platform.InMemorySessionVault as Session
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.model.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Assertions.*
import java.lang.reflect.Proxy
import java.nio.file.Path
import javax.swing.SwingUtilities

/** Build 8 shared JVM logic. No real Android services, biometrics or UI. */
class VaultKeep160SessionTest {
    private val repo=KdbxVaultRepository(1024UL*1024UL,2UL,1U)
    private val creds=VaultCredentials("synthetic-session-fixture")
    private val blank=repo.createNewVault("Synthetic")
    private val data=blank.copy(entries=listOf("A","B").map {
        VaultEntry(groupUuid=blank.rootGroupUuid,title=it,username="demo",url="https://example.test",password="fixture-"+it)
    })
    private lateinit var app:VaultAppController
    private fun edt(f:()->Unit)=SwingUtilities.invokeAndWait { f() }
    private fun controller(dir:Path) {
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
        edt { app=VaultAppController(platform) }
    }
    private fun resetSession(){
        Session.clear()
        Session.setIdleLockCheckHook(null)
        Session.setExternalUnlockListener(null)
        Session.setExternalMutationListener(null)
        Session.setForegroundResumeHook(null)
    }
    @AfterEach fun finish(){
        if(::app.isInitialized) edt { app.lockVault() }
        resetSession()
    }
    private fun coldTimeout(dir:Path,openMain:Boolean){
        resetSession()
        Session.update(data)
        Session.scheduleColdSessionAutoLock(1)
        if(openMain) controller(dir)
        val deadline=System.nanoTime()+4_000_000_000L
        while(Session.isUnlocked() && System.nanoTime()<deadline) Thread.sleep(40)
        edt {}
        assertFalse(Session.isUnlocked(),"cold autofill session still populated after deadline")
    }
    @Test fun coldTimeoutControl(@TempDir dir:Path)=coldTimeout(dir,false)
    @Test fun coldTimeoutAfterLockedControllerStarts(@TempDir dir:Path)=coldTimeout(dir,true)
    @Test fun externalSaveMustNotGuessDuplicate(@TempDir dir:Path){
        resetSession()
        val file=dir.resolve("fixture.kdbx").toFile()
        repo.saveToFile(file,data,creds)
        controller(dir)
        edt { app.selectVaultFile(file); app.unlockVault(creds.masterPassword) }
        val deadline=System.nanoTime()+20_000_000_000L
        var ready=false
        while(!ready && System.nanoTime()<deadline) {
            edt { ready=app.isUnlocked && !app.isBusy }
            if (!ready) Thread.sleep(25)
        }
        assertTrue(ready,"fixture unlock")
        edt { Session.submitAutoSave(Session.AutoSavePayload("demo","https://example.test",null,"demo","fixture-new")) }
        val reloaded=repo.loadFromFile(file,creds)
        assertTrue(data.entries.all { old -> reloaded.entries.any { it.uuid==old.uuid && it.password==old.password } },
            "an existing credential was changed without choosing between two matches")
    }
}
