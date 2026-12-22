package com.vaultkeep.app

import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.state.ConflictResolutionChoice
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.theme.ThemePreference
import com.vaultkeep.core.bridge.LocalBrowserBridgeServer
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.crypto.TotpConfig
import com.vaultkeep.core.importer.ParsedTotpToken
import com.vaultkeep.core.importer.TotpImporter
import com.vaultkeep.core.merge.VaultMerger
import com.vaultkeep.core.model.DeletedObjectRecord
import com.vaultkeep.core.model.SyncResult
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.model.VaultGroup
import com.vaultkeep.core.model.VaultMetadata
import com.vaultkeep.core.sync.LanSyncServer
import com.vaultkeep.core.sync.LanTransportCrypto
import com.vaultkeep.core.sync.SyncBaselineStore
import com.vaultkeep.core.sync.WebDavSyncProvider
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.SwingUtilities

/**
 * 1.8.0 对抗式自审：真实控制器 + 真实 KDBX + 真实局域网服务端/WebDAV 传输校验 + 假平台桥，
 * 仅使用本机临时目录，绝不联网。
 */
class VaultKeep180SelfAuditTest {
    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val creds = VaultCredentials("only-a-synthetic-fixture")
    private val blank = repo.createNewVault("Synthetic")
    private val a = VaultEntry(
        groupUuid = blank.rootGroupUuid,
        title = "A",
        username = "user-a",
        password = "orig-pw",
        notes = "a0",
        lastModifiedEpochMillis = 1_700_000_000_000L
    )
    private val b = VaultEntry(
        groupUuid = blank.rootGroupUuid,
        title = "B",
        username = "user-b",
        password = "b-pw",
        notes = "b0",
        lastModifiedEpochMillis = 1_700_000_000_000L
    )
    private val data = blank.copy(entries = listOf(a, b))
    private lateinit var app: VaultAppController

    private fun edt(f: () -> Unit) = SwingUtilities.invokeAndWait { f() }

    private fun until(reason: String, ok: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < limit) {
            var yes = false
            edt { yes = ok() }
            if (yes) return
            Thread.sleep(25)
        }
        throw AssertionError("timeout: " + reason)
    }

    private fun newPlatform(dir: Path, protect: (String) -> String = { it }): PlatformBridge {
        return Proxy.newProxyInstance(
            PlatformBridge::class.java.classLoader,
            arrayOf(PlatformBridge::class.java)
        ) { _, m, p ->
            when (m.name) {
                "defaultAppDataDir" -> dir.toFile()
                "getPlatformName" -> "isolated"
                "protectLocalSecret" -> protect(p!![0] as String)
                "unprotectLocalSecret" -> p!![0]
                "isDesktop", "getIsDesktop", "getSupportsBiometric", "hasSavedBiometricUnlock" -> false
                "clearClipboardNow" -> null
                else -> error("unexpected test platform operation: " + m.name)
            }
        } as PlatformBridge
    }

    private fun start(dir: Path) {
        val platform = newPlatform(dir)
        val local = dir.resolve("local.kdbx").toFile()
        repo.saveToFile(local, data, creds)
        edt {
            app = VaultAppController(platform)
            app.selectVaultFile(local)
            app.unlockVault(creds.masterPassword)
        }
        until("unlock") { app.isUnlocked && !app.isBusy }
    }

    @AfterEach
    fun finish() {
        if (::app.isInitialized) edt { app.lockVault() }
    }

    private fun save(e: VaultEntry) {
        edt { app.saveEntry(e, false) }
        until("local save") { !app.isBusy }
    }

    private fun reload() = repo.loadFromFile(app.currentVaultFile, creds)

    private fun caseDir(root: Path, name: String): Path = Files.createDirectories(root.resolve(name))

    // 1
    @Test
    fun externalDiskEditSameEntryConflictingFieldAborts(@TempDir dir: Path) {
        start(dir)
        val form = app.vaultData!!.entries.single { it.uuid == a.uuid }
        val external = a.copy(
            password = "ext-pw",
            lastModifiedEpochMillis = a.lastModifiedEpochMillis + 5_000L
        )
        repo.saveToFile(app.currentVaultFile, data.copy(entries = listOf(external, b)), creds)
        save(form.copy(password = "local-pw"))
        val disk = reload().entries.single { it.uuid == a.uuid }
        assertEquals(
            "ext-pw",
            disk.password,
            "external password was overwritten by a stale form: " + app.snackbarMessage
        )
    }

    // 2
    @Test
    fun externalDiskReplacedWithDifferentPasswordVaultAborts(@TempDir dir: Path) {
        start(dir)
        val replacement = repo.createNewVault("Replaced synthetic")
        val creds2 = VaultCredentials("a-different-synthetic-master")
        repo.saveToFile(app.currentVaultFile, replacement, creds2)
        val replacedBytes = app.currentVaultFile.readBytes()
        save(a.copy(notes = "stale-window"))
        assertTrue(
            app.currentVaultFile.readBytes().contentEquals(replacedBytes),
            "a vault encrypted with different credentials was overwritten: " + app.snackbarMessage
        )
        val disk = repo.loadFromFile(app.currentVaultFile, creds2)
        assertEquals(replacement.rootGroupUuid, disk.rootGroupUuid)
    }

    // 3
    @Test
    fun staleFormConflictingSameFieldAbortsWhileDisjointMerges(@TempDir dir: Path) {
        start(dir)
        val form = app.vaultData!!.entries.single { it.uuid == a.uuid }
        save(form.copy(password = "p2"))
        assertEquals("p2", reload().entries.single { it.uuid == a.uuid }.password)
        save(form.copy(password = "p3"))
        assertEquals(
            "p2",
            reload().entries.single { it.uuid == a.uuid }.password,
            "same-field conflict overwrote the newer password: " + app.snackbarMessage
        )
        save(form.copy(notes = "disjoint-note"))
        val disk = reload().entries.single { it.uuid == a.uuid }
        assertEquals("p2", disk.password, "stale form reset the newer password while merging notes")
        assertEquals(
            "disjoint-note",
            disk.notes,
            "disjoint-field edit was rejected: " + app.snackbarMessage
        )
    }

    // 4
    @Test
    fun noopSaveDoesNotBumpPendingUploadCount(@TempDir dir: Path) {
        start(dir)
        assertEquals(0, app.pendingLocalUploadCount)
        val form = app.vaultData!!.entries.single { it.uuid == a.uuid }
        save(form)
        assertEquals(
            0,
            app.pendingLocalUploadCount,
            "an identical save was counted as a pending upload: " + app.snackbarMessage
        )
    }

    // 5
    @Test
    fun sameSecondDeletionConflictAllDirections(@TempDir dir: Path) {
        // Case A: 远端同秒删除 -> KEEP_REMOTE 必须真删并落墓碑
        start(caseDir(dir, "caseA"))
        val remoteDeleted = data.copy(
            entries = listOf(b),
            deletedObjects = listOf(DeletedObjectRecord(a.uuid, a.lastModifiedEpochMillis))
        )
        val mergedA = VaultMerger.merge(data, remoteDeleted)
        val conflictA = mergedA.detectedConflicts.single { it.entryUuid == a.uuid }
        assertFalse(conflictA.localSnapshot.isDeleted)
        assertTrue(conflictA.remoteSnapshot.isDeleted)
        repo.saveToFile(app.currentVaultFile, mergedA.mergedVault, creds)
        edt { app.resolveConflict(conflictA, ConflictResolutionChoice.KEEP_REMOTE, true) }
        until("resolve remote same-second deletion") { !app.isBusy }
        val afterA = reload()
        assertTrue(afterA.activeEntries().none { it.uuid == a.uuid }, "deleted entry still active")
        assertTrue(afterA.entries.none { it.uuid == a.uuid }, "deleted entry still present")
        assertTrue(
            afterA.deletedObjects.any { it.uuid == a.uuid },
            "no tombstone written for the chosen deletion: " + app.snackbarMessage
        )

        // Case B: 本机同秒删除 -> KEEP_LOCAL 必须真删并落墓碑
        start(caseDir(dir, "caseB"))
        val localDeleted = data.copy(
            entries = listOf(b),
            deletedObjects = listOf(DeletedObjectRecord(a.uuid, a.lastModifiedEpochMillis))
        )
        val mergedB = VaultMerger.merge(localDeleted, data)
        val conflictB = mergedB.detectedConflicts.single { it.entryUuid == a.uuid }
        assertTrue(conflictB.localSnapshot.isDeleted)
        assertFalse(conflictB.remoteSnapshot.isDeleted)
        repo.saveToFile(app.currentVaultFile, mergedB.mergedVault, creds)
        edt { app.resolveConflict(conflictB, ConflictResolutionChoice.KEEP_LOCAL, true) }
        until("resolve local same-second deletion") { !app.isBusy }
        val afterB = reload()
        assertTrue(afterB.activeEntries().none { it.uuid == a.uuid }, "locally deleted entry still active")
        assertTrue(afterB.entries.none { it.uuid == a.uuid }, "locally deleted entry still present")
        assertTrue(
            afterB.deletedObjects.any { it.uuid == a.uuid },
            "no tombstone written for the locally chosen deletion: " + app.snackbarMessage
        )

        // Case C: 远端同秒删除 -> KEEP_BOTH 必须保留唯一真实条目且清除墓碑
        start(caseDir(dir, "caseC"))
        val mergedC = VaultMerger.merge(data, remoteDeleted)
        val conflictC = mergedC.detectedConflicts.single { it.entryUuid == a.uuid }
        assertTrue(conflictC.remoteSnapshot.isDeleted)
        repo.saveToFile(app.currentVaultFile, mergedC.mergedVault, creds)
        edt { app.resolveConflict(conflictC, ConflictResolutionChoice.KEEP_BOTH, true) }
        until("resolve same-second deletion keeping both") { !app.isBusy }
        val afterC = reload()
        val survivor = afterC.activeEntries().single { it.uuid == a.uuid }
        assertEquals("orig-pw", survivor.password, "surviving entry lost its real password")
        assertEquals(1, afterC.entries.count { it.uuid == a.uuid }, "duplicate entries were created")
        assertTrue(
            afterC.entries.none { it.uuid == a.uuid && it.password.isBlank() },
            "a phantom empty-password entry was written: " + app.snackbarMessage
        )
        assertTrue(
            afterC.deletedObjects.none { it.uuid == a.uuid },
            "tombstone was not cleared when keeping the live version"
        )
    }

    // 6
    @Test
    fun doubleRestoreAndStaleConfirmationCannotClearLatestHold(@TempDir dir: Path) {
        val store = SyncBaselineStore(dir.resolve("sync_baselines").toFile())
        val vaultUuid = blank.rootGroupUuid

        store.prepareRestoreHold(vaultUuid)
        var meta = store.loadMetadata(vaultUuid)
        assertEquals(1, meta.localRevision.toInt())
        assertEquals(1, meta.restoreGeneration.toInt())
        assertTrue(meta.awaitingRestoreApproval)

        store.prepareRestoreHold(vaultUuid)
        meta = store.loadMetadata(vaultUuid)
        assertEquals(2, meta.localRevision.toInt())
        assertEquals(2, meta.restoreGeneration.toInt())

        val confirmed = repo.encodeToBytes(data, creds)
        store.commitSyncResult(
            vaultUuid = vaultUuid,
            result = SyncResult(
                success = true,
                message = "stale confirmation",
                confirmedRemoteBytes = confirmed
            ),
            startedLocalRevision = 1L,
            startedRestoreGeneration = 1L
        )
        assertTrue(
            store.loadMetadata(vaultUuid).awaitingRestoreApproval,
            "a stale sync confirmation cleared a newer restore hold"
        )

        store.commitSyncResult(
            vaultUuid = vaultUuid,
            result = SyncResult(
                success = true,
                message = "current confirmation",
                confirmedRemoteBytes = confirmed,
                localChangedDuringUpload = false
            ),
            startedLocalRevision = 2L,
            startedRestoreGeneration = 2L
        )
        assertFalse(
            store.loadMetadata(vaultUuid).awaitingRestoreApproval,
            "matching sync confirmation failed to clear the restore hold"
        )
    }

    // 7
    @Test
    fun lanServerEnforcesMandatoryVersionPreconditions() {
        val encoded = repo.encodeToBytes(data, creds)
        val server = LanSyncServer(
            port = 0,
            pairingCode = LanTransportCrypto.generatePairingCode(),
            onProvideVaultBytes = { encoded },
            onReceiveMergedVaultBytes = { }
        )
        val client = OkHttpClient()
        try {
            val port = server.start()
            val secret = server.pairingCode
            val version = LanTransportCrypto.sha256Hex(encoded)

            fun put(vararg extraHeaders: Pair<String, String>): Int {
                val bytes = LanTransportCrypto.encrypt(secret, encoded)
                val nonce = LanTransportCrypto.generatePairingCode()
                val hash = LanTransportCrypto.sha256Hex(bytes)
                val headers = extraHeaders.toMap()
                val token = LanTransportCrypto.proof(secret, "request", nonce, "PUT", "/vault",
                    headers["X-VaultKeep-If-Match"].orEmpty(), headers["X-VaultKeep-If-None-Match"].orEmpty(),
                    bytes.size.toString(), hash)
                val body = bytes
                    .toRequestBody("application/octet-stream".toMediaType())
                val builder = Request.Builder()
                    .url("http://127.0.0.1:$port/vault")
                    .header("X-VaultKeep-Nonce", nonce).header("X-VaultKeep-Digest", hash).header("X-VaultKeep-Token", token)
                    .put(body)
                extraHeaders.forEach { (name, value) -> builder.header(name, value) }
                val request = builder.build()
                val result = client.newCall(request).execute().use { it.code }
                assertEquals(401, client.newCall(request).execute().use { it.code }, "replayed signature")
                return result
            }

            assertEquals(428, put(), "blind overwrite without a version precondition must be rejected")
            assertEquals(412, put("X-VaultKeep-If-Match" to "deadbeef"))
            assertEquals(412, put("X-VaultKeep-If-None-Match" to "*"))
            assertEquals(200, put("X-VaultKeep-If-Match" to version))
        } finally {
            server.stop()
        }
    }

    // 8
    @Test
    fun preferencesRollbackWhenEncryptionSaveFails(@TempDir dir: Path) {
        var keystoreLocked = false
        val platform = newPlatform(dir) { plaintext ->
            if (keystoreLocked) throw IllegalStateException("keystore locked") else plaintext
        }
        edt { app = VaultAppController(platform) }

        val previousAutoLock = app.preferences.autoLockSeconds
        val previousTheme = app.themePreference
        keystoreLocked = true

        edt {
            app.updateAutoLockSeconds(60)
            app.updateTheme(ThemePreference.DARK)
        }

        assertEquals(
            previousAutoLock,
            app.preferences.autoLockSeconds,
            "auto-lock preference was not rolled back after the encrypted save failed"
        )
        assertNotEquals(60, app.preferences.autoLockSeconds)
        assertEquals(previousTheme, app.themePreference, "theme was not rolled back")
        assertEquals(ThemePreference.SYSTEM, app.themePreference)
    }

    // 9
    @Test
    fun bridgeBlocksHttpsDowngradeNonHttpSchemesAndPortMismatch() {
        assertFalse(
            LocalBrowserBridgeServer.hostMatches("https://bank.example", "http://bank.example/login"),
            "https -> http downgrade must be rejected"
        )
        assertFalse(
            LocalBrowserBridgeServer.hostMatches("https://bank.example", "javascript:alert(1)"),
            "javascript: pseudo-scheme must be rejected"
        )
        assertFalse(
            LocalBrowserBridgeServer.hostMatches("https://bank.example", "file:///etc/passwd"),
            "file: scheme must be rejected"
        )
        assertFalse(
            LocalBrowserBridgeServer.hostMatches("https://nas.local:8443", "https://nas.local/login"),
            "entry with explicit port must not match the default port"
        )
        assertTrue(
            LocalBrowserBridgeServer.hostMatches("https://nas.local:8443", "https://nas.local:8443/login"),
            "exact same host and port must match"
        )
        assertFalse(
            LocalBrowserBridgeServer.hostMatches("http://127.0.0.1:8080", "http://127.0.0.1:9090/login"),
            "different loopback ports must not match"
        )
        assertTrue(
            LocalBrowserBridgeServer.hostMatches("https://localhost", "http://localhost/dev"),
            "loopback https -> http stays allowed"
        )
    }

    // 10
    @Test
    fun webDavEnforcesHttpsIncludingPrivateLan() {
        val publicPlain = WebDavSyncProvider("http://dav.example.com/vault", "u", "p")
        val failed = runBlocking { publicPlain.testConnection() }
        val error = failed.exceptionOrNull()
        assertNotNull(error, "public http:// WebDAV must be rejected")
        assertTrue(
            error!!.message.orEmpty().contains("https://"),
            "rejection must explain the https requirement, got: " + error.message
        )

        val fakeClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Length", "0")
                    .body("".toResponseBody(null))
                    .build()
            }
            .build()

        val privateLan = runBlocking {
            WebDavSyncProvider("http://192.168.1.10:5005/dav", "u", "p", client = fakeClient)
                .testConnection()
        }
        assertTrue(
            privateLan.isFailure,
            "private LAN http:// must be blocked by transport security: " + privateLan.exceptionOrNull()?.message
        )

        val publicTls = runBlocking {
            WebDavSyncProvider("https://dav.example.com/dav", "u", "p", client = fakeClient)
                .testConnection()
        }
        assertTrue(
            publicTls.isSuccess,
            "https:// must pass transport security: " + publicTls.exceptionOrNull()?.message
        )
    }

    // 11
    @Test
    fun nestedRecycleBinSubgroupExcludedFromTotpImportAndRestore() {
        val root = VaultGroup(name = "Root")
        val recycle = VaultGroup(name = "回收站", parentUuid = root.uuid, isRecycleBin = true)
        val nestedAuthenticator = VaultGroup(name = "2FA 验证器", parentUuid = recycle.uuid)
        val recycledEntry = VaultEntry(groupUuid = recycle.uuid, title = "Deleted", password = "x")
        val vault = VaultData(
            metadata = VaultMetadata(name = "Totp synthetic", recycleBinUuid = recycle.uuid),
            rootGroupUuid = root.uuid,
            groups = listOf(root, recycle, nestedAuthenticator),
            entries = listOf(recycledEntry)
        )

        assertEquals(recycle.uuid, nestedAuthenticator.parentUuid)
        assertTrue(vault.recycleBinGroupUuids().contains(nestedAuthenticator.uuid))
        assertTrue(vault.activeEntries().none { it.uuid == recycledEntry.uuid })

        val token = ParsedTotpToken(
            title = "Example",
            accountName = "demo",
            config = TotpConfig(
                secretBase32 = "JBSWY3DPEHPK3PXP",
                issuer = "Example",
                accountName = "demo"
            )
        )
        val summary = TotpImporter.importTokensIntoVault(listOf(token), vault)
        assertEquals(1, summary.addedNewCount)

        val imported = summary.updatedVault.entries.single { it.title == "Example" }
        assertTrue(
            imported.groupUuid !in summary.updatedVault.recycleBinGroupUuids(),
            "imported 2FA token landed under a recycled subgroup"
        )
        assertTrue(
            summary.updatedVault.activeEntries().any { it.uuid == imported.uuid },
            "imported 2FA token is not visible as an active entry"
        )

        assertTrue(
            summary.updatedVault.defaultActiveGroupUuid() !in summary.updatedVault.recycleBinGroupUuids(),
            "default active group resolved to a recycle-bin subgroup"
        )
    }
}
