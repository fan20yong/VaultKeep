package com.vaultkeep.core

import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.sync.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.*

class CredentialMigrationTest {
    private val codec = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val old = VaultCredentials("example-old")
    private val new = VaultCredentials("example-new", KeyFileGenerator.generateKeyFileXmlBytes(), "test.keyx")
    private val vault = codec.createNewVault("Test").let {
        it.copy(entries = listOf(VaultEntry(groupUuid = it.rootGroupUuid, title = "Synthetic", password = "example")))
    }
    private val original = codec.encodeToBytes(vault, old)
    private val rotated = codec.encodeToBytes(codec.decodeBytes(original, old), new)
    private val local = codec.decodeBytes(rotated, new)
    private class Provider(var bytes: ByteArray, var tag: String? = "\"v1-abc\"") : SyncProvider {
        override val providerName = "test"
        var attempts = 0
        var ignoreUpload = false
        override suspend fun testConnection() = Result.success("ok")
        override suspend fun download(): Result<RemoteVaultSnapshot?> = Result.success(RemoteVaultSnapshot(bytes, tag))
        override suspend fun upload(bytes: ByteArray, expectedEtag: String?): Result<String?> {
            attempts++
            if (expectedEtag == null || tag != expectedEtag) return Result.failure(IllegalStateException("SYNC_CONFLICT"))
            if (!ignoreUpload) this.bytes = bytes
            tag = "\"v2-new\""
            return Result.success(tag)
        }
    }

    @Test fun sameContentStillRekeysAndRepeatIsReadOnly() = runBlocking {
        val p = Provider(original)
        val plan = CredentialMigration.prepare(p, codec, old, new)
        assertTrue(plan.needsUpload)
        assertContentEquals(original, plan.original.bytes)
        assertContentEquals(rotated, plan.confirm(local, rotated) { true }.bytes)
        assertEquals(1, p.attempts)
        assertFails { codec.decodeBytes(p.bytes, old) }
        assertFails { codec.decodeBytes(p.bytes, new.copy(keyFileBytes = null, keyFileName = null)) }
        val repeat = CredentialMigration.prepare(p, codec, old, new)
        assertFalse(repeat.needsUpload)
        repeat.confirm(local, rotated) { true }
        assertEquals(1, p.attempts)
    }

    @Test fun badKeyWrongVaultChangesOrLockNeverUpload() = runBlocking {
        val p = Provider(original)
        assertFails { CredentialMigration.prepare(p, codec, null, new) }
        assertFails { CredentialMigration.prepare(p, codec, VaultCredentials("incorrect"), new) }
        val plan = CredentialMigration.prepare(p, codec, old, new)
        for (different in listOf(codec.createNewVault("Test"), local.copy(entries = emptyList()),
                local.copy(entries = local.entries.map { it.copy(password = "changed") }))) {
            assertFails { plan.confirm(different, rotated) { true } }
        }
        assertFails { plan.confirm(local, rotated) { false } }
        for (tag in listOf(null, "", "*", "W/\"abc\"", "\"a\", \"b\"")) {
            p.tag = tag
            assertFails { CredentialMigration.prepare(p, codec, old, new) }
        }
        assertEquals(0, p.attempts)
        assertContentEquals(original, p.bytes)
    }

    @Test fun neverRetryStaleVersionOrTrustUnverifiedSuccess() = runBlocking {
        val p = Provider(original)
        val plan = CredentialMigration.prepare(p, codec, old, new)
        p.tag = "\"v2-other\""
        assertFails { plan.confirm(local, rotated) { true } }
        assertEquals(1, p.attempts)
        p.ignoreUpload = true
        val retry = CredentialMigration.prepare(p, codec, old, new)
        assertFails { retry.confirm(local, rotated) { true } }
        assertEquals(2, p.attempts)
        assertContentEquals(original, p.bytes)
    }

    @Test fun followerNeverChangesTheServer() = runBlocking {
        val p = Provider(rotated)
        val wrongKey = new.copy(keyFileBytes = KeyFileGenerator.generateKeyFileXmlBytes())
        assertFails { CredentialMigration.prepare(p, codec, null, wrongKey) }
        val follow = CredentialMigration.prepare(p, codec, null, new)
        val otherEncryption = codec.encodeToBytes(local, new)
        assertContentEquals(rotated, follow.confirm(local, otherEncryption) { true }.bytes)
        assertEquals(0, p.attempts)
    }
}
