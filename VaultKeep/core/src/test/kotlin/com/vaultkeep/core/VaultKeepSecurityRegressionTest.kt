package com.vaultkeep.core

import app.keemobile.kotpass.cryptography.EncryptedValue
import app.keemobile.kotpass.database.Credentials
import app.keemobile.kotpass.database.KeePassDatabase
import app.keemobile.kotpass.database.decode
import app.keemobile.kotpass.database.encode
import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.crypto.TotpConfig
import com.vaultkeep.core.importer.ParsedTotpToken
import com.vaultkeep.core.importer.TotpImporter
import com.vaultkeep.core.merge.VaultMerger
import com.vaultkeep.core.model.SyncConfig
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.sync.LocalFolderSyncProvider
import com.vaultkeep.core.sync.PrivatePairingBundle
import com.vaultkeep.core.sync.PrivatePairingCodec
import com.vaultkeep.core.sync.PrivateSyncClient
import com.vaultkeep.core.sync.SyncBaselineStore
import com.vaultkeep.core.sync.SyncConfigShareCodec
import com.vaultkeep.core.sync.SyncCoordinator
import com.vaultkeep.core.sync.SyncDirection
import com.vaultkeep.core.sync.SyncGate
import com.vaultkeep.core.sync.SyncGateDecision
import com.vaultkeep.core.sync.SyncGateState
import com.vaultkeep.core.sync.SyncIntent
import com.vaultkeep.core.sync.WebDavSyncProvider
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.time.Instant

/**
 * 覆盖安全审阅全部回归断言 + 安全门禁优先级 + 多设备加密配对码编解码。
 */
class VaultKeepSecurityRegressionTest {
    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val creds = VaultCredentials("temporary-test-fixture")
    private val vaultA = repo.createNewVault("A")
    private val vaultB = repo.createNewVault("B")

    @Test
    fun `1 existing key file is never overwritten`(@TempDir dir: Path) {
        val key = dir.resolve("existing.keyx").toFile()
        val original = KeyFileGenerator.generateAndSave(key)
        assertThrows(Exception::class.java) { KeyFileGenerator.generateAndSave(key) }
        assertTrue(original.contentEquals(key.readBytes()), "Existing key file must never be overwritten")

        val (unique1, _) = KeyFileGenerator.generateUniqueKeyFile(dir.toFile(), "vk")
        val (unique2, _) = KeyFileGenerator.generateUniqueKeyFile(dir.toFile(), "vk")
        assertTrue(unique1.exists() && unique2.exists() && unique1 != unique2)
    }

    @Test
    fun `2 unrelated vault cannot silently replace or merge`(@TempDir dir: Path) = runTest {
        val local = dir.resolve("a.kdbx").toFile()
        val remote = dir.resolve("b.kdbx").toFile()
        val a1 = vaultA.copy(entries = listOf(VaultEntry(groupUuid = vaultA.rootGroupUuid, title = "entry-A")))
        val b1 = vaultB.copy(entries = listOf(VaultEntry(groupUuid = vaultB.groups[1].uuid, title = "entry-B")))
        val beforeLocal = repo.saveToFile(local, a1, creds)
        val beforeRemote = repo.saveToFile(remote, b1, creds)

        val manager = RollingBackupManager(dir.resolve("snapshots").toFile())
        val result = SyncCoordinator(repo, manager).sync(
            local, a1, creds, LocalFolderSyncProvider(dir.toString(), remote.name)
        )
        assertFalse(result.success, "Unrelated vaults must never merge silently")
        assertTrue(beforeLocal.contentEquals(local.readBytes()))
        assertTrue(beforeRemote.contentEquals(remote.readBytes()))
    }

    @Test
    fun `3 verified restore rejects wrong vault or password and keeps original intact`(@TempDir dir: Path) {
        val current = dir.resolve("live.kdbx").toFile()
        val wrongBackup = dir.resolve("other.kdbx").toFile()
        val manager = RollingBackupManager(dir.resolve("snapshots").toFile())
        val original = repo.saveToFile(current, vaultA, creds)
        repo.saveToFile(wrongBackup, vaultB, VaultCredentials("another-password"))

        assertThrows(Exception::class.java) {
            manager.restoreSnapshotVerified(wrongBackup, current) { bytes ->
                val decoded = repo.decodeBytes(bytes, creds)
                require(decoded.rootGroupUuid == vaultA.rootGroupUuid)
                decoded
            }
        }
        assertTrue(original.contentEquals(current.readBytes()), "Live vault must remain untouched when restore validation fails")
    }

    @Test
    fun `4 equal timestamp merges are commutative and preserve loser in history`() {
        val one = VaultEntry(groupUuid = vaultA.rootGroupUuid, title = "one", lastModifiedEpochMillis = 5000L)
        val left = vaultA.copy(entries = listOf(one))
        val right = vaultA.copy(entries = listOf(one.copy(title = "two")))
        val ab = VaultMerger.merge(left, right).mergedVault
        val ba = VaultMerger.merge(right, left).mergedVault

        assertEquals(ab.entries.single().title, ba.entries.single().title)
        assertEquals(1, ab.entries.single().history.size)
        assertEquals(1, ba.entries.single().history.size)
    }

    @Test
    fun `5 history deduplication retains different notes at same timestamp`() {
        val e = VaultEntry(groupUuid = vaultA.rootGroupUuid, title = "test", lastModifiedEpochMillis = 6000L)
        val left = vaultA.copy(entries = listOf(e.copy(history = listOf(e.copy(notes = "alpha").toHistoryItem()))))
        val right = vaultA.copy(entries = listOf(e.copy(history = listOf(e.copy(notes = "beta").toHistoryItem()))))
        val merged = VaultMerger.merge(left, right).mergedVault
        assertEquals(setOf("alpha", "beta"), merged.entries.single().history.map { it.notes }.toSet())
    }

    @Test
    fun `6 lossless KDBX round-trip retains Kotpass expiry flag and emits KDBX 4_1 header`() {
        val c = Credentials.from(EncryptedValue.fromString(creds.masterPassword))
        val record = VaultEntry(groupUuid = vaultA.rootGroupUuid, title = "expiry")
        val raw = repo.encodeToBytes(vaultA.copy(entries = listOf(record)), creds)

        // 验证 KDBX 4.1 文件头（little-endian minor=1, major=4 -> 01 00 04 00）
        assertEquals(listOf(1, 0, 4, 0), raw.slice(8..11).map { it.toInt() and 255 })

        val model = KeePassDatabase.decode(raw.inputStream(), c) as KeePassDatabase.Ver4x
        val root = model.content.group
        val old = root.entries.single()
        val updated = old.copy(times = old.times!!.copy(expires = true, expiryTime = Instant.ofEpochSecond(2_000_000_000L)))
        val external = model.copy(content = model.content.copy(group = root.copy(entries = listOf(updated))))
        val out = ByteArrayOutputStream()
        external.encode(out)

        val saved = repo.encodeToBytes(repo.decodeBytes(out.toByteArray(), creds), creds)
        val reopened = KeePassDatabase.decode(saved.inputStream(), c)
        assertTrue(reopened.content.group.entries.single().times!!.expires, "Expiration flag must be preserved")
    }

    @Test
    fun `7 idle sync does not rewrite local or remote vault and creates zero snapshots`(@TempDir dir: Path) = runTest {
        val local = dir.resolve("local.kdbx").toFile()
        val remote = dir.resolve("remote.kdbx").toFile()
        val vault = vaultA.copy(entries = listOf(VaultEntry(groupUuid = vaultA.rootGroupUuid, title = "test")))
        val before = repo.saveToFile(local, vault, creds)
        remote.writeBytes(before)

        val manager = RollingBackupManager(dir.resolve("history").toFile())
        val result = SyncCoordinator(repo, manager).sync(
            local, repo.loadFromFile(local, creds), creds, LocalFolderSyncProvider(dir.toString(), remote.name)
        )
        assertTrue(result.success)
        assertTrue(before.contentEquals(local.readBytes()))
        assertTrue(before.contentEquals(remote.readBytes()))
        assertEquals(0, manager.listSnapshots().size)
    }

    @Test
    fun `8 sync gate prioritizes revoked and stale session over off switch`() {
        val revokedEvenWhenOff = SyncGateState(
            syncEnabled = false,
            autoUpload = false,
            autoPull = false,
            configured = true,
            sameSessionGeneration = true,
            unlocked = true,
            revoked = true
        )
        assertEquals(SyncGateDecision.REVOKED, SyncGate.evaluate(revokedEvenWhenOff, SyncDirection.PUSH, SyncIntent.MANUAL))

        val stale = revokedEvenWhenOff.copy(revoked = false, sameSessionGeneration = false)
        assertEquals(SyncGateDecision.STALE_SESSION, SyncGate.evaluate(stale, SyncDirection.PULL, SyncIntent.AUTOMATIC))

        val manualOnly = revokedEvenWhenOff.copy(revoked = false, syncEnabled = true, autoUpload = false, autoPull = true)
        assertEquals(SyncGateDecision.MANUAL_ONLY, SyncGate.evaluate(manualOnly, SyncDirection.PUSH, SyncIntent.AUTOMATIC))
        assertEquals(SyncGateDecision.ALLOW, SyncGate.evaluate(manualOnly, SyncDirection.PUSH, SyncIntent.MANUAL))
        assertEquals(SyncGateDecision.ALLOW, SyncGate.evaluate(manualOnly, SyncDirection.PULL, SyncIntent.AUTOMATIC))
    }

    @Test
    fun `9 sync config share codec encrypts and decrypts config without transferring passwords`() {
        val cfg = SyncConfig(
            mode = SyncMode.SELF_HOSTED_SERVER,
            webDavUrl = "https://198.51.100.10:18443/v_randompath",
            webDavUsername = "vk_user",
            webDavPassword = "SuperStrongTransportPass!99",
            remoteFileName = "vault.kdbx",
            tlsCertSha256Pin = "A".repeat(64)
        )
        val pin = SyncConfigShareCodec.generatePin()
        val encoded = SyncConfigShareCodec.encode(cfg, pin)
        assertTrue(encoded.startsWith("vaultkeep-sync://v2/"))
        assertFalse(encoded.contains("SuperStrongTransportPass"))

        val decoded = SyncConfigShareCodec.decode(encoded, pin)
        assertEquals(cfg.copy(webDavPassword = "", syncEnabled = false), decoded)

        assertThrows(Exception::class.java) {
            SyncConfigShareCodec.decode(encoded, "000000")
        }
    }

    @Test
    fun `10 private pairing bundle round-trip preserves url cert pin invite code and vault id`() {
        val b = PrivatePairingBundle(
            baseUrl = "https://198.51.100.10:18443",
            tlsCertSha256Pin = "B".repeat(64),
            inviteCode = "VKI-1234567890ABCDEF",
            vaultId = "vault_main",
            expiresAt = 1_800_000_000_000L
        )
        val encoded = PrivatePairingCodec.encode(b)
        assertTrue(encoded.startsWith("vaultkeep-pair://v1/"))
        assertEquals(b, PrivatePairingCodec.decode(encoded))
    }

    @Test
    fun `11 persisted sync baseline store preserves common ancestor and pending upload count across restarts`(@TempDir tempDir: Path) {
        val store = SyncBaselineStore(tempDir.resolve("baselines").toFile())
        val v1 = repo.createNewVault("Main")
        val entry = VaultEntry(groupUuid = v1.rootGroupUuid, title = "Mail", notes = "v1")
        val confirmed = v1.copy(entries = listOf(entry))
        val confirmedBytes = repo.encodeToBytes(confirmed, creds)

        val meta1 = store.saveConfirmedBaseline(confirmed.rootGroupUuid, confirmedBytes, "etag-1", confirmedRevision = 1L)
        assertEquals(0, meta1.pendingMutationCount)

        // 模拟离线编辑 2 次并重启（新建 store 实例）
        store.recordLocalMutation(confirmed.rootGroupUuid)
        store.recordLocalMutation(confirmed.rootGroupUuid)
        val reloadedStore = SyncBaselineStore(tempDir.resolve("baselines").toFile())
        val (loadedBase, metaAfterRestart) = reloadedStore.loadBaselineVault(confirmed.rootGroupUuid, creds, repo)
        assertEquals("etag-1", metaAfterRestart.confirmedEtag)
        assertEquals(2, metaAfterRestart.pendingMutationCount)
        assertEquals("v1", loadedBase?.entries?.single()?.notes)
    }

    @Test
    fun `12 private sync client enforces HTTPS on public hosts and rejects malformed TLS pin`() {
        // 公网明文 http:// 必须拒绝
        assertThrows(IllegalArgumentException::class.java) {
            PrivateSyncClient.validatePrivateServerUrl("http://198.51.100.10:18443")
        }
        // 本机回环测试允许 http://，公网 https:// 允许
        assertEquals("http://127.0.0.1:18443", PrivateSyncClient.validatePrivateServerUrl("http://127.0.0.1:18443/"))
        assertEquals("https://198.51.100.10:18443", PrivateSyncClient.validatePrivateServerUrl("https://198.51.100.10:18443/"))

        // 畸形指纹必须立即阻断，绝不能静默跳过校验
        assertThrows(IllegalArgumentException::class.java) {
            WebDavSyncProvider.buildClient(tlsCertSha256Pin = "NOT-A-VALID-64-HEX-PIN")
        }
    }

    @Test
    fun `13 TOTP importer refuses ambiguous title-only attach when account name is blank`() {
        val vault = repo.createNewVault("T")
        val existing = VaultEntry(groupUuid = vault.rootGroupUuid, title = "GitHub Work", username = "bob@corp.com", password = "P1")
        val vWithEntry = vault.copy(entries = listOf(existing))

        // 仅有标题片段且账号名为空 -> 绝不能错绑到 GitHub Work，应新建独立 2FA 条目
        val token = ParsedTotpToken(
            title = "GitHub",
            accountName = "",
            config = TotpConfig(secretBase32 = "JBSWY3DPEHPK3PXP", issuer = "GitHub")
        )
        val res = TotpImporter.importTokensIntoVault(listOf(token), vWithEntry, attachToMatchingEntries = true)
        assertEquals(0, res.attachedToExistingCount)
        assertEquals(1, res.addedNewCount)
        assertEquals(null, res.updatedVault.entries.first { it.uuid == existing.uuid }.totpUri)
    }
}
