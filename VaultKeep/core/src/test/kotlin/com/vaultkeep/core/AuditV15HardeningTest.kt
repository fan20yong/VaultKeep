package com.vaultkeep.core

import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.bridge.LocalBrowserBridgeServer
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.merge.VaultMerger
import com.vaultkeep.core.model.SyncConfig
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.sync.LanSyncProvider
import com.vaultkeep.core.sync.LanSyncServer
import com.vaultkeep.core.sync.RemoteVaultSnapshot
import com.vaultkeep.core.sync.SyncBaselineStore
import com.vaultkeep.core.sync.SyncConflictStore
import com.vaultkeep.core.sync.SyncCoordinator
import com.vaultkeep.core.sync.SyncProvider
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertNotNull
import java.io.File
import java.nio.file.Path

/**
 * 覆盖复审 v1.5 全部核心验收项：
 * 1. 冲突收件箱 AES-256-GCM 认证加密（密码/备注/OTP 零明文落盘）+ 指针 KDBX 历史还原 + 旧明文可中断幂等迁移；
 * 2. SyncBaselineStore.commitSyncResult 在上传期并发新保存时精确落盘服务端已确认密文并保留待上传计数；
 * 3. 基线文件 SHA-256 篡改拦截与切换远端服务器绑定隔离；
 * 4. 局域网直连接收端失败拒绝时必须向发送端返回失败；
 * 5. 浏览器桥接默认精确主机匹配（拒绝父子域跨站）+ 显式 associated_domains 授权。
 */
class AuditV15HardeningTest {

    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val creds = VaultCredentials("Master#AuditV15!")
    private val wrongCreds = VaultCredentials("Wrong#AuditV15!")

    @Test
    fun `1 encrypted conflict store hides password notes otp and supports crash-safe idempotent legacy migration`(@TempDir dir: Path) {
        val localSecret = "synthetic-local-pass-v15"
        val remoteSecret = "synthetic-remote-pass-v15"
        val localNote = "synthetic-local-note-v15"
        val remoteOtp = "otpauth://totp/Bank:alice?secret=JBSWY3DPEHPK3PXP"

        val base = repo.createNewVault("ConflictTest")
        val item = VaultEntry(
            groupUuid = base.rootGroupUuid,
            title = "Bank",
            username = "alice",
            password = "base-password",
            notes = "base-note",
            lastModifiedEpochMillis = 1_700_000_000_000L
        )
        val baseVault = base.copy(entries = listOf(item))
        val localVault = base.copy(
            entries = listOf(item.copy(password = localSecret, notes = localNote, lastModifiedEpochMillis = 1_700_000_010_000L))
        )
        val remoteVault = base.copy(
            entries = listOf(
                item.copy(
                    password = remoteSecret,
                    customFields = mapOf("otp" to remoteOtp),
                    lastModifiedEpochMillis = 1_700_000_020_000L
                )
            )
        )
        val mergeOutcome = VaultMerger.mergeThreeWay(baseVault, localVault, remoteVault)
        assertEquals(1, mergeOutcome.detectedConflicts.size)

        // (a) 加密存储模式下，磁盘任何文件绝不含明文密码/备注/OTP，且重启后用正确凭据可完整恢复、错误凭据不可解
        val encDir = dir.resolve("enc_conflicts").toFile()
        val encStore = SyncConflictStore(encDir)
        encStore.addConflicts(base.rootGroupUuid, mergeOutcome.detectedConflicts, creds)

        val allMarkers = listOf(localSecret, remoteSecret, localNote, remoteOtp, "JBSWY3DPEHPK3PXP")
        val encFiles = encDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue(encFiles.isNotEmpty())
        for (marker in allMarkers) {
            assertFalse(encFiles.any { marker in it.readText(Charsets.ISO_8859_1) }, "Leaked marker $marker")
        }

        val reloaded = SyncConflictStore(encDir).load(base.rootGroupUuid, vault = mergeOutcome.mergedVault, credentials = creds)
        assertEquals(1, reloaded.size)
        assertEquals(localSecret, reloaded.single().localSnapshot.password)
        assertEquals(remoteSecret, reloaded.single().remoteSnapshot.password)
        assertEquals(remoteOtp, reloaded.single().remoteSnapshot.customFields["otp"])

        val wrongLoad = SyncConflictStore(encDir).load(base.rootGroupUuid, vault = null, credentials = wrongCreds)
        assertTrue(wrongLoad.isEmpty(), "Wrong credentials must never decrypt encrypted conflict records")

        val id = base.rootGroupUuid
        val rotated = VaultCredentials("rotated-secret-for-testing")
        val aborted = runCatching {
            encStore.withRotatedCredentials(id, id, creds, rotated) { error("synthetic write failure") }
        }
        assertEquals("synthetic write failure", aborted.exceptionOrNull()?.message)
        assertEquals(reloaded, encStore.load(id, credentials = creds))
        encStore.withRotatedCredentials(id, id, creds, rotated) { }
        assertEquals(reloaded, encStore.load(id, credentials = rotated))
        assertTrue(encStore.load(id, credentials = creds).isEmpty())

        // (b) 指针模式（无凭据落盘）结合已解锁 KDBX 历史无损还原双端快照
        val ptrDir = dir.resolve("ptr_conflicts").toFile()
        val ptrStore = SyncConflictStore(ptrDir)
        ptrStore.addConflicts(base.rootGroupUuid, mergeOutcome.detectedConflicts)
        for (marker in allMarkers) {
            assertFalse(ptrDir.walkTopDown().filter { it.isFile }.any { marker in it.readText() }, "Pointer leaked $marker")
        }
        val hydrated = SyncConflictStore(ptrDir).load(base.rootGroupUuid, vault = mergeOutcome.mergedVault)
        assertEquals(1, hydrated.size)
        assertEquals(localSecret, hydrated.single().localSnapshot.password)
        assertEquals(remoteSecret, hydrated.single().remoteSnapshot.password)

        // (c) 旧版明文 *.conflicts.json 可中断、可重试、幂等无重复迁移
        val migDir = dir.resolve("legacy_mig").toFile().apply { mkdirs() }
        val legacyFile = File(migDir, "${base.rootGroupUuid}.conflicts.json")
        legacyFile.writeText(Json.encodeToString(mergeOutcome.detectedConflicts), Charsets.UTF_8)

        val migStore = SyncConflictStore(migDir)
        val interrupted = migStore.migrateLegacyPlaintextIfNeeded(
            base.rootGroupUuid,
            creds,
            failBeforeCleanupForTest = true
        )
        assertFalse(interrupted.legacyFileCleaned)
        assertTrue(legacyFile.exists(), "Interrupted migration must retain original legacy file until verified cleanup")

        val retryRes = migStore.migrateLegacyPlaintextIfNeeded(base.rootGroupUuid, creds)
        assertTrue(retryRes.legacyFileCleaned)
        assertFalse(legacyFile.exists(), "Verified migration must securely delete legacy plaintext file")
        val afterMig = migStore.load(base.rootGroupUuid, vault = mergeOutcome.mergedVault, credentials = creds)
        assertEquals(1, afterMig.size, "Idempotent retry must not create duplicate conflicts")
        assertEquals(localSecret, afterMig.single().localSnapshot.password)
        for (marker in allMarkers) {
            assertFalse(migDir.walkTopDown().filter { it.isFile }.any { marker in it.readText(Charsets.ISO_8859_1) })
        }
    }

    @Test
    fun `2 commitSyncResult records exact uploaded bytes during concurrent save and enforces baseline SHA and binding isolation`(@TempDir dir: Path) = runTest {
        val empty = repo.createNewVault("BaselineAudit")
        val row = VaultEntry(
            groupUuid = empty.rootGroupUuid,
            title = "item",
            notes = "original",
            lastModifiedEpochMillis = 1_700_000_000_000L
        )
        val original = empty.copy(entries = listOf(row))
        fun rev(n: Int) = empty.copy(
            entries = listOf(row.copy(notes = "revision-$n", lastModifiedEpochMillis = row.lastModifiedEpochMillis + n * 60_000L))
        )

        val local = dir.resolve("local.kdbx").toFile()
        val storeDir = dir.resolve("baseline").toFile()
        val store = SyncBaselineStore(storeDir)
        val bindingA = SyncBaselineStore.bindingKeyFor(
            SyncConfig(mode = SyncMode.PRIVATE_SYNC_V1, privateSyncUrl = "https://a.example:18443", privateSyncVaultId = "vA")
        )
        val bindingB = SyncBaselineStore.bindingKeyFor(
            SyncConfig(mode = SyncMode.PRIVATE_SYNC_V1, privateSyncUrl = "https://b.example:18443", privateSyncVaultId = "vB")
        )

        store.saveConfirmedBaseline(empty.rootGroupUuid, repo.encodeToBytes(original, creds), "v1", 0L, bindingA)
        repo.saveToFile(local, rev(1), creds)
        val startRev = store.recordLocalMutation(empty.rootGroupUuid).localRevision

        var acceptedNote = ""
        val provider = object : SyncProvider {
            override val providerName = "memory"
            override suspend fun testConnection() = Result.success("OK")
            override suspend fun download() = Result.success(RemoteVaultSnapshot(repo.encodeToBytes(original, creds), "v1"))
            override suspend fun upload(bytes: ByteArray, expectedEtag: String?): Result<String?> {
                acceptedNote = repo.decodeBytes(bytes, creds).entries.single().notes
                // 上传途中用户保存第 2 版
                repo.saveToFile(local, rev(2), creds)
                store.recordLocalMutation(empty.rootGroupUuid)
                return Result.success("v2")
            }
        }

        val coordinator = SyncCoordinator(repo, RollingBackupManager(dir.resolve("snaps").toFile()))
        val res = coordinator.sync(local, rev(1), creds, provider, baseVault = original)
        assertTrue(res.success)
        assertFalse(res.convergedWithRemote)
        assertTrue(res.localChangedDuringUpload)
        assertEquals("revision-1", acceptedNote)
        assertEquals("revision-2", repo.loadFromFile(local, creds).entries.single().notes)

        // 使用控制器同款实际提交方法 commitSyncResult 持久化基线
        val committedMeta = assertNotNull(store.commitSyncResult(empty.rootGroupUuid, res, startRev, bindingA))
        assertEquals(1, committedMeta.pendingMutationCount)

        // 重启后读回基线：必须是服务端实际接收的 revision-1，而非已被改写的本地 revision-2
        val restartedStore = SyncBaselineStore(storeDir)
        val (loadedA, metaA) = restartedStore.loadBaselineVault(empty.rootGroupUuid, creds, repo, expectedBindingKey = bindingA)
        assertEquals("revision-1", assertNotNull(loadedA).entries.single().notes)
        assertEquals(1, metaA.pendingMutationCount)

        // 切换远端服务器 B -> 绝不能复用服务器 A 的基线
        val (loadedB, _) = restartedStore.loadBaselineVault(empty.rootGroupUuid, creds, repo, expectedBindingKey = bindingB)
        assertNull(loadedB, "Baseline from server A must not be reused for server B")

        // 篡改基线文件字节 -> SHA-256 校验拦截并返回 null
        val baselineFile = File(storeDir, "${empty.rootGroupUuid}.baseline.kdbx")
        val tampered = baselineFile.readBytes().apply { this[size - 1] = (this[size - 1].toInt() xor 0xFF).toByte() }
        baselineFile.writeBytes(tampered)
        val (tamperedLoad, _) = restartedStore.loadBaselineVault(empty.rootGroupUuid, creds, repo, expectedBindingKey = bindingA)
        assertNull(tamperedLoad, "Tampered baseline file must fail SHA-256 check")
    }

    @Test
    fun `3 lan sync propagates receiver rejection and browser bridge enforces exact host matching`(@TempDir dir: Path) = runTest {
        val vault = repo.createNewVault("LanErr")
        val raw = repo.encodeToBytes(vault, creds)
        val pairingKey = com.vaultkeep.core.sync.LanTransportCrypto.generatePairingCode()
        val server = LanSyncServer(
            port = 0,
            pairingCode = pairingKey,
            onProvideVaultBytes = { raw },
            onReceiveMergedVaultBytes = { throw IllegalStateException("接收端已锁定") }
        )
        val port = server.start()
        try {
            val client = LanSyncProvider("127.0.0.1", port, pairingKey)
            // 1. 远端已存在库时，不带 If-Match（仅带 If-None-Match: *）必须触发 412 阻止首次创建盲覆写（C02）
            val blindCreateRes = client.upload(raw, expectedEtag = null)
            assertTrue(blindCreateRes.isFailure, "Blind create over existing LAN vault must fail with 412")
            assertTrue(blindCreateRes.exceptionOrNull()?.message?.contains("412") == true)

            // 2. 携带正确版本摘要时，接收端业务拒收（如已锁定）必须向发送方如实返回 409 失败
            val currentSha = com.vaultkeep.core.sync.LanTransportCrypto.sha256Hex(raw)
            val uploadRes = client.upload(raw, expectedEtag = currentSha)
            assertTrue(uploadRes.isFailure, "Receiver rejection must return failure to LAN sender")
            assertTrue(uploadRes.exceptionOrNull()?.message?.contains("409") == true)
        } finally {
            server.stop()
        }

        // 精确站点匹配：阻止多租户/子域双向越权，仅放行 www 规范化及显式授权 associated_domains
        assertTrue(LocalBrowserBridgeServer.hostMatches("https://github.com/login", "https://www.github.com/settings"))
        assertFalse(LocalBrowserBridgeServer.hostMatches("https://github.io", "https://evil.github.io/login"))
        assertFalse(LocalBrowserBridgeServer.hostMatches("https://admin.corp.com", "https://corp.com/login"))
        assertTrue(
            LocalBrowserBridgeServer.hostMatches(
                entryUrl = "https://auth.example.com",
                pageUrl = "https://portal.example.com/login",
                associatedDomains = "portal.example.com, billing.example.com"
            )
        )
    }

    @Test
    fun `4 conflict inbox preserves 49 50 51 plus items across interrupted migration and persists local disk conflict labels`(@TempDir dir: Path) = runTest {
        val base = repo.createNewVault("Boundary")
        val id = base.rootGroupUuid
        fun mkConflict(idx: Int): com.vaultkeep.core.model.VaultConflictRecord {
            val e = VaultEntry(groupUuid = id, title = "acc-$idx", notes = "v1-$idx")
            return com.vaultkeep.core.model.VaultConflictRecord(
                entryUuid = e.uuid,
                title = e.title,
                localSnapshot = e.toHistoryItem(),
                remoteSnapshot = e.copy(notes = "v2-$idx").toHistoryItem(),
                detectedAtEpochMillis = 1_700_000_000_000L + idx * 1000L
            )
        }

        // 覆盖 49、50、51+ 条跨中断迁移重启，不丢失任何一条待办
        val storeDir = dir.resolve("inbox51").toFile()
        val store = SyncConflictStore(storeDir)
        store.addConflicts(id, (1..49).map { mkConflict(it) }, creds)
        assertEquals(49, SyncConflictStore(storeDir).load(id, credentials = creds).size)
        store.addConflicts(id, listOf(mkConflict(50)), creds)
        assertEquals(50, SyncConflictStore(storeDir).load(id, credentials = creds).size)

        val legacyFile = File(storeDir, "$id.conflicts.json")
        val legacyExtra = listOf(mkConflict(51), mkConflict(52))
        legacyFile.writeText(Json.encodeToString(legacyExtra), Charsets.UTF_8)

        val interrupted = store.migrateLegacyPlaintextIfNeeded(id, creds, failBeforeCleanupForTest = true)
        assertFalse(interrupted.legacyFileCleaned)
        assertTrue(legacyFile.exists())

        val recovered = SyncConflictStore(storeDir).migrateLegacyPlaintextIfNeeded(id, creds)
        assertTrue(recovered.legacyFileCleaned)
        assertFalse(legacyFile.exists())
        assertEquals(52, SyncConflictStore(storeDir).load(id, credentials = creds).size)

        // 本地磁盘并发冲突应标记「当前编辑版本 / 磁盘版本」，且即使后续上传断网失败，落盘回调也已持久化该待办
        val localFile = dir.resolve("local_conflict.kdbx").toFile()
        val backups = RollingBackupManager(dir.resolve("hist").toFile())
        val origEntry = VaultEntry(groupUuid = id, title = "Mail", notes = "base", lastModifiedEpochMillis = 1_700_000_000_000L)
        val baseVault = base.copy(entries = listOf(origEntry))
        val memVault = base.copy(entries = listOf(origEntry.copy(notes = "mem-edit", lastModifiedEpochMillis = 1_700_000_120_000L)))
        val diskVault = base.copy(entries = listOf(origEntry.copy(notes = "disk-edit", lastModifiedEpochMillis = 1_700_000_060_000L)))
        val firstBytes = repo.saveToFile(localFile, memVault, creds)
        repo.saveToFile(localFile, diskVault, creds, backups)

        val persistedStore = SyncConflictStore(dir.resolve("persisted_on_write").toFile())
        val failingUploadProvider = object : SyncProvider {
            override val providerName = "offline-upload"
            override suspend fun testConnection() = Result.success("ok")
            override suspend fun download() = Result.success(RemoteVaultSnapshot(repo.encodeToBytes(baseVault, creds), "v1"))
            override suspend fun upload(bytes: ByteArray, expectedEtag: String?) = Result.failure<String?>(IllegalStateException("NETWORK_DOWN"))
        }

        val syncRes = SyncCoordinator(repo, backups).sync(
            localVaultFile = localFile,
            currentLocalVault = memVault,
            credentials = creds,
            provider = failingUploadProvider,
            baseVault = baseVault,
            expectedLocalDiskSha256 = backups.sha256Hex(firstBytes),
            onConflictsPersistedLocally = { list -> persistedStore.addConflicts(id, list, creds) }
        )
        assertFalse(syncRes.success)
        assertEquals(1, syncRes.conflicts.size)
        assertEquals("当前编辑版本", syncRes.conflicts.single().localSourceLabel)
        assertEquals("磁盘版本", syncRes.conflicts.single().remoteSourceLabel)

        val reloadedAfterOfflineCrash = SyncConflictStore(dir.resolve("persisted_on_write").toFile()).load(id, credentials = creds)
        assertEquals(1, reloadedAfterOfflineCrash.size)
        assertEquals("当前编辑版本", reloadedAfterOfflineCrash.single().localSourceLabel)
        assertEquals("磁盘版本", reloadedAfterOfflineCrash.single().remoteSourceLabel)
    }
}
