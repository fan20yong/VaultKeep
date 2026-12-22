package com.vaultkeep.core

import com.vaultkeep.core.crypto.TotpEncryptedBackupCodec
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.merge.VaultMerger
import com.vaultkeep.core.model.*
import com.vaultkeep.core.sync.SyncConflictStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class VaultKeepPersistenceReviewTest {
    @Test fun conflictFilesMustNotContainReadableSecrets(@TempDir dir: Path) {
        val a = "synthetic-local-sensitive-marker"
        val b = "synthetic-remote-sensitive-marker"
        val empty = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U).createNewVault("Synthetic")
        val item = VaultEntry(groupUuid=empty.rootGroupUuid,title="mock",password="synthetic-base")
        val base = empty.copy(entries=listOf(item))
        val local = empty.copy(entries=listOf(item.copy(password=a)))
        val remote = empty.copy(entries=listOf(item.copy(password=b)))
        val conflicts = VaultMerger.mergeThreeWay(base,local,remote).detectedConflicts
        assertEquals(1,conflicts.size)
        val store = SyncConflictStore(dir.toFile())
        store.addConflicts(empty.rootGroupUuid,conflicts)
        val files = dir.toFile().walkTopDown().filter { it.isFile }.toList()
        val exposed = listOf(a,b).count { marker -> files.any { marker in it.readText() } }
        assertEquals(0,exposed,"number of readable mock passwords in conflict storage")
    }

    @Test fun totpBackupRoundTripsAndRefusesWrongPassphrase() {
        val input = """{"marker":"test-only-synthetic-data"}"""
        val key = "test-only-non-production-phrase"
        val encrypted = TotpEncryptedBackupCodec.encryptJson(input,key)
        assertFalse(encrypted.contains("test-only-synthetic-data"))
        assertEquals(input,TotpEncryptedBackupCodec.decryptToJson(encrypted,key))
        assertFails { TotpEncryptedBackupCodec.decryptToJson(encrypted,"different-test-only-phrase") }
    }
}
