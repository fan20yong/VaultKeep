package com.vaultkeep.core

import com.vaultkeep.core.backup.*
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.model.*
import com.vaultkeep.core.sync.*
import kotlinx.coroutines.test.runTest
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

/** No real HTTP calls: interceptor returns local responses without calling proceed(). */
class VaultKeep152RecoveryReviewTest {
    private val repo=KdbxVaultRepository(1024UL*1024UL,2UL,1U)
    private val creds=VaultCredentials("synthetic-only")
    private val empty=repo.createNewVault("Synthetic")
    private val id=empty.rootGroupUuid
    private val bytes=repo.encodeToBytes(empty,creds)
    private val keyA=com.vaultkeep.core.crypto.KeyFileGenerator.generateKeyFileXmlBytes()
    private val keyB=com.vaultkeep.core.crypto.KeyFileGenerator.generateKeyFileXmlBytes()

    private fun checkKey(dir:Path, selected:ByteArray, shouldMatch:Boolean){
        val file=dir.resolve("demo.kdbx").toFile()
        val key=dir.resolve("temporary.key").toFile()
        val unlocked=VaultCredentials("synthetic-only",keyA.copyOf(),"temporary.key")
        repo.saveToFile(file,empty,VaultCredentials("synthetic-only",keyA.copyOf(),"temporary.key"))
        assertEquals(id,repo.loadFromFile(file,unlocked).rootGroupUuid)
        key.writeBytes(selected)
        val current=VaultCredentials("synthetic-only",key.readBytes(),"temporary.key")
        assertEquals(shouldMatch,runCatching {repo.loadFromFile(file,current)}.isSuccess,"control reopen")
        val report=VaultRecoveryInspector.inspectVaultAndBackups(file,key,emptyList(),unlocked,id,repo)
        assertTrue(report.liveVaultHealthy,"session credential should still open the original")
        assertEquals(shouldMatch,report.keyFileMatched,"on-disk key vs cached session")
    }
    @Test fun binaryKeyRepeatedUseDoesNotChangeInput(){
        val original=ByteArray(32){(it+11).toByte()}
        val supplied=original.copyOf()
        val binary=VaultCredentials("synthetic-only",supplied,"fixture.key")
        val first=repo.encodeToBytes(empty,binary)
        assertTrue(supplied.contentEquals(original),"first encode altered caller-owned binary key material")
        assertEquals(id,repo.decodeBytes(first,binary).rootGroupUuid)
        assertTrue(supplied.contentEquals(original),"decode altered caller-owned binary key material")
    }
    @Test fun binaryKeyReopenFromIndependentCopy(){
        val raw=ByteArray(32){(it+11).toByte()}
        val first=repo.encodeToBytes(empty,VaultCredentials("synthetic-only",raw.copyOf(),"fixture.key"))
        val reopened=repo.decodeBytes(first,VaultCredentials("synthetic-only",raw.copyOf(),"fixture.key"))
        assertEquals(id,reopened.rootGroupUuid)
    }
    @Test fun binaryKeyUnlockEditSaveAndReopen(){
        val raw=ByteArray(32){(it+11).toByte()}
        fun fixture()=VaultCredentials("synthetic-only",raw.copyOf(),"fixture.key")
        val old=repo.encodeToBytes(empty,fixture())
        val session=fixture()
        val read=repo.decodeBytes(old,session)
        val edited=read.copy(entries=listOf(VaultEntry(groupUuid=id,title="fixture")))
        val after=repo.encodeToBytes(edited,session)
        val result=runCatching {repo.decodeBytes(after,fixture())}
        assertTrue(result.isSuccess,"cannot reopen the second save with original key material")
        assertEquals(1,result.getOrThrow().entries.size)
    }
    @Test fun sameKeyControl(@TempDir dir:Path)=checkKey(dir,keyA,true)
    @Test fun auditRejectsReplacedKeyFile(@TempDir dir:Path)=checkKey(dir,keyB,false)
    @Test fun selectedEmptyKeyIsNotNoKey(){
        val selected=VaultCredentials("synthetic-only",byteArrayOf(),"empty.key")
        val attempt=runCatching { repo.encodeToBytes(empty,selected) }.getOrNull() ?: return
        assertTrue(runCatching {repo.decodeBytes(attempt,creds)}.isFailure,
            "selected empty key was accepted as password-only")
    }

    private class Dav(val statuses:List<Int>){
        val calls=mutableListOf<Request>()
        private val client=OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request()
            val status=statuses.getOrElse(calls.size){500}
            calls+=req
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status)
                .message("fake response").body("".toResponseBody()).build()
        }.build()
        val provider=WebDavSyncProvider("https://storage.example.invalid/folder","","",client=client)
    }
    @Test fun webDavPreconditionFailureControl()=runTest {
        val dav=Dav(listOf(412,201))
        assertTrue(dav.provider.upload(bytes,"\"v1\"").isFailure)
        assertEquals(1,dav.calls.size)
    }
    @Test fun webDavUnsupportedConditionMustStop()=runTest {
        val dav=Dav(listOf(501,201))
        val result=dav.provider.upload(bytes,"\"v1\"")
        assertTrue(result.isFailure && dav.calls.all{it.header("If-Match")!=null},
            "PUT conditions: "+dav.calls.map{it.header("If-Match")})
    }
    @Test fun webDavInitialWriteIsConditional()=runTest {
        val dav=Dav(listOf(201))
        val result=dav.provider.upload(bytes,null)
        assertTrue(result.isFailure || dav.calls.single().header("If-None-Match")=="*",
            "no create precondition sent")
    }
    @Test fun missingBaselineMetadataMustNotAuthorizeAnotherBinding(@TempDir dir:Path){
        val s=SyncBaselineStore(dir.toFile())
        s.saveConfirmedBaseline(id,bytes,"v1",0L,"A")
        val meta=dir.toFile().listFiles()!!.single {it.name.endsWith(".meta.json")}
        check(meta.renameTo(dir.resolve("saved-meta").toFile()))
        val restored=SyncBaselineStore(dir.toFile()).loadBaselineVault(id,creds,repo,"B").first
        assertTrue(restored==null,"missing binding metadata restored a baseline to a different target")
    }
    @Test fun expiredTimestampDoesNotReappearAfterExplicitClear(){
        val row=VaultEntry(groupUuid=id,title="example",expires=true,expiryEpochMillis=1700000000000)
        val loaded=repo.decodeBytes(repo.encodeToBytes(empty.copy(entries=listOf(row)),creds),creds)
        val cleared=loaded.copy(entries=listOf(loaded.entries.single().copy(expires=false,expiryEpochMillis=null)))
        val after=repo.decodeBytes(repo.encodeToBytes(cleared,creds),creds)
        assertTrue(cleared.hasSameSemanticContentAs(after),"explicitly cleared expiry changed after save")
    }
    @Test fun snapshotRestoreWrongRootControl(@TempDir dir:Path){
        val live=dir.resolve("live.kdbx").toFile()
        val snapshot=dir.resolve("snapshot.kdbx").toFile()
        live.writeBytes(bytes)
        repo.saveToFile(snapshot,repo.createNewVault("Unrelated"),creds)
        assertFails { RollingBackupManager(dir.resolve("history").toFile()).restoreSnapshotVerified(snapshot,live) {
            require(repo.decodeBytes(it,creds).rootGroupUuid==id)
        } }
        assertTrue(live.readBytes().contentEquals(bytes))
    }
}
