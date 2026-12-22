package com.vaultkeep.core

import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.crypto.*
import com.vaultkeep.core.importer.*
import com.vaultkeep.core.merge.VaultMerger
import com.vaultkeep.core.model.*
import com.vaultkeep.core.sync.*
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import kotlin.test.*

/** Synthetic files only. Test parameters are deliberately small and not production settings. */
class VaultKeep152DataReviewTest {
    private val repo=KdbxVaultRepository(1024UL*1024UL,2UL,1U)
    private val c=VaultCredentials("synthetic-only")
    private val t=1_700_000_000_000L
    private val empty=repo.createNewVault("Synthetic")
    private val root=empty.rootGroupUuid
    private val a=VaultEntry(groupUuid=root,title="Sample",username="alex",url="https://example.test",password="fixture",lastModifiedEpochMillis=t)
    private val b=a.copy(uuid=UUID.randomUUID().toString(),title="Other",username="blair")
    private val v=empty.copy(entries=listOf(a))
    private fun encode(x:VaultData)=repo.encodeToBytes(x,c)
    private fun roundTrip(x:VaultData)=repo.decodeBytes(encode(x),c)
    private fun changed(x:VaultEntry)=v.copy(entries=listOf(x))
    private val bin=empty.metadata.recycleBinUuid!!
    private fun group(s:String,parent:String=root)=VaultGroup(name=s,parentUuid=parent,lastModifiedEpochMillis=t)
    private fun merge(l:VaultData,r:VaultData)=VaultMerger.merge(l,r).mergedVault

    @Test fun nestedRecycleMustNotBeActive(){
        val child=group("Old",bin)
        val data=roundTrip(v.copy(groups=v.groups+child,entries=listOf(a.copy(groupUuid=child.uuid))))
        assertTrue(data.activeEntries().isEmpty(),"an entry below recycle bin was classified active")
        assertEquals(1,data.recycleBinEntries().size)
    }
    @Test fun directRecycleControl(){
        val data=roundTrip(changed(a.copy(groupUuid=bin)))
        assertTrue(data.activeEntries().isEmpty())
        assertEquals(1,data.recycleBinEntries().size)
    }
    @Test fun equalTimeMovesMustConvergeOrKeepBothDestinations(){
        val f=group("Folder")
        val l=v.copy(groups=v.groups+f,entries=listOf(a.copy(groupUuid=f.uuid)))
        val r=l.copy(entries=listOf(a.copy(groupUuid=bin)))
        val lr=VaultMerger.merge(l,r)
        val rl=VaultMerger.merge(r,l)
        val same=lr.mergedVault.entries.single().groupUuid==rl.mergedVault.entries.single().groupUuid
        val distinctSnapshots=lr.detectedConflicts.singleOrNull()?.let {it.localSnapshot!=it.remoteSnapshot} ?: false
        assertTrue(same || distinctSnapshots,"order decides active vs recycled and conflict snapshots cannot distinguish the two")
    }
    @Test fun tiedGroupRenameMustConverge(){
        val g=group("First")
        val l=v.copy(groups=v.groups+g)
        val r=v.copy(groups=v.groups+g.copy(name="Second"))
        assertTrue(merge(l,r).hasSameSemanticContentAs(merge(r,l)),"same timestamp group names disagree")
    }
    @Test fun independentFolderMovesMustKeepContentsReachable(){
        val x=group("X")
        val y=group("Y")
        val start=empty.copy(groups=empty.groups+listOf(x,y),entries=listOf(a.copy(groupUuid=x.uuid),b.copy(groupUuid=y.uuid)))
        val l=start.copy(groups=empty.groups+listOf(x.copy(parentUuid=y.uuid,lastModifiedEpochMillis=t+1000),y))
        val r=start.copy(groups=empty.groups+listOf(x,y.copy(parentUuid=x.uuid,lastModifiedEpochMillis=t+2000)))
        assertEquals(2,roundTrip(l).entries.size)
        assertEquals(2,roundTrip(r).entries.size)
        val out=runCatching { roundTrip(VaultMerger.mergeThreeWay(start,l,r).mergedVault) }.getOrElse { return }
        assertEquals(2,out.entries.size,"two valid input trees must not silently encode an empty tree")
    }
    @Test fun parentDeletionMustNotOrphanAnEditedChild(){
        val x=group("X")
        val y=group("Y",x.uuid)
        val l=v.copy(groups=v.groups+listOf(x,y),entries=listOf(a.copy(groupUuid=y.uuid,lastModifiedEpochMillis=t+2000)))
        val r=empty.copy(deletedObjects=listOf(DeletedObjectRecord(x.uuid,t+1000)))
        val out=merge(l,r)
        val read=runCatching { roundTrip(out) }.getOrElse { return }
        assertEquals(out.entries.size,read.entries.size,"entries in the merged model must survive writing")
    }
    @Test fun historyTieOrderIsStable(){
        val x=a.copy(password="test-a").toHistoryItem()
        val y=a.copy(password="test-b").toHistoryItem()
        val l=changed(a.copy(history=listOf(x)))
        val r=changed(a.copy(history=listOf(y)))
        assertTrue(merge(l,r).hasSameSemanticContentAs(merge(r,l)),"equivalent history sets diverge by input order")
    }
    @Test fun sameSecondDeletionSurvivesKdbxRoundTrip(){
        val l=roundTrip(changed(a.copy(lastModifiedEpochMillis=t+100)))
        val r=roundTrip(empty.copy(deletedObjects=listOf(DeletedObjectRecord(a.uuid,t+900))))
        val result=VaultMerger.merge(l,r)
        assertTrue(result.mergedVault.entries.isEmpty() || result.detectedConflicts.isNotEmpty(),"later deletion silently lost after round trip")
    }
    @Test fun laterDeletionControl(){
        val l=roundTrip(changed(a.copy(lastModifiedEpochMillis=t+100)))
        val r=roundTrip(empty.copy(deletedObjects=listOf(DeletedObjectRecord(a.uuid,t+1900))))
        assertTrue(merge(l,r).entries.isEmpty())
    }
    @Test fun independentOlderTimestampEditWithCommonBase(){
        val l=changed(a.copy(notes="offline",lastModifiedEpochMillis=t-60000))
        val result=VaultMerger.mergeThreeWay(v,l,v)
        assertEquals("offline",result.mergedVault.entries.single().notes,"only one side changed")
    }
    @Test fun differentFieldsMustProduceDifferentHistoryKeys(){
        val x=a.copy(title="a|b",username="c").toHistoryItem()
        val y=a.copy(title="a",username="b|c").toHistoryItem()
        assertNotEquals(VaultMerger.historyItemDigest(x),VaultMerger.historyItemDigest(y))
    }
    @Test fun csvNoteUpdateIsNotDiscarded(){
        val csv="name,url,username,password,note\nSample,https://example.test,alex,fixture,new-note"
        val result=BrowserCsvImporter.importText(csv,v)
        assertTrue(result.updatedVault.entries.any { "new-note" in it.notes },"note-only update silently skipped")
    }
    @Test fun csvAmbiguityDoesNotRewriteFirst(){
        val start=v.copy(entries=listOf(a,b.copy(username="alex",password="fixture-2")))
        val csv="name,url,username,password\nThird,https://example.test,alex,fixture-3"
        val result=BrowserCsvImporter.importText(csv,start)
        assertTrue(start.entries.all { prev -> result.updatedVault.entries.any { it.uuid==prev.uuid && it.password==prev.password } },"ambiguous row overwrote first account")
    }
    @Test fun csvPreservesQuotedFieldsControl(){
        val csv="name,url,username,password,note\nSample,https://example.test,alex,\" a,b \",\"line1\nline2\""
        val entry=BrowserCsvImporter.importText(csv,empty).updatedVault.entries.single()
        assertTrue(entry.password==" a,b " && entry.notes.contains("line2"))
    }
    @Test fun otpPlanAgreesWithCommitForRepeatedTarget(){
        val items=listOf("JBSWY3DPEHPK3PXP","GEZDGNBVGY3TQOJQ").map {ParsedTotpToken(a.title,a.username,TotpConfig(it))}
        val planned=TotpImporter.planImportPreview(items,v).count {it.disposition==TotpImportDisposition.ATTACH_TO_EXISTING}
        val written=TotpImporter.importTokensIntoVault(items,v)
        assertEquals(planned,written.attachedToExistingCount,"preview vs applied attachments")
    }
    @Test fun folderFirstCreateMustNotReplaceAnotherWriter(@TempDir dir:Path)=runTest {
        val p=LocalFolderSyncProvider(dir.toString())
        assertNull(p.download().getOrThrow())
        val newer=encode(changed(a.copy(notes="other writer")))
        dir.resolve("vault.kdbx").toFile().writeBytes(newer)
        val result=p.upload(encode(v),null)
        assertTrue(result.isFailure && newer.contentEquals(dir.resolve("vault.kdbx").toFile().readBytes()),"new file appeared after missing snapshot")
    }
    @Test fun folderDeletedAfterReadMustNotBeRecreatedSilently(@TempDir dir:Path)=runTest {
        val p=LocalFolderSyncProvider(dir.toString())
        val f=dir.resolve("vault.kdbx").toFile()
        f.writeBytes(encode(v))
        val tag=p.download().getOrThrow()!!.etag
        check(f.renameTo(dir.resolve("moved.kdbx").toFile()))
        assertTrue(p.upload(encode(v),tag).isFailure && !f.exists(),"target was moved after read")
    }
    @Test fun folderChangedAfterReadControl(@TempDir dir:Path)=runTest {
        val p=LocalFolderSyncProvider(dir.toString())
        val f=dir.resolve("vault.kdbx").toFile()
        f.writeBytes(encode(v))
        val tag=p.download().getOrThrow()!!.etag
        val newer=encode(empty)
        f.writeBytes(newer)
        assertTrue(p.upload(encode(v),tag).isFailure && newer.contentEquals(f.readBytes()))
    }
}
