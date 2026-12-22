package com.vaultkeep.review

import android.net.Uri
import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.WindowManager
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.compose.setContent
import com.vaultkeep.app.state.AppPreferencesStore
import com.vaultkeep.app.state.MainTab
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.ViewCompat
import com.vaultkeep.app.AndroidWindowFrame
import com.vaultkeep.app.theme.ThemePreference
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.vaultkeep.app.ui.ScrollableList
import com.vaultkeep.app.ui.TabLayout
import com.vaultkeep.app.theme.VaultKeepTheme
import android.widget.EditText
import com.vaultkeep.app.MainActivity
import com.vaultkeep.app.autofill.AutofillResponseHelper
import com.vaultkeep.app.autofill.PendingAutofillSaveStore
import com.vaultkeep.app.platform.AndroidPlatformBridge
import com.vaultkeep.app.platform.InMemorySessionVault
import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.mail.MailboxAccountConfig
import com.vaultkeep.core.mail.MailboxAuthType
import com.vaultkeep.core.mail.MailboxProvider
import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.VaultEntry
import java.io.File
import java.util.UUID
import java.util.concurrent.FutureTask

/** Dedicated, disposable emulator only. No external server or account required. */
class DeviceReview : Instrumentation() {
    private val results = mutableListOf<String>()
    private fun <T> ui(block: () -> T): T {
        val task = FutureTask<T> { block() }
        runOnMainSync(task)
        return task.get()
    }
    private fun verify(name: String, test: () -> Boolean) {
        val status = try {
            if (test()) "PASS" else "FAIL"
        } catch (e: Throwable) { "ERROR " + e.javaClass.simpleName }
        val row = name + " " + status
        results.add(row)
        sendStatus(1, Bundle().apply { putString("case", row) })
    }
    private var preview = false
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        preview = arguments?.getString("preview") == "true"
        start()
    }
    override fun onStart() {
        try { runChecks() } catch (e: Throwable) {
            results.add("ABORT " + e.stackTraceToString().take(1200))
        }
        val passed = results.count { it.endsWith(" PASS") }
        finish(if (passed == results.size && passed > 0) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply {
                putString("summary", "passed=" + passed + " total=" + results.size)
                putString("issues",results.filterNot { it.endsWith(" PASS") }.joinToString())
            })
    }
    // Only draw the test's own blank rows into this bitmap, never the activity or a vault.
    private fun checkList(activity: Activity) {
        val state = LazyListState()
        val rows = mutableIntStateOf(60)
        val view = ui {
            ComposeView(activity).apply {
                setContent {
                    VaultKeepTheme {
                        TabLayout(mobile = true) {
                            Box(Modifier.fillMaxSize().background(Color.White).padding(horizontal = 10.dp)) {
                                ScrollableList(Modifier.fillMaxSize(), Arrangement.spacedBy(6.dp), state = state) {
                                    items(rows.intValue) { Spacer(Modifier.height(if (it % 2 == 0) 70.dp else 90.dp)) }
                                }
                            }
                        }
                    }
                }
                activity.addContentView(this, ViewGroup.LayoutParams(600, 800))
            }
        }
        try {
            fun paintedRows(): List<Int> {
                waitForIdleSync()
                SystemClock.sleep(350)
                return ui {
                    val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    try {
                        view.draw(Canvas(image))
                        // The 4 dp indicator should be centered in the outer 10 dp margin.
                        val margin = (view.resources.displayMetrics.density * 5).toInt()
                        (0 until view.height).filter { image.getPixel(view.width - margin, it) != android.graphics.Color.WHITE }
                    } finally { image.recycle() }
                }
            }
            verify("scroll_indicator_at_start") {
                val pixels = paintedRows()
                state.canScrollForward && !state.canScrollBackward && pixels.isNotEmpty() && pixels.last() < view.height / 2
            }
            ui { state.requestScrollToItem(59) }
            verify("scroll_indicator_at_end") {
                val pixels = paintedRows()
                !state.canScrollForward && state.canScrollBackward && pixels.isNotEmpty() && pixels.first() > view.height / 2
            }
            ui { rows.intValue = 1 }
            verify("scroll_indicator_hidden_when_short") {
                paintedRows().isEmpty() && !state.canScrollForward && !state.canScrollBackward
            }
        } finally {
            ui { (view.parent as? ViewGroup)?.removeView(view); view.disposeComposition() }
        }
    }
    // Synthetic content only. Do not capture the secure activity or any vault data.
    private fun checkStatusBar(activity: Activity) {
        val window = activity.window
        val theme = mutableStateOf(ThemePreference.LIGHT)
        val locked = mutableStateOf(false)
        var contentTop = -1
        val view = ui {
            ComposeView(activity).apply {
                setContent {
                    AndroidWindowFrame(window, theme.value, locked.value) {
                        Box(Modifier.fillMaxSize().onGloballyPositioned {
                            contentTop = it.positionInRoot().y.toInt()
                        }.background(Color.Magenta))
                    }
                }
                activity.addContentView(this, ViewGroup.LayoutParams(-1, -1))
            }
        }
        try {
            fun checkFrame(pref: ThemePreference, unlock: Boolean, expected: Int): Boolean {
                ui { theme.value = pref; locked.value = unlock }
                waitForIdleSync()
                SystemClock.sleep(450)
                return ui {
                    val insets = checkNotNull(ViewCompat.getRootWindowInsets(view))
                    val height = insets.getInsets(WindowInsetsCompat.Type.statusBars() or
                        WindowInsetsCompat.Type.displayCutout()).top
                    val darkIcons = WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars
                    check(height > 0 && contentTop == height)
                    val sample = Bitmap.createBitmap(2, height + 2, Bitmap.Config.ARGB_8888)
                    try {
                        view.draw(Canvas(sample))
                        val top = sample.getPixel(1, height / 2)
                        val correctBackground = if (unlock) android.graphics.Color.red(top) in 230..248 else top == expected
                        correctBackground && sample.getPixel(1, height) == android.graphics.Color.MAGENTA &&
                            darkIcons == (pref == ThemePreference.LIGHT)
                    } finally { sample.recycle() }
                }
            }
            verify("status_bar_transparent") {
                ui { window.statusBarColor == android.graphics.Color.TRANSPARENT &&
                    (Build.VERSION.SDK_INT < 29 || !window.isStatusBarContrastEnforced) }
            }
            verify("status_bar_light_surface_and_insets") { checkFrame(ThemePreference.LIGHT, false, 0xFFFFFFFF.toInt()) }
            verify("status_bar_dark_surface_and_insets") { checkFrame(ThemePreference.DARK, false, 0xFF131C2E.toInt()) }
            verify("status_bar_unlock_gradient_and_icons") { checkFrame(ThemePreference.LIGHT, true, 0) }
        } finally {
            ui { (view.parent as? ViewGroup)?.removeView(view); view.disposeComposition() }
        }
    }
    private fun runChecks() {
        check(Build.HARDWARE in setOf("ranchu","goldfish"))
        val ctx = targetContext
        val root = File(ctx.cacheDir, "review-" + UUID.randomUUID()).apply { check(mkdir()) }
        val activity = startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        waitForIdleSync()
        var backupTarget: File? = null
        var cancelBackup = true
        val android = ui { AndroidPlatformBridge(activity, { _, _ -> }, { name, done ->
            val destination = File(root, "external-$name")
            if (cancelBackup) done(null) else {
                backupTarget = destination
                done(Uri.fromFile(destination))
            }
        }, { _, _ -> }) }
        val platform = object : PlatformBridge by android {
            override fun defaultAppDataDir() = root
        }
        val model = ui { VaultAppController(platform) }
        val secret = UUID.randomUUID().toString()
        val pwd = "r7!Yq2"
        val memory = InMemorySessionVault
        fun settle() {
            val end = SystemClock.elapsedRealtime() + 45000
            while (ui { model.isBusy }) {
                check(SystemClock.elapsedRealtime() < end)
                SystemClock.sleep(100)
            }
            waitForIdleSync()
        }
        try {
            verify("main_activity_secure_flag") { ui { activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 } }
            checkStatusBar(activity)
            checkList(activity)
            val encrypted = android.protectLocalSecret(secret)
            verify("android_keystore_roundtrip") { encrypted.startsWith("enc:v1:") && !encrypted.contains(secret) && android.unprotectLocalSecret(encrypted) == secret }
            verify("modified_local_ciphertext_rejected") {
                val changed = encrypted.replaceRange(12,13, if (encrypted[12]=='a') "b" else "a")
                android.unprotectLocalSecret(changed).isEmpty()
            }
            val cm = ctx.getSystemService(ClipboardManager::class.java)
            fun awaitFocus(expected: Boolean) {
                val end = SystemClock.elapsedRealtime() + 15000
                while (ui { activity.hasWindowFocus() } != expected) {
                    check(SystemClock.elapsedRealtime() < end) { "Invalid focus, check the emulator window" }
                    SystemClock.sleep(150)
                }
            }
            awaitFocus(true)
            ui { android.copyToClipboard("test", secret, true, 2) }
            fun clipboard() = ui { cm.primaryClip?.getItemAt(0)?.text?.toString() }
            verify("sensitive_clipboard_flag") { clipboard()==secret && cm.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE)==true }
            ui { cm.setPrimaryClip(ClipData.newPlainText("other","other text")) }
            SystemClock.sleep(2400)
            verify("clipboard_preserves_newer_copy") { clipboard()=="other text" }
            ui { android.copyToClipboard("test", secret, true, 1) }
            SystemClock.sleep(1550)
            verify("clipboard_expiry") { clipboard()==null && ui { activity.hasWindowFocus() } }
            ui { android.copyToClipboard("test",secret,true,3) }
            check(clipboard() == secret)
            ui { activity.moveTaskToBack(true) }
            awaitFocus(false)
            SystemClock.sleep(3800)
            check(ui { !activity.hasWindowFocus() })
            ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            awaitFocus(true)
            verify("background_clipboard_expiry") { clipboard()!=secret }
            ui { android.clearClipboardNow() }
            ui { model.generateUniqueKeyFile("cancel") }
            waitForIdleSync()
            verify("cancelled_backup_keeps_binding") { ui { model.selectedKeyFile == null } }
            ui { cancelBackup = false; model.generateUniqueKeyFile("first") }
            val timeout = SystemClock.elapsedRealtime() + 15000
            while (ui { model.selectedKeyFile == null } && SystemClock.elapsedRealtime() < timeout) SystemClock.sleep(100)
            val key = checkNotNull(model.selectedKeyFile)
            ui { model.createNewVault("Test", "r7!Yq") }
            verify("five_character_master_rejected") {
                ui { !model.isBusy && !model.isUnlocked && model.unlockError?.contains("6") == true }
            }
            ui { model.createNewVault("我的私人密码库", pwd) }
            settle()
            verify("create_with_key") { model.isUnlocked && key.isFile && model.currentVaultFile.isFile }
            // Exercise the real activity with a newly created empty test vault only.
            fun secure() = ui { activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }
            fun savedProtection() = AppPreferencesStore(File(root, "preferences.json"), platform).load().screenCaptureProtection
            ui {
                model.activeTab = MainTab.AUTHENTICATOR
                model.updateTheme(ThemePreference.LIGHT)
                model.dismissSnackbar()
                activity.setContent { activity.MainWindow(model) }
            }
            waitForIdleSync()
            SystemClock.sleep(850)
            verify("capture_protected_default") { secure() && model.preferences.screenCaptureProtection && savedProtection() }
            try {
                ui { model.updateScreenCaptureProtection(false) }
                waitForIdleSync()
                SystemClock.sleep(800)
                verify("capture_opt_out_immediate_and_persisted") { !secure() && !savedProtection() }
                if (preview) {
                    val fixtureIds = mutableSetOf<String>()
                    fun capture(name: String, tab: MainTab = MainTab.AUTHENTICATOR): Boolean {
                        check(!secure() && ui { activity.hasWindowFocus() && model.isUnlocked &&
                            model.activeTab == tab && model.vaultData?.entries?.map { it.uuid }?.toSet() == fixtureIds })
                        val image = checkNotNull(uiAutomation.takeScreenshot())
                        try {
                            return File(ctx.cacheDir, name).outputStream().use {
                                image.compress(Bitmap.CompressFormat.PNG, 100, it)
                            }
                        } finally { image.recycle() }
                    }
                    verify("empty_fixture_preview") { capture("empty-2fa.png") }
                    for ((tab, fileName) in listOf(MainTab.SECURITY to "security", MainTab.MAILBOX to "mailbox")) {
                        ui { model.activeTab = tab }
                        waitForIdleSync()
                        SystemClock.sleep(950)
                        verify("empty_${fileName}_preview") { capture("empty-$fileName.png", tab) }
                    }
                    ui { model.activeTab = MainTab.AUTHENTICATOR }
                    val narrow = mutableStateOf(true)
                    ui {
                        model.updateTheme(ThemePreference.DARK)
                        activity.setContent {
                            val density = if (narrow.value) {
                                Density(activity.resources.displayMetrics.widthPixels / 340f, 1.3f)
                            } else LocalDensity.current
                            CompositionLocalProvider(LocalDensity provides density) {
                                activity.MainWindow(model)
                            }
                        }
                    }
                    waitForIdleSync()
                    SystemClock.sleep(900)
                    verify("compact_340dp_130pct_preview") { capture("compact-2fa.png") }
                    ui { narrow.value = false; model.updateTheme(ThemePreference.LIGHT) }
                    waitForIdleSync()
                    SystemClock.sleep(750)
                    fun input(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                        if (node == null) return null
                        if (node.isEditable) return node
                        for (i in 0 until node.childCount) input(node.getChild(i))?.let { return it }
                        return null
                    }
                    fun enter(value: String): Boolean {
                        if (Build.VERSION.SDK_INT >= 33) uiAutomation.clearCache()
                        val rootNode = checkNotNull(uiAutomation.rootInActiveWindow)
                        rootNode.refresh()
                        val field = checkNotNull(input(rootNode))
                        field.refresh()
                        val result = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                        })
                        waitForIdleSync()
                        SystemClock.sleep(600)
                        return result
                    }
                    fun visible(label: String): Boolean {
                        fun matches(node: AccessibilityNodeInfo?): Boolean {
                            if (node == null) return false
                            val named = node.text?.contains(label) == true || node.contentDescription?.contains(label) == true ||
                                node.actionList.any { it.label?.contains(label) == true }
                            if (named && node.isVisibleToUser) return true
                            for (i in 0 until node.childCount) if (matches(node.getChild(i))) return true
                            return false
                        }
                        val end = SystemClock.elapsedRealtime() + 4500
                        do {
                            if (Build.VERSION.SDK_INT >= 33) uiAutomation.clearCache()
                            val rootNode = uiAutomation.rootInActiveWindow
                            rootNode?.refresh()
                            if (matches(rootNode)) return true
                            SystemClock.sleep(200)
                        } while (SystemClock.elapsedRealtime() < end)
                        return false
                    }
                    verify("mobile_2fa_quick_actions") {
                        visible("扫码添加") && visible("相册导入") && visible("迁移与导入")
                    }
                    verify("mobile_2fa_enter") { enter("JBSWY3DPEHPK3PXP") }
                    verify("mobile_2fa_autocode") { visible("下一码") }
                    verify("mobile_2fa_save_action") { visible("保存到库") }
                    verify("mobile_2fa_copy_action") { visible("复制验证码") }
                    verify("demo_2fa_preview") { capture("demo-2fa.png") }
                    verify("mobile_2fa_multi_preview") {
                        enter("Demo:JBSWY3DPEHPK3PXP\nTest:GEZDGNBVGY3TQOJQ") && visible("预览批量导入")
                    }
                    verify("mobile_2fa_clear_restores_actions") { enter("") && visible("扫码添加") }

                    // Only synthetic accounts in the disposable test vault. Never connect to a mail or sync server.
                    val group = checkNotNull(model.vaultData).rootGroupUuid
                    val accounts = listOf("studio@example.test", "travel@example.test").map { email ->
                        val cfg = MailboxAccountConfig(MailboxProvider.OUTLOOK, MailboxAuthType.MICROSOFT_OAUTH2, email)
                        VaultEntry(groupUuid = group, title = email, username = email, password = UUID.randomUUID().toString(),
                            tags = listOf("邮箱"), customFields = mapOf(VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG to
                                EntryExtensions.encodeMailboxConfig(cfg)))
                    } + listOf("工作空间", "设计手记").map { title ->
                        VaultEntry(groupUuid = group, title = title, username = "member@example.test", tags = listOf("2FA"),
                            customFields = mapOf("otp" to "otpauth://totp/Demo:member?secret=JBSWY3DPEHPK3PXP&issuer=Demo"))
                    } + listOf(VaultEntry(groupUuid = group, title = "代码仓库", username = "developer", password = "x"),
                        VaultEntry(groupUuid = group, title = "阅读清单", username = "reader", password = "y"))
                    ui { activity.setContent {} }
                    for (entry in accounts) {
                        ui { model.saveEntry(entry, true) }
                        settle()
                        fixtureIds.add(entry.uuid)
                    }
                    val initialSync = model.preferences.syncConfig
                    fun openTab(tab: MainTab, compact: Boolean = false) {
                        ui {
                            model.activeTab = tab
                            model.dismissSnackbar()
                            activity.setContent {
                                val density = if (compact) Density(activity.resources.displayMetrics.widthPixels / 340f, 1.3f)
                                    else LocalDensity.current
                                CompositionLocalProvider(LocalDensity provides density) { activity.MainWindow(model) }
                            }
                        }
                        waitForIdleSync()
                        SystemClock.sleep(900)
                    }
                    ui { model.updateSyncConfig(initialSync.copy(mode = SyncMode.LOCAL_FOLDER, syncEnabled = false)) }
                    openTab(MainTab.VAULT)
                    verify("vault_compact_preview") { capture("vault.png", MainTab.VAULT) }
                    verify("vault_search_and_clear") {
                        enter("studio") && ui { model.filteredEntries().singleOrNull()?.username == "studio@example.test" } &&
                            enter("") && ui { model.filteredEntries().size == accounts.size }
                    }
                    ui { model.searchQuery = ""; model.updateSyncConfig(initialSync) }
                    openTab(MainTab.MAILBOX)
                    verify("mail_compact_preview") { capture("mail.png", MainTab.MAILBOX) }
                    verify("mail_search_input") { enter("travel") }
                    verify("mail_filter_results") { visible("邮箱 1/2") && visible("travel@example.test") }
                    verify("mail_filtered_preview") { capture("mail-filtered.png", MainTab.MAILBOX) }
                    verify("mail_clear_input") { enter("") }
                    verify("mail_restore_results") {
                        visible("邮箱 2/2") && visible("studio@example.test") && visible("travel@example.test")
                    }
                    verify("mail_restored_preview") { capture("mail-restored.png", MainTab.MAILBOX) }
                    openTab(MainTab.AUTHENTICATOR)
                    verify("saved_tokens_preview") { visible("下一码") && capture("saved.png") }
                    openTab(MainTab.SECURITY)
                    verify("security_compact_preview") { capture("security.png", MainTab.SECURITY) }
                    verify("security_actions_preview") {
                        // Swipe the actual page in the test activity, not an arbitrary scrollable child.
                        val (width, height) = ui {
                            check(model.activeTab == MainTab.SECURITY && activity.hasWindowFocus())
                            activity.window.decorView.let { it.width to it.height }
                        }
                        val start = SystemClock.uptimeMillis()
                        for (step in 0..16) {
                            val action = when (step) {
                                0 -> MotionEvent.ACTION_DOWN
                                16 -> MotionEvent.ACTION_UP
                                else -> MotionEvent.ACTION_MOVE
                            }
                            ui {
                                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                                    width * 0.52f, height * (0.77f - 0.58f * step / 16f), 0)
                                event.source = InputDevice.SOURCE_TOUCHSCREEN
                                try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                            }
                            SystemClock.sleep(24)
                        }
                        waitForIdleSync()
                        SystemClock.sleep(1300)
                        capture("security-actions.png", MainTab.SECURITY) && visible("检查备份")
                    }
                    openTab(MainTab.SETTINGS)
                    verify("settings_compact_preview") { capture("settings.png", MainTab.SETTINGS) }
                    openTab(MainTab.VAULT, compact = true)
                    verify("vault_large_font_preview") { capture("vault-large.png", MainTab.VAULT) }
                    openTab(MainTab.MAILBOX, compact = true)
                    verify("mail_large_font_preview") { capture("mail-large.png", MainTab.MAILBOX) }
                    openTab(MainTab.AUTHENTICATOR, compact = true)
                    verify("saved_large_font_preview") { capture("saved-large.png") }
                }
            } finally {
                ui { model.updateScreenCaptureProtection(true) }
                waitForIdleSync()
                SystemClock.sleep(450)
            }
            verify("capture_reenabled_immediate_and_persisted") { secure() && savedProtection() }
            ui { activity.setContent {} }
            val file = model.currentVaultFile
            val vault = checkNotNull(model.vaultData)
            val item = VaultEntry(groupUuid=vault.rootGroupUuid,title="Test",url="https://review.example",username="sample",password=secret)
            ui { model.saveEntry(item, true) }
            settle()
            val repo = KdbxVaultRepository()
            val external = checkNotNull(backupTarget).readBytes()
            verify("independent_backup_verified") { external.contentEquals(key.readBytes()) }
            val approval = ui {
                backupTarget = null
                model.backupCurrentKey()
                checkNotNull(model.authenticationRequest)
            }
            verify("key_export_waits_for_auth") { ui { backupTarget == null } }
            verify("key_export_rejects_wrong_password") {
                ui { model.confirmAuthentication(approval, "wrong") != null && backupTarget == null }
            }
            SystemClock.sleep(1100)
            verify("key_export_single_use_approval") {
                ui { model.confirmAuthentication(approval, pwd) == null && model.confirmAuthentication(approval, pwd) != null }
            }
            val until = SystemClock.elapsedRealtime() + 10000
            while (ui { backupTarget?.length() } != external.size.toLong() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100)
            verify("export_existing_key_matches") { ui { backupTarget }?.readBytes()?.contentEquals(external) == true }
            val creds = VaultCredentials(pwd,external,key.name)
            val backup = file.readBytes()
            verify("persist_encrypted_entry") {
                !backup.toString(Charsets.ISO_8859_1).contains(secret) &&
                    repo.decodeBytes(backup,creds).activeEntries().single { it.uuid==item.uuid }.password==secret
            }
            fun candidates(domain:String, pkg:String = "sample.browser"):Int = ui {
                val id = EditText(activity).autofillId
                AutofillResponseHelper.buildUnlockedFillResponse(ctx,domain,pkg,emptyList(),listOf(id)).second
            }
            verify("different_domain_no_candidates") { candidates("other.example")==0 }
            verify("matching_domain_candidates") { candidates("review.example")==1 }
            verify("unverified_app_requires_confirmation_before_suggestion") { candidates("review.example","review.unverified")==0 }
            ui { model.lockVault() }
            verify("lock_clears_session_and_candidates") { !model.isUnlocked && memory.currentVault()==null && candidates("review.example")==0 }
            ui { model.unlockVault("wrong") }
            settle()
            verify("wrong_password_rejected") { !model.isUnlocked && memory.currentVault()==null }
            verify("restore_missing_key_rejected") { runCatching { repo.decodeBytes(backup,VaultCredentials(pwd)) }.isFailure }
            verify("restore_wrong_key_rejected") { runCatching { repo.decodeBytes(backup,VaultCredentials(pwd,KeyFileGenerator.generateKeyFileXmlBytes())) }.isFailure }
            verify("restore_with_saved_key") { repo.decodeBytes(backup,creds).rootGroupUuid==vault.rootGroupUuid }
            ui { model.unlockVault(pwd) }
            settle()
            verify("unlock_restores_entry") { model.isUnlocked && model.vaultData?.activeEntries()?.any { it.password==secret }==true }
            val store = PendingAutofillSaveStore
            val payload = InMemorySessionVault.AutoSavePayload("synthetic",item.url,null,item.username,secret)
            val invalid = store.put(payload,file,key)
            verify("pending_save_rejects_other_vault") { store.peek(invalid,File(root,"second.kdbx"),key)==null }
            val nonce = store.put(payload,file,key)
            verify("pending_save_single_commit") {
                val claim = checkNotNull(store.claimForCommit(nonce,file.path,key.path))
                store.claimForCommit(nonce,file.path,key.path)==null && store.finalizeCommit(nonce,claim.claimToken) && store.peek(nonce,file,key)==null
            }
            ui { model.generateUniqueKeyFile("second") }
            val selected = checkNotNull(model.selectedKeyFile)
            verify("settings_generate_preserves_binding") { selected.canonicalFile==key.canonicalFile && model.isUnlocked }
            if (model.isUnlocked) ui { model.lockVault() }
            ui { model.unlockVault(pwd) }
            settle()
            verify("reopen_after_settings_generate") { model.isUnlocked }
            ui { model.selectKeyFile(key); model.unlockVault(pwd) }
            settle()
            verify("recover_by_reselecting_original_key") { model.isUnlocked && model.vaultData?.activeEntries()?.any { it.password==secret }==true }
            val weak = VaultEntry(groupUuid=vault.rootGroupUuid, title="Weak fixture", password="x")
            ui { model.saveEntry(weak, true) }
            settle()
            verify("ignore_risk_keeps_score") {
                ui {
                    val report = checkNotNull(model.auditReport)
                    val issue = report.issues.first { it.entryUuid == weak.uuid }
                    model.setIssueIgnored(issue, true)
                    model.ignoredSecurityIssues() == setOf(issue) && model.auditReport == report
                }
            }
            ui { model.lockVault(); model.unlockVault(pwd) }
            settle()
            verify("restore_risk_after_reopen") {
                ui {
                    val issue = model.ignoredSecurityIssues().single()
                    model.setIssueIgnored(issue, false)
                    model.ignoredSecurityIssues().isEmpty() &&
                        model.auditReport?.issues?.contains(issue) == true
                }
            }
            // Isolated, encrypted cache files. Reproduce password-only -> password + key
            // on 2.2.8, which used to leave the remote on the old credentials.
            val beforeConfig = model.preferences.syncConfig
            val folder = File(root, "migration").apply { mkdirs() }
            val remote = File(folder, "remote.kdbx")
            val cfg = beforeConfig.copy(mode = SyncMode.LOCAL_FOLDER, syncEnabled = false,
                localFolderPath = folder.absolutePath, remoteFileName = remote.name,
                autoSyncOnSave = false, autoPullOnUnlock = false)
            fun change(run: ((Boolean, String) -> Unit) -> Unit): Boolean {
                val result = java.util.concurrent.atomic.AtomicReference<Boolean?>()
                ui { run { ok, _ -> result.set(ok) } }
                settle()
                return result.get() == true
            }
            val oldPassword = "MobileSynthetic#2026"
            val newPassword = "MobileChanged#2026"
            ui { check(model.updateSyncConfig(cfg)) }
            verify("migration_prepare_password_only") {
                change { model.changeMasterCredentials(pwd, oldPassword, null, false, onResult = it) } &&
                    model.selectedKeyFile == null && repo.loadFromFile(model.currentVaultFile, VaultCredentials(oldPassword)).rootGroupUuid == vault.rootGroupUuid
            }
            val original = model.currentVaultFile.readBytes()
            remote.writeBytes(original)
            val migratedKey = KeyFileGenerator.generateUniqueKeyFile(root, "changed").first
            val newCreds = VaultCredentials(newPassword, migratedKey.readBytes(), migratedKey.name)
            verify("migration_local_only_with_key") {
                change { model.changeMasterCredentials(oldPassword, newPassword, migratedKey, false, onResult = it) } &&
                    model.pendingLocalUploadCount > 0 && original.contentEquals(remote.readBytes())
            }
            val rotated = model.currentVaultFile.readBytes()
            verify("migration_respects_sync_off") {
                !change { model.repairCredentialSync(newPassword, oldPassword, null, it) } && original.contentEquals(remote.readBytes())
            }
            ui { check(model.updateSyncConfig(cfg.copy(syncEnabled = true))) }
            verify("migration_wrong_previous_rejected") {
                !change { model.repairCredentialSync(newPassword, "incorrect", null, it) } &&
                    original.contentEquals(remote.readBytes()) && rotated.contentEquals(model.currentVaultFile.readBytes())
            }
            verify("migration_repair_without_data_changes") {
                change { model.repairCredentialSync(newPassword, oldPassword, null, it) } &&
                    model.pendingLocalUploadCount == 0 && rotated.contentEquals(remote.readBytes()) &&
                    rotated.contentEquals(model.currentVaultFile.readBytes()) &&
                    repo.loadFromFile(remote, newCreds).activeEntries().any { it.password == secret }
            }
            ui { model.lockVault(); model.unlockVault(newPassword) }
            settle()
            verify("migration_reopen_and_sync") {
                ui { model.syncNow() }
                settle()
                model.isUnlocked && model.pendingLocalUploadCount == 0 && rotated.contentEquals(remote.readBytes())
            }
            verify("migration_online_change") {
                change { model.changeMasterCredentials(newPassword, pwd, key, false, onResult = it) } &&
                    model.pendingLocalUploadCount == 0 &&
                    model.currentVaultFile.readBytes().contentEquals(remote.readBytes()) &&
                    repo.loadFromFile(remote, creds).activeEntries().any { it.password == secret }
            }
            ui { model.updateSyncConfig(beforeConfig) }
            ui { model.updateAutoLockSeconds(1); model.recordUserActivity() }
            SystemClock.sleep(1450)
            ui { model.checkAutoLockTimeout() }
            verify("idle_lock_clears_vault") { !model.isUnlocked && !memory.isUnlocked() }
        } finally {
            ui { model.lockVault(); activity.finish() }
            if (root.canonicalFile.parentFile == ctx.cacheDir.canonicalFile && root.name.startsWith("review-")) root.deleteRecursively()
        }
    }
}
