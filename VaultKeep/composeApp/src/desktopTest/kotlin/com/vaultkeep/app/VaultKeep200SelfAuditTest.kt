package com.vaultkeep.app

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import com.vaultkeep.app.theme.ThemePreference
import com.vaultkeep.app.theme.VaultKeepTheme
import com.vaultkeep.app.ui.RiskList
import com.vaultkeep.app.ui.TitleRow
import com.vaultkeep.app.ui.VaultKeepApp
import com.vaultkeep.app.state.MainTab
import com.vaultkeep.core.mail.MailboxAccountConfig
import com.vaultkeep.core.mail.MailboxProvider
import com.vaultkeep.core.mail.MailboxAuthType
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.state.AppPreferencesStore
import com.vaultkeep.app.state.IssueReminders
import com.vaultkeep.app.state.SaveEntryOutcome
import com.vaultkeep.app.state.SaveEntryStatus
import com.vaultkeep.app.state.SingleEntryRecoveryMode
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.core.autofill.SiteRule
import com.vaultkeep.core.autofill.SiteRuleEngine
import com.vaultkeep.core.backup.BackupSnapshotInfo
import com.vaultkeep.core.bridge.LocalBrowserBridgeServer
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.PasskeyMetadata
import com.vaultkeep.core.model.SecurityIssueType
import com.vaultkeep.core.model.SyncConfig
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.sync.SyncBaselineStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

/**
 * 2.0.0 对抗式自审套件：覆盖单条多设备同步版本映射、安全改密双版本暂存/转正/回滚、
 * 一次性恢复码与 Passkey 持久化、网站规则与自动填充诊断、浏览器桥接新端点、
 * 主密码与密钥文件安全轮换、单账号备份搜索恢复以及可选超期扣分与应急关键清单。
 */
class VaultKeep200SelfAuditTest {
    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val creds = VaultCredentials("v2-synthetic-master-pw")
    private val blank = repo.createNewVault("VaultV2")
    private val entryA = VaultEntry(
        groupUuid = blank.rootGroupUuid,
        title = "ExampleApp",
        username = "alice@example.com",
        password = "OrigStrong#2026!A1",
        url = "https://example.com",
        notes = "note-a0",
        lastModifiedEpochMillis = 1_700_000_000_000L
    )
    private val entryB = VaultEntry(
        groupUuid = blank.rootGroupUuid,
        title = "GitHub",
        username = "bob@github.com",
        password = "OrigStrong#2026!B2",
        url = "https://github.com",
        notes = "note-b0",
        lastModifiedEpochMillis = 1_700_000_000_000L
    )
    private val initialData = blank.copy(entries = listOf(entryA, entryB))
    private lateinit var app: VaultAppController
    @Volatile private var failSettings = false

    private fun edt(f: () -> Unit) = SwingUtilities.invokeAndWait { f() }

    private fun until(reason: String, ok: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < limit) {
            var yes = false
            edt { yes = ok() }
            if (yes) return
            Thread.sleep(25)
        }
        throw AssertionError("timeout: $reason")
    }

    private fun newPlatform(dir: Path): PlatformBridge {
        return Proxy.newProxyInstance(
            PlatformBridge::class.java.classLoader,
            arrayOf(PlatformBridge::class.java)
        ) { _, m, p ->
            when (m.name) {
                "isDesktop", "getSupportsScreenQrScan" -> true
                "getSupportsBiometric" -> false
                "getPlatformName" -> "Desktop"
                "defaultAppDataDir" -> dir.toFile()
                "supportsBiometric", "supportsScreenQrScan", "hasSavedBiometricUnlock",
                "isSystemAutofillEnabled", "openSystemAutofillSettings" -> false
                "protectLocalSecret" -> { check(!failSettings); p[0] }
                "unprotectLocalSecret" -> p[0]
                "toString" -> "FakePlatformV2"
                "hashCode" -> 200
                "equals" -> false
                else -> null
            }
        } as PlatformBridge
    }

    @Test
    fun sixCharacterMasterWorksForCreateAndRotation(@TempDir dir: Path) {
        val file = dir.resolve("six.kdbx").toFile()
        edt {
            app = VaultAppController(newPlatform(dir))
            app.setBrowserBridgeEnabled(false)
            app.selectVaultFile(file)
            app.createNewVault("Test", "r7!Yq")
            assertFalse(app.isBusy)
            assertFalse(file.exists())
            app.createNewVault("Test", "r7!Yq2")
        }
        until("create with six characters") { app.isUnlocked && !app.isBusy }
        val result = AtomicReference<Boolean?>()
        edt {
            app.changeMasterCredentials("r7!Yq2", "T4!zd", null, true) { ok, _ -> result.set(ok) }
            assertEquals(false, result.get())
            result.set(null)
            app.changeMasterCredentials("r7!Yq2", "T4!zd9", null, true) { ok, _ -> result.set(ok) }
        }
        until("rotate to six characters") { result.get() != null && !app.isBusy }
        assertEquals(true, result.get())
        edt {
            app.lockVault()
            app.unlockVault("T4!zd9")
        }
        until("reopen after rotation") { app.isUnlocked && !app.isBusy }
    }

    @Test
    fun ignoreOnlyOneRiskOnThisDeviceAndRestore(@TempDir dir: Path) {
        val weak = entryA.copy(password = "x", isFavorite = true)
        start(dir, blank.copy(entries = listOf(weak, entryB.copy(password = "x"))))
        val report = checkNotNull(app.auditReport)
        val issue = report.issues.single { it.entryUuid == weak.uuid && it.type == SecurityIssueType.REUSED_PASSWORD }
        assertTrue(report.issues.any { it.entryUuid == weak.uuid && it.type == SecurityIssueType.WEAK_PASSWORD })
        edt { app.setIssueIgnored(issue, true) }
        assertEquals(setOf(issue), app.ignoredSecurityIssues())
        assertEquals(report, app.auditReport)
        val saved = app.preferences.ignoredRiskRevisions
        val prefs = AppPreferencesStore(dir.resolve("preferences.json").toFile(), newPlatform(dir))
        assertEquals(saved, prefs.load().ignoredRiskRevisions)
        val vault = checkNotNull(app.vaultData)
        val profile = app.activeProfile.id
        assertFalse(IssueReminders("other-$profile", vault).ignored(issue, saved))
        assertFalse(IssueReminders(profile, vault.copy(rootGroupUuid = "other")).ignored(issue, saved))
        val sameSecond = vault.copy(entries = vault.entries.map {
            it.copy(lastModifiedEpochMillis = (it.lastModifiedEpochMillis / 1000) * 1000 + 357)
        })
        assertTrue(IssueReminders(profile, sameSecond).ignored(issue, saved))
        val changed = vault.copy(entries = vault.entries.map {
            if (it.uuid == weak.uuid) it.copy(lastModifiedEpochMillis = it.lastModifiedEpochMillis + 1000) else it
        })
        assertFalse(IssueReminders(profile, changed).ignored(issue, saved))
        val more = vault.copy(entries = vault.entries + weak.copy(uuid = "new-peer"))
        assertFalse(IssueReminders(profile, more).ignored(issue, saved))
        edt { app.lockVault() }
        assertTrue(app.ignoredSecurityIssues().isEmpty())
        start(dir)
        assertEquals(setOf(issue), app.ignoredSecurityIssues())
        edt { app.setIssueIgnored(issue, false) }
        assertTrue(app.ignoredSecurityIssues().isEmpty())
        assertTrue(prefs.load().ignoredRiskRevisions.isEmpty())
    }

    @Test
    @OptIn(ExperimentalComposeUiApi::class)
    fun ignoreButtonDoesNotOpenEntryEditor(@TempDir dir: Path) {
        start(dir, blank.copy(entries = listOf(entryA.copy(password = "x"), entryB.copy(password = "y"))))
        var opened = false
        val reviewing = androidx.compose.runtime.mutableStateOf(false)
        val scene = ImageComposeScene(920, 300, Density(1f)) {
            VaultKeepTheme(ThemePreference.LIGHT) {
                androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.background) {
                    androidx.compose.foundation.layout.Box(Modifier.padding(12.dp)) {
                        val ignored = app.ignoredSecurityIssues()
                        RiskList(checkNotNull(app.auditReport).issues.filterNot { it in ignored }, ignored,
                            reviewing.value, { reviewing.value = it }, { opened = true }, app::setIssueIgnored)
                    }
                }
            }
        }
        fun render() = repeat(5) { scene.render().close() }
        fun click(x: Float, y: Float) {
            scene.sendPointerEvent(PointerEventType.Press, Offset(x, y))
            render()
            scene.sendPointerEvent(PointerEventType.Release, Offset(x, y))
            render()
        }
        try {
            render()
            click(872f, 68f)
            System.getenv("VAULTKEEP_SECURITY_PREVIEW")?.let { path ->
                scene.render().use { image ->
                    image.encodeToData()!!.use { data -> File(path).writeBytes(data.bytes) }
                }
            }
            assertFalse(opened)
            assertEquals(1, app.ignoredSecurityIssues().size)
            reviewing.value = true
            render()
            click(872f, 117f)
            assertFalse(opened)
            assertTrue(app.ignoredSecurityIssues().isEmpty())
            click(110f, 68f)
            assertTrue(opened)
        } finally { scene.close() }
    }

    @Test
    @OptIn(ExperimentalComposeUiApi::class)
    fun compactSecurityMailboxAndAuthenticator(@TempDir dir: Path) {
        val accounts = listOf(entryA, entryB).mapIndexed { index, entry ->
            val email = if (index == 0) "studio@example.test" else "travel@example.test"
            val cfg = MailboxAccountConfig(MailboxProvider.OUTLOOK, MailboxAuthType.MICROSOFT_OAUTH2, email)
            entry.copy(username = email, password = "x$index",
                customFields = mapOf(VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG to EntryExtensions.encodeMailboxConfig(cfg)))
        }
        start(dir, blank.copy(entries = accounts))
        assertEquals(2, app.mailboxEntries.size)
        for ((tab, name) in listOf(MainTab.AUTHENTICATOR to "2fa", MainTab.SECURITY to "security", MainTab.MAILBOX to "mailbox")) {
            edt { app.dismissSnackbar(); app.activeTab = tab }
            val scene = ImageComposeScene(1096, 736, Density(1f)) {
                VaultKeepApp(app.platformBridge, app) { info -> TitleRow(info, false, {}, {}, {}) }
            }
            try {
                repeat(5) { scene.render().close() }
                assertEquals(tab, app.activeTab)
                System.getenv("VAULTKEEP_SECURITY_PREVIEW")?.let { path ->
                    scene.render().use { image ->
                        image.encodeToData()!!.use { data ->
                            File(path.replace("windows-risks-", "windows-$name-")).writeBytes(data.bytes)
                        }
                    }
                }
            } finally { scene.close() }
        }
    }

    private fun start(dir: Path, vault: VaultData = initialData): File {
        val file = dir.resolve("local.kdbx").toFile()
        if (!file.exists()) {
            repo.saveToFile(file, vault, creds)
        }
        edt {
            app = VaultAppController(newPlatform(dir))
            app.setBrowserBridgeEnabled(false)
            app.selectVaultFile(file)
            app.unlockVault(creds.masterPassword)
        }
        until("unlock") { app.isUnlocked && !app.isBusy }
        return file
    }

    @AfterEach
    fun tearDown() {
        if (::app.isInitialized) {
            edt { app.lockVault() }
        }
    }

    @Test
    fun entryLevelSyncStatusDistinguishesConfirmedVsUnmodifiedVsLocallyEdited(@TempDir dir: Path) {
        val file = start(dir)
        val store = SyncBaselineStore(dir.resolve("sync_baselines").toFile())
        val storageKey = SyncBaselineStore.storageKeyFor(initialData.rootGroupUuid, file)
        val remoteDir = dir.resolve("remote").toFile().apply { mkdirs() }
        val cfg = SyncConfig(mode = SyncMode.LOCAL_FOLDER, localFolderPath = remoteDir.absolutePath, syncEnabled = true)
        val binding = SyncBaselineStore.bindingKeyFor(cfg)

        edt { app.updateSyncConfig(cfg) }
        val bytesV128 = file.readBytes()
        store.saveConfirmedBaseline(
            vaultUuid = initialData.rootGroupUuid,
            confirmedKdbxBytes = bytesV128,
            remoteEtag = "\"v128\"",
            confirmedRevision = 0L,
            remoteBindingKey = binding,
            storageKey = storageKey,
            confirmedVault = initialData
        )

        // 重启解锁，加载持久化单条确认版本映射
        edt { app.lockVault() }
        start(dir)
        edt { app.updateSyncConfig(cfg) }

        // 重新写入 V128 确认基线后解锁确保绑定一致
        store.saveConfirmedBaseline(
            vaultUuid = initialData.rootGroupUuid,
            confirmedKdbxBytes = bytesV128,
            remoteEtag = "\"v128\"",
            confirmedRevision = 0L,
            remoteBindingKey = binding,
            storageKey = storageKey,
            confirmedVault = initialData
        )
        edt { app.lockVault() }
        edt { app.unlockVault(creds.masterPassword) }
        until("re-unlock with v128 baseline") { app.isUnlocked && !app.isBusy }

        val statusA1 = app.getEntrySyncStatus(entryA)
        assertTrue(statusA1.serverConfirmed)
        assertEquals(128L, statusA1.entryConfirmedServerVersion)

        // 本地修改 entryA（未同步） -> entryA 立即变为未确认，未改动的 entryB 依然保持 V128 已确认！
        val editedA = entryA.copy(notes = "locally-edited-only")
        val saveRef = AtomicReference<SaveEntryOutcome?>()
        edt { app.saveEntry(editedA, isNew = false) { saveRef.set(it) } }
        until("save editedA") { saveRef.get() != null && !app.isBusy }
        assertEquals(SaveEntryStatus.SAVED, saveRef.get()?.status)

        val liveA = app.vaultData!!.entries.first { it.uuid == entryA.uuid }
        val liveB = app.vaultData!!.entries.first { it.uuid == entryB.uuid }
        assertFalse(app.getEntrySyncStatus(liveA).serverConfirmed, "本地改过的条目绝不能误显为服务器已确认")
        assertTrue(app.getEntrySyncStatus(liveB).serverConfirmed, "未修改的条目应保持 V128 已确认")
        assertEquals(128L, app.getEntrySyncStatus(liveB).entryConfirmedServerVersion)

        // 模拟 V129 确认基线（仅 entryA 变更，entryB 摘要未变 -> entryA=129，entryB 仍保留最早确认版本 128！）
        val v129Meta = store.saveConfirmedBaseline(
            vaultUuid = initialData.rootGroupUuid,
            confirmedKdbxBytes = file.readBytes(),
            remoteEtag = "\"v129\"",
            confirmedRevision = 1L,
            remoteBindingKey = binding,
            storageKey = storageKey,
            confirmedVault = app.vaultData!!
        )
        assertEquals(129L, v129Meta.entrySyncedVersions[entryA.uuid]?.confirmedServerVersion)
        assertEquals(128L, v129Meta.entrySyncedVersions[entryB.uuid]?.confirmedServerVersion)
    }

    @Test
    fun safePasswordRotationStagesCommitsAndRollsBackSafely(@TempDir dir: Path) {
        val file = start(dir)
        val stageOut = AtomicReference<SaveEntryOutcome?>()
        edt { app.startPasswordRotation(entryA.uuid, "RotatedStrong#2026!New") { stageOut.set(it) } }
        until("stage rotation") { stageOut.get() != null && !app.isBusy }
        assertEquals(SaveEntryStatus.SAVED, stageOut.get()?.status)

        // 暂存期间原密码不变，且从磁盘重读 KDBX 也能恢复旧新双版本
        val diskAfterStage = repo.loadFromFile(file, creds).entries.first { it.uuid == entryA.uuid }
        assertEquals(entryA.password, diskAfterStage.password)
        val staged = EntryExtensions.parsePendingRotation(diskAfterStage)
        assertNotNull(staged)
        assertEquals(entryA.password, staged!!.oldPassword)
        assertEquals("RotatedStrong#2026!New", staged.newPassword)

        // 回滚取消：暂存清除，原密码完好无损
        val cancelOut = AtomicReference<SaveEntryOutcome?>()
        edt { app.cancelPasswordRotation(entryA.uuid) { cancelOut.set(it) } }
        until("cancel rotation") { cancelOut.get() != null && !app.isBusy }
        assertEquals(SaveEntryStatus.SAVED, cancelOut.get()?.status)
        val afterCancel = repo.loadFromFile(file, creds).entries.first { it.uuid == entryA.uuid }
        assertEquals(entryA.password, afterCancel.password)
        assertNull(EntryExtensions.parsePendingRotation(afterCancel))

        // 再次暂存并正式提交转正
        stageOut.set(null)
        edt { app.startPasswordRotation(entryA.uuid, "FinalStrong#2026!Pass") { stageOut.set(it) } }
        until("stage rotation 2") { stageOut.get() != null && !app.isBusy }

        val commitOut = AtomicReference<SaveEntryOutcome?>()
        edt { app.commitPasswordRotation(entryA.uuid) { commitOut.set(it) } }
        until("commit rotation") { commitOut.get() != null && !app.isBusy }
        assertEquals(SaveEntryStatus.SAVED, commitOut.get()?.status)

        val afterCommit = repo.loadFromFile(file, creds).entries.first { it.uuid == entryA.uuid }
        assertEquals("FinalStrong#2026!Pass", afterCommit.password)
        assertNull(EntryExtensions.parsePendingRotation(afterCommit))
        assertNotNull(afterCommit.passwordChangedAtEpochMillis)
        assertTrue(afterCommit.history.any { it.password == entryA.password })
        assertTrue(afterCommit.history.none { VaultEntry.CUSTOM_FIELD_PENDING_ROTATION in it.customFields })
    }

    @Test
    fun recoveryCodesAndPasskeyMetadataPersistLosslesslyInKdbx(@TempDir dir: Path) {
        val file = start(dir)
        val parsedCodes = EntryExtensions.parseBulkRecoveryCodeLines("ABCD-1111\nEFGH-2222, ABCD-1111")
        assertEquals(2, parsedCodes.size)

        val res1 = AtomicReference<SaveEntryOutcome?>()
        edt { app.updateEntryRecoveryCodes(entryA.uuid, parsedCodes) { res1.set(it) } }
        until("save recovery codes") { res1.get() != null && !app.isBusy }
        assertEquals(SaveEntryStatus.SAVED, res1.get()?.status)

        val res2 = AtomicReference<SaveEntryOutcome?>()
        edt { app.toggleRecoveryCodeUsed(entryA.uuid, "ABCD-1111", true) { res2.set(it) } }
        until("toggle recovery code used") { res2.get() != null && !app.isBusy }
        assertEquals(SaveEntryStatus.SAVED, res2.get()?.status)

        val pk = PasskeyMetadata(rpId = "example.com", credentialId = "cred_xyz_01", userName = "alice@example.com")
        val res3 = AtomicReference<SaveEntryOutcome?>()
        edt { app.updateEntryPasskeys(entryA.uuid, listOf(pk)) { res3.set(it) } }
        until("save passkeys") { res3.get() != null && !app.isBusy }
        assertEquals(SaveEntryStatus.SAVED, res3.get()?.status)

        val reloaded = repo.loadFromFile(file, creds).entries.first { it.uuid == entryA.uuid }
        assertEquals(1 to 2, EntryExtensions.remainingRecoveryCodesCount(reloaded))
        val codes = EntryExtensions.parseRecoveryCodes(reloaded)
        assertTrue(codes.first { it.code == "ABCD-1111" }.used)
        assertNotNull(codes.first { it.code == "ABCD-1111" }.usedAtEpochMillis)
        val passkeys = EntryExtensions.parsePasskeys(reloaded)
        assertEquals(1, passkeys.size)
        assertEquals("cred_xyz_01", passkeys.first().credentialId)
        assertNull(reloaded.passwordChangedAtEpochMillis, "更新恢复码或 Passkey 不得伪造改密时间")
    }

    @Test
    fun siteRulesAndAutofillDiagnosticsDetectPortSchemeDisableAndLinkedDomains(@TempDir dir: Path) {
        start(dir)
        val portDiag = app.diagnoseAutofillForSite("https://example.com:8443")
        assertTrue(portDiag.matchedEntryUuids.isEmpty())
        assertTrue(portDiag.checks.any { !it.passed && it.label.contains("端口") })

        val schemeDiag = app.diagnoseAutofillForSite("http://example.com")
        assertTrue(schemeDiag.matchedEntryUuids.isEmpty())
        assertTrue(schemeDiag.checks.any { !it.passed && (it.label.contains("HTTPS") || it.label.contains("协议")) })

        // 添加关联域名与首选账号规则
        edt {
            assertTrue(
                app.upsertSiteRule(
                    SiteRule(
                        siteKey = "github.com",
                        linkedDomains = listOf("gist.github.com"),
                        preferredEntryUuid = entryB.uuid
                    )
                )
            )
        }
        val linkedDiag = app.diagnoseAutofillForSite("https://gist.github.com")
        assertEquals(listOf(entryB.uuid), linkedDiag.matchedEntryUuids)

        // 禁用该站自动填充
        edt {
            assertTrue(
                app.upsertSiteRule(
                    SiteRule(siteKey = "github.com", disableAutofill = true, linkedDomains = listOf("gist.github.com"))
                )
            )
        }
        val disabledMatches = SiteRuleEngine.matchEntriesWithRules(
            vault = app.vaultData!!,
            targetUrl = "https://github.com",
            androidPackage = null,
            rules = app.preferences.siteRules
        )
        assertTrue(disabledMatches.isEmpty())
        val disabledDiag = app.diagnoseAutofillForSite("https://github.com")
        assertTrue(disabledDiag.checks.any { !it.passed && it.label.contains("禁止") })
    }

    @Test
    fun browserBridgeEndpointsServeDiagnoseSiteRulesAndNeverPrompt(@TempDir dir: Path) {
        val rules = mutableListOf(
            SiteRule(siteKey = "example.com", neverPromptSave = true),
            SiteRule(siteKey = "github.com", disableAutofill = true)
        )
        val token = LocalBrowserBridgeServer.generateBridgeToken()
        var currentVault: VaultData? = initialData
        val server = LocalBrowserBridgeServer(
            port = 0,
            bridgeToken = token,
            getVaultState = { currentVault },
            onSaveCredential = { com.vaultkeep.core.bridge.BridgeSaveResponse(true, "created", "ok") },
            getSiteRules = { rules.toList() },
            onUpdateSiteRule = { incoming ->
                rules.removeAll { it.siteKey == incoming.siteKey }
                rules += incoming
                true
            }
        )
        val port = server.start()
        val client = OkHttpClient()
        val jsonType = "application/json; charset=utf-8".toMediaType()
        try {
            fun req(path: String, body: String? = null): Pair<Int, String> {
                val b = Request.Builder()
                    .url("http://127.0.0.1:$port$path")
                    .header("Origin", "chrome-extension://abcdefghijklmnop")
                    .header("X-VaultKeep-Bridge-Token", token)
                if (body != null) b.post(body.toRequestBody(jsonType)) else b.get()
                client.newCall(b.build()).execute().use { resp ->
                    return resp.code to (resp.body?.string().orEmpty())
                }
            }

            // 1. /api/check-duplicate 对 neverPromptSave 站点返回 never_prompt
            val (dupCode, dupBody) = req(
                "/api/check-duplicate",
                """{"url":"https://example.com/login","username":"new@example.com","password":"pw"}"""
            )
            assertEquals(200, dupCode)
            assertTrue(dupBody.contains("never_prompt"), dupBody)

            // 2. /api/candidates 与 /api/reveal 对 disableAutofill 站点严格拦截
            val (candCode, candBody) = req("/api/candidates", """{"url":"https://github.com/login"}""")
            assertEquals(200, candCode)
            assertTrue(candBody.contains("\"candidates\":[]") || candBody.contains("\"disableAutofill\":true"), candBody)
            val (revCode, _) = req("/api/reveal", """{"uuid":"${entryB.uuid}","url":"https://github.com/login"}""")
            assertEquals(403, revCode)

            // 3. /api/diagnose 在解锁与锁定态均可返回诊断报告
            val (diagCode1, diagBody1) = req("/api/diagnose", """{"url":"https://example.com:8443"}""")
            assertEquals(200, diagCode1)
            assertTrue(diagBody1.contains("端口"), diagBody1)

            currentVault = null
            val (diagCode2, diagBody2) = req("/api/diagnose", """{"url":"https://example.com"}""")
            assertEquals(200, diagCode2)
            assertTrue(diagBody2.contains("已锁定"), diagBody2)

            // 4. /api/site-rules 读写往返
            val (postRuleCode, _) = req(
                "/api/site-rules",
                """{"siteKey":"gitlab.com","manualFillOnly":true}"""
            )
            assertEquals(200, postRuleCode)
            val (getRuleCode, getRuleBody) = req("/api/site-rules")
            assertEquals(200, getRuleCode)
            assertTrue(getRuleBody.contains("gitlab.com"), getRuleBody)
        } finally {
            server.stop()
        }
    }

    @Test
    fun onlyIndependentBackupCanRecordRecoveryTrial(@TempDir dir: Path) {
        val file = start(dir)
        edt { app.runRecoveryDryRun(file, creds.masterPassword, null) }
        until("live file checked") { !app.isBusy && app.dryRunResult != null }
        assertTrue(app.activeProfile.lastBackupTrialEpochMillis == null)
        val backup = file.copyTo(dir.resolve("external.kdbx").toFile())
        edt { app.runRecoveryDryRun(backup, creds.masterPassword, null) }
        until("backup checked") { !app.isBusy && app.dryRunResult != null }
        assertTrue(app.activeProfile.lastBackupTrialEpochMillis != null)
        assertEquals(app.vaultData?.rootGroupUuid, app.activeProfile.backupTrialRootUuid)
    }

    @Test
    fun savingOnOtherOriginsLeavesTheOriginalEntryIntact(@TempDir dir: Path) {
        val file = start(dir)
        for (url in listOf("https://example.com:8443/login", "http://example.com/login", "https://www.example.com")) {
            val response = app.upsertCredentialFromExternal(com.vaultkeep.core.bridge.BridgeSaveRequest(
                url = url, username = entryA.username, password = "synthetic-changed"
            ))
            assertTrue(response.saved, response.message)
            assertEquals("created", response.action)
        }
        val entries = repo.loadFromFile(file, creds).activeEntries()
        assertEquals(5, entries.size)
        val original = entries.single { it.uuid == entryA.uuid }
        assertEquals(entryA.url, original.url)
        assertEquals(entryA.password, original.password)
    }

    @Test
    fun failedSettingsSaveRestoresOriginalVault(@TempDir dir: Path) {
        val file = start(dir)
        val original = file.readBytes()
        val result = AtomicReference<Pair<Boolean, String>?>()
        val key = KeyFileGenerator.generateUniqueKeyFile(dir.toFile(), "new_key").first
        failSettings = true
        edt {
            app.changeMasterCredentials(creds.masterPassword, "Example#NewMaster2026", key, false) { ok, msg ->
                result.set(ok to msg)
            }
        }
        until("rotation failure") { result.get() != null }
        val outcome = requireNotNull(result.get())
        assertFalse(outcome.first)
        assertTrue(outcome.second.contains("配置"), outcome.second)
        assertTrue(file.readBytes().contentEquals(original))
        assertTrue(app.selectedKeyFile == null)
        assertEquals(2, repo.loadFromFile(file, creds).activeEntries().size)
    }

    @Test
    fun lockingDuringRotationCannotRestoreSession(@TempDir dir: Path) {
        val file = start(dir)
        val result = AtomicReference<Boolean?>()
        edt {
            app.changeMasterCredentials(creds.masterPassword, "NewLongExample#2026", null, true) { ok, _ -> result.set(ok) }
            app.lockVault()
        }
        until("rotation aborted") { result.get() != null }
        assertEquals(false, result.get())
        assertFalse(app.isUnlocked)
        assertTrue(app.vaultData == null)
        val field = app.javaClass.getDeclaredField("activeCredentials").apply { isAccessible = true }
        assertTrue(field.get(app) == null)
        assertEquals(2, repo.loadFromFile(file, creds).activeEntries().size)
    }

    private fun change(expectSuccess: Boolean, operation: ((Boolean, String) -> Unit) -> Unit): String {
        val response = AtomicReference<Pair<Boolean, String>?>()
        edt { operation { ok, msg -> response.set(ok to msg) } }
        until("credential change") { response.get() != null && !app.isBusy }
        val outcome = requireNotNull(response.get())
        assertEquals(expectSuccess, outcome.first, outcome.second)
        return outcome.second
    }

    @Test
    fun repairOldPhoneThenFollowOnDesktopViaPrivateSync(@TempDir dir: Path) {
        val phone = start(dir.resolve("phone"))
        val pc = dir.resolve("desktop").toFile().apply { mkdirs() }
        val before = phone.readBytes()
        pc.resolve("local.kdbx").writeBytes(before)
        val key = KeyFileGenerator.generateUniqueKeyFile(dir.toFile(), "phone").first
        val password = "ChangeExample#2026!"
        val target = VaultCredentials(password, key.readBytes(), key.name)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val stored = AtomicReference(before)
        val writes = java.util.concurrent.atomic.AtomicInteger()
        server.createContext("/v1/vaults/fixture/content") { exchange ->
            exchange.use {
                val version = "\"v${writes.get() + 1}-fixture\""
                if (it.requestMethod == "PUT") {
                    if (it.requestHeaders.getFirst("If-Match") != version) {
                        it.sendResponseHeaders(412, -1)
                    } else {
                        stored.set(it.requestBody.readBytes())
                        writes.incrementAndGet()
                        it.responseHeaders.set("ETag", "\"v2-fixture\"")
                        it.sendResponseHeaders(200, -1)
                    }
                } else {
                    val data = stored.get()
                    it.responseHeaders.set("ETag", version)
                    it.sendResponseHeaders(200, data.size.toLong())
                    it.responseBody.write(data)
                }
            }
        }
        server.start()
        try {
            val cfg = SyncConfig(mode = SyncMode.PRIVATE_SYNC_V1, privateSyncVaultId = "fixture",
                privateSyncUrl = "http://127.0.0.1:${server.address.port}", privateSyncAccessToken = "synthetic",
                autoSyncOnSave = false, autoPullOnUnlock = false, realtimePushEnabled = false)
            // Local-only rotation reproduces the split state left by 2.2.8.
            change(true) { app.changeMasterCredentials(creds.masterPassword, password, key, false, onResult = it) }
            val after = phone.readBytes()
            edt { assertTrue(app.updateSyncConfig(cfg)); app.syncNow() }
            until("old server rejected") { !app.isBusy && app.lastSyncMessage?.contains("无法解锁") == true }
            assertEquals(0, writes.get())
            assertTrue(app.pendingLocalUploadCount > 0)
            change(false) { app.repairCredentialSync(password, "incorrect", null, it) }
            assertEquals(0, writes.get())
            repeat(2) { change(true) { app.repairCredentialSync(password, creds.masterPassword, null, it) } }
            assertEquals(1, writes.get())
            assertEquals(0, app.pendingLocalUploadCount)
            assertEquals(2L, app.confirmedServerVersion)
            assertTrue(phone.readBytes().contentEquals(after))
            assertTrue(stored.get().contentEquals(after))
            assertEquals(2, repo.decodeBytes(stored.get(), target).activeEntries().size)
            edt { app.lockVault() }

            val desktop = start(pc.toPath())
            edt { assertTrue(app.updateSyncConfig(cfg)) }
            val wrongKey = KeyFileGenerator.generateUniqueKeyFile(pc, "different").first
            change(false) { app.changeMasterCredentials(creds.masterPassword, password, wrongKey, false, true, it) }
            assertTrue(before.contentEquals(desktop.readBytes()))
            val copiedKey = key.copyTo(pc.resolve("copied.keyx"))
            change(true) { app.changeMasterCredentials(creds.masterPassword, password, copiedKey, false, true, it) }
            assertEquals(0, app.pendingLocalUploadCount)
            assertEquals(2L, app.confirmedServerVersion)
            assertTrue(repo.loadFromFile(desktop, target).hasSameSemanticContentAs(repo.decodeBytes(after, target)))
            edt { app.lockVault(); app.unlockVault(password) }
            until("new credentials") { app.isUnlocked && !app.isBusy }
            edt { app.syncNow() }
            until("ordinary sync") { !app.isBusy }
            assertEquals(1, writes.get())
            assertEquals(0, app.pendingLocalUploadCount)
            assertEquals(2, app.vaultData!!.activeEntries().size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun rotationRejectsDivergenceAndUpdatesUnchangedRemote(@TempDir dir: Path) {
        val file = start(dir)
        val remote = dir.resolve("other.kdbx").toFile()
        val original = file.readBytes()
        val changed = repo.saveToFile(remote, initialData.copy(entries = listOf(entryA)), creds)
        val cfg = SyncConfig(mode = SyncMode.LOCAL_FOLDER, localFolderPath = dir.toString(),
            remoteFileName = remote.name, autoSyncOnSave = false, autoPullOnUnlock = false)
        edt { assertTrue(app.updateSyncConfig(cfg)) }
        val key = KeyFileGenerator.generateUniqueKeyFile(dir.toFile(), "new").first
        val password = "Example#Rotation2026"
        val target = VaultCredentials(password, key.readBytes(), key.name)
        change(false) { app.changeMasterCredentials(creds.masterPassword, password, key, false, onResult = it) }
        assertTrue(original.contentEquals(file.readBytes()))
        assertTrue(changed.contentEquals(remote.readBytes()))
        remote.writeBytes(original)
        failSettings = true
        change(false) { app.changeMasterCredentials(creds.masterPassword, password, key, false, onResult = it) }
        assertTrue(original.contentEquals(file.readBytes()))
        assertTrue(original.contentEquals(remote.readBytes()))
        failSettings = false
        change(true) { app.changeMasterCredentials(creds.masterPassword, password, key, false, onResult = it) }
        assertTrue(file.readBytes().contentEquals(remote.readBytes()))
        assertEquals(2, repo.loadFromFile(remote, target).activeEntries().size)
        assertThrows(Exception::class.java) { repo.loadFromFile(remote, creds) }
        assertEquals(0, app.pendingLocalUploadCount)
        assertTrue(app.snapshots.any { it.file.readBytes().contentEquals(original) })
    }

    @Test
    fun masterCredentialsChangeReencryptsVaultAndCreatesSafetySnapshot(@TempDir dir: Path) {
        val file = start(dir)
        // 错误旧密码必须被拦截
        val wrongResult = AtomicReference<Pair<Boolean, String>?>()
        edt {
            app.changeMasterCredentials("wrong-master", "BrandNewMaster#2026!", null, true) { ok, msg ->
                wrongResult.set(ok to msg)
            }
        }
        until("wrong master rejected") { wrongResult.get() != null }
        assertFalse(wrongResult.get()!!.first)

        // 生成新 .keyx 并安全更换主密码 + 密钥文件
        val (newKeyFile, keyBytes) = KeyFileGenerator.generateUniqueKeyFile(dir.toFile(), "rotated_key")
        val okResult = AtomicReference<Pair<Boolean, String>?>()
        edt {
            app.changeMasterCredentials(
                currentPassword = creds.masterPassword,
                newPassword = "BrandNewMaster#2026!",
                newKeyFile = newKeyFile,
                keepExistingKeyFile = false
            ) { ok, msg -> okResult.set(ok to msg) }
        }
        until("master change done") { okResult.get() != null && !app.isBusy }
        assertTrue(okResult.get()!!.first, okResult.get()!!.second)

        // 旧凭据已无法解密磁盘现网库；新主密码 + 新密钥文件可无损解密且保留快照
        assertThrows(Exception::class.java) { repo.loadFromFile(file, creds) }
        val newCreds = VaultCredentials("BrandNewMaster#2026!", keyBytes, newKeyFile.name)
        val reloaded = repo.loadFromFile(file, newCreds)
        assertEquals(2, reloaded.activeEntries().size)
        assertTrue(app.snapshots.any { it.file.name.contains("before_master_change") })
    }

    @Test
    fun singleAccountBackupRecoveryLoadsSnapshotAndRestoresSelectedFields(@TempDir dir: Path) {
        start(dir)
        edt { app.createManualSnapshot() }
        until("manual snapshot") { !app.isBusy && app.snapshots.isNotEmpty() }
        val snap: BackupSnapshotInfo = app.snapshots.first()

        // 修改 A 的密码与备注，并删除 B
        val saveRef = AtomicReference<SaveEntryOutcome?>()
        edt {
            app.saveEntry(entryA.copy(password = "ChangedPwd#2026!", notes = "changed-note"), isNew = false) {
                saveRef.set(it)
            }
        }
        until("save changed A") { saveRef.get() != null && !app.isBusy }
        edt { app.permanentlyDeleteEntry(entryB.uuid) }
        until("delete B") { app.vaultData?.entries?.none { it.uuid == entryB.uuid } == true && !app.isBusy }

        // 只读加载快照条目列表
        val loadedRef = AtomicReference<Pair<List<VaultEntry>?, String?>?>()
        edt { app.loadSnapshotEntriesForRecovery(snap) { list, err -> loadedRef.set(list to err) } }
        until("load snapshot entries") { loadedRef.get() != null && !app.isBusy }
        assertEquals(2, loadedRef.get()?.first?.size)

        // 仅恢复 A 的备注字段，保留新密码
        val recRef = AtomicReference<SaveEntryOutcome?>()
        edt {
            app.recoverSingleEntryFromSnapshot(
                snapshot = snap,
                entryUuid = entryA.uuid,
                mode = SingleEntryRecoveryMode.RESTORE_FIELDS_ONLY,
                selectedFields = setOf("notes")
            ) { recRef.set(it) }
        }
        until("recover notes only") { recRef.get() != null && !app.isBusy }
        assertEquals(SaveEntryStatus.SAVED, recRef.get()?.status)

        val liveA = app.vaultData!!.entries.first { it.uuid == entryA.uuid }
        assertEquals("note-a0", liveA.notes)
        assertEquals("ChangedPwd#2026!", liveA.password)
    }

    @Test
    fun optionalStaleAuditScoringAndEmergencyCriticalPriority(@TempDir dir: Path) {
        val oldTime = System.currentTimeMillis() - 250L * 24 * 60 * 60 * 1000L
        val staleVault = blank.copy(
            entries = listOf(
                entryA.copy(
                    password = "K9#vM2!qL7@pR4&xW8",
                    customFields = mapOf(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT to oldTime.toString())
                ),
                entryB.copy(
                    password = "T4\$mN8!zQ2@wK6&bV9",
                    customFields = mapOf(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT to System.currentTimeMillis().toString())
                )
            )
        )
        start(dir, staleVault)

        // 默认不扣分
        assertEquals(100, app.auditReport?.healthScore)
        // 用户可选开启超期扣分 -> 2 条中 1 条扣 10 分，均分 95
        edt { app.updatePenalizeStalePasswords(true) }
        assertEquals(95, app.auditReport?.healthScore)

        // 应急关键标记置顶
        edt { app.markEntryEmergencyCritical(entryB.uuid, true) }
        until("mark critical") {
            app.vaultData?.entries?.first { it.uuid == entryB.uuid }
                ?.customFields?.get(VaultEntry.CUSTOM_FIELD_EMERGENCY_CRITICAL) == "true" && !app.isBusy
        }
        assertEquals(entryB.uuid, app.listEmergencyCriticalEntries().first().uuid)
    }
}
