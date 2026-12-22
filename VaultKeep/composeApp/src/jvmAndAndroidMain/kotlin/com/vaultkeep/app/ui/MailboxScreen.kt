package com.vaultkeep.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.roundToInt
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.core.mail.MailFolder
import com.vaultkeep.core.mail.MailMessage
import com.vaultkeep.core.mail.MailRouteMode
import java.time.LocalDate
import java.time.ZoneId
import com.vaultkeep.core.mail.MailboxAccountConfig
import com.vaultkeep.core.mail.MailboxAuthType
import com.vaultkeep.core.mail.MailboxImporter
import com.vaultkeep.core.mail.MailboxProvider
import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.VaultEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class MailboxGroup(val label: String) {
    ALL("全部"),
    OUTLOOK("Outlook"),
    HOTMAIL("Hotmail"),
    ICLOUD("iCloud"),
    OTHER("其他");

    fun matches(entry: VaultEntry): Boolean {
        if (this == ALL) return true
        val config = EntryExtensions.parseMailboxConfig(entry) ?: return this == OTHER
        return when (this) {
            OUTLOOK -> config.provider == MailboxProvider.OUTLOOK
            HOTMAIL -> config.provider == MailboxProvider.HOTMAIL
            ICLOUD -> config.provider == MailboxProvider.ICLOUD
            OTHER -> config.provider == MailboxProvider.GENERIC_IMAP
            ALL -> true
        }
    }
}

private data class MailboxDraft(
    val uuid: String? = null,
    val email: String = "",
    val password: String = "",
    val provider: MailboxProvider = MailboxProvider.OUTLOOK,
    val authType: MailboxAuthType = MailboxAuthType.MICROSOFT_OAUTH2,
    val clientId: String = "",
    val refreshToken: String = "",
    val imapHost: String = "",
    val imapPort: String = "993",
    val aliasFilter: String = ""
)

private fun draftFrom(entry: VaultEntry): MailboxDraft {
    val cfg: MailboxAccountConfig? = EntryExtensions.parseMailboxConfig(entry)
    return MailboxDraft(
        uuid = entry.uuid,
        email = cfg?.email ?: entry.username,
        password = entry.password,
        provider = cfg?.provider ?: MailboxProvider.OUTLOOK,
        authType = cfg?.authType ?: MailboxAuthType.MICROSOFT_OAUTH2,
        clientId = cfg?.clientId.orEmpty(),
        refreshToken = cfg?.refreshToken.orEmpty(),
        imapHost = cfg?.imapHost.orEmpty(),
        imapPort = (cfg?.imapPort ?: 993).toString(),
        aliasFilter = cfg?.aliasFilter.orEmpty()
    )
}

/**
 * 跨端「邮箱取件助手」：严格使用 MaterialTheme.colorScheme 与 VaultDesignTokens，
 * 支持宽屏三栏 / 中等两栏 / 窄屏三步单栏三档自适应，绝不裁切按钮。
 */
@Composable
fun MailboxScreen(
    controller: VaultAppController,
    onOpenLinkedEntry: (VaultEntry) -> Unit
) {
    var rawImportText by remember { mutableStateOf("") }
    var warningsDismissed by remember { mutableStateOf(false) }
    var mailboxSearch by remember { mutableStateOf("") }
    var sortByEmail by remember { mutableStateOf(false) }
    var group by remember { mutableStateOf(MailboxGroup.ALL) }
    var mailSearch by remember { mutableStateOf("") }
    var onlyWithCode by remember { mutableStateOf(false) }
    var sender by remember { mutableStateOf("") }
    var after by remember { mutableStateOf<LocalDate?>(null) }
    var before by remember { mutableStateOf<LocalDate?>(null) }
    var showQuery by remember { mutableStateOf(false) }
    var showCache by remember { mutableStateOf(false) }
    var selectedMessageId by remember { mutableStateOf<String?>(null) }
    var detached by remember { mutableStateOf<Pair<String, String>?>(null) }
    // 0=邮箱列表页, 1=邮件列表页, 2=邮件详情页（窄屏/中等宽度使用）
    var pane by remember { mutableStateOf(0) }
    var showBulkImport by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var showEditor by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf(MailboxDraft()) }
    var showProxy by remember { mutableStateOf(false) }
    var proxyDraft by remember { mutableStateOf(controller.preferences.mailboxProxyUrl) }
    var showLimitDialog by remember { mutableStateOf(false) }
    var limitDraft by remember { mutableStateOf(controller.mailboxFetchLimit.toString()) }

    val allMailboxes = controller.mailboxEntries
    val counts = MailboxGroup.entries.associateWith { g -> allMailboxes.count { g.matches(it) } }
    val shownMailboxes = allMailboxes
        .filter { group.matches(it) }
        .filter { entry ->
            val q = mailboxSearch.trim()
            q.isEmpty() || entry.username.contains(q, ignoreCase = true) || entry.title.contains(q, ignoreCase = true)
        }
        .let { if (sortByEmail) it.sortedBy { e -> e.username.lowercase() } else it }

    val selectedUuid = controller.selectedMailboxUuid
    val selectedMailbox = allMailboxes.firstOrNull { it.uuid == selectedUuid }
    val fetchedMessages = selectedUuid?.let { controller.mailboxMessagesByUuid[it].orEmpty() }.orEmpty()
    val folder = controller.selectedMailboxFolder
    val zone = ZoneId.systemDefault()
    val fromTime = after?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: Long.MIN_VALUE
    val endTime = before?.plusDays(1)?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: Long.MAX_VALUE
    val visibleMessages = fetchedMessages
        .filter { folder == MailFolder.ALL || it.folder == folder }
        .take(controller.mailboxFetchLimit)
        .filter { it.receivedAtEpochMillis in fromTime until endTime }
        .filter { it.fromName.contains(sender, true) || it.fromAddress.contains(sender, true) }
        .filter { message ->
            val q = mailSearch.trim()
            q.isEmpty() || message.subject.contains(q, ignoreCase = true) ||
                message.fromName.contains(q, true) || message.fromAddress.contains(q, true) ||
                message.snippet.contains(q, true) || message.bodyText.contains(q, true) ||
                message.verificationCodes.any { it.contains(q, true) }
        }
        .filter { !onlyWithCode || it.hasVerificationCode }
    val selectedMessage = visibleMessages.firstOrNull { it.key == selectedMessageId } ?: visibleMessages.firstOrNull()
    val channel = selectedUuid?.let { controller.mailboxChannelByUuid[it] }.orEmpty()
    val lastFetched = selectedUuid?.let { controller.mailboxLastFetchedAtByUuid[it] }

    fun selectMailbox(uuid: String) {
        controller.selectedMailboxUuid = uuid
        selectedMessageId = null
        mailSearch = ""
        sender = ""
        after = null
        before = null
        onlyWithCode = false
        pane = 1
    }

    fun fetchSelected() {
        val uuid = controller.selectedMailboxUuid
        if (uuid == null) {
            controller.showMessage("请先选择一个邮箱账户")
            return
        }
        controller.recordUserActivity()
        controller.fetchMailboxMessages(uuid)
    }

    fun switchFolder(next: MailFolder) {
        controller.selectedMailboxFolder = next
        controller.selectedMailboxUuid?.let { uuid ->
            val cached = controller.mailboxMessagesByUuid[uuid].orEmpty()
            val hasCachedForFolder = when (next) {
                MailFolder.ALL -> cached.any { it.folder == MailFolder.INBOX } && cached.any { it.folder == MailFolder.JUNK }
                else -> cached.any { it.folder == next }
            }
            // 若该文件夹已有上次保留的缓存结果，优先直接展示，无需每次切换都重复联网拉取
            if (!hasCachedForFolder) {
                controller.fetchMailboxMessages(uuid, next, controller.mailboxFetchLimit)
            }
        }
    }

    fun applyFetchLimit(nextLimit: Int): Boolean {
        val safe = nextLimit.coerceIn(1, 200)
        if (!controller.updateMailboxFetchLimit(safe)) return false
        controller.selectedMailboxUuid?.let { uuid ->
            controller.fetchMailboxMessages(uuid, controller.selectedMailboxFolder, safe)
        }
        return true
    }

    fun openEditor(entry: VaultEntry?) {
        draft = entry?.let(::draftFrom) ?: MailboxDraft()
        showEditor = true
    }

    fun runBulkImport() {
        controller.importMailboxBulk(rawImportText) { imported, updated, _ ->
            warningsDismissed = false
            if (imported + updated > 0) {
                rawImportText = ""
                showBulkImport = false
            }
        }
    }

    @Composable
    fun MailboxPane(modifier: Modifier = Modifier) {
        MailboxListPane(
            controller = controller,
            onCache = { showCache = true },
            entries = shownMailboxes,
            totalCount = allMailboxes.size,
            group = group,
            counts = counts,
            onGroup = { group = it },
            selectedUuid = selectedUuid,
            search = mailboxSearch,
            onSearch = { mailboxSearch = it },
            sortByEmail = sortByEmail,
            onToggleSort = { sortByEmail = !sortByEmail },
            onSelect = { selectMailbox(it.uuid) },
            onCopy = { controller.copyMailboxExportLine(it) },
            onEdit = { openEditor(it) },
            onDelete = { controller.deleteMailboxEntry(it.uuid) },
            onBulkImport = { showBulkImport = true },
            onExport = { showExport = true },
            onAddManual = { openEditor(null) },
            warnings = controller.lastMailboxImportWarnings,
            warningsDismissed = warningsDismissed,
            onDismissWarnings = { warningsDismissed = true },
            showEmptyGuide = allMailboxes.isEmpty(),
            modifier = modifier
        )
    }

    @Composable
    fun MailListPaneContent(
        modifier: Modifier = Modifier,
        onBack: (() -> Unit)? = null,
        onSelectMessage: (String) -> Unit = { selectedMessageId = it }
    ) {
        MailListPane(
            controller = controller,
            mailbox = selectedMailbox,
            messages = visibleMessages,
            selectedMessageId = selectedMessage?.key,
            channel = channel,
            lastFetched = lastFetched,
            folder = folder,
            fetchLimit = controller.mailboxFetchLimit,
            mailSearch = mailSearch,
            onlyWithCode = onlyWithCode,
            onSelectMessage = { key ->
                onSelectMessage(key)
                val row = visibleMessages.firstOrNull { it.key == key }
                if (selectedUuid != null && row != null && !row.bodyLoaded) controller.fetchMailboxBody(selectedUuid, row)
            },
            onQuery = { showQuery = true },
            hasQuery = sender.isNotBlank() || after != null || before != null,
            onFetch = { fetchSelected() },
            onProxy = { proxyDraft = controller.preferences.mailboxProxyUrl; showProxy = true },
            onFolder = { switchFolder(it) },
            onLimit = { applyFetchLimit(it) },
            onOpenCustomLimit = {
                limitDraft = controller.mailboxFetchLimit.toString()
                showLimitDialog = true
            },
            onSearch = { mailSearch = it },
            onOnlyWithCode = { onlyWithCode = it },
            onBack = onBack,
            modifier = modifier
        )
    }

    @Composable
    fun MailDetailPaneContent(modifier: Modifier = Modifier, onBack: (() -> Unit)? = null) {
        MailDetailPane(
            controller = controller,
            message = selectedMessage,
            uuid = selectedUuid,
            onDetach = {
                if (selectedUuid != null && selectedMessage != null) detached = selectedUuid to selectedMessage.key
            },
            mailboxEmail = selectedMailbox?.username.orEmpty(),
            onBack = onBack,
            onOpenLinkedEntry = onOpenLinkedEntry,
            modifier = modifier
        )
    }

    detached?.let { (accountId, key) ->
        val account = allMailboxes.firstOrNull { it.uuid == accountId }
        val row = controller.mailboxMessagesByUuid[accountId]?.firstOrNull { it.key == key }
        if (account != null && row != null && controller.isUnlocked) {
            MailboxWindow({ detached = null }) {
                MailDetailPane(controller, row, account.username, { detached = null }, onOpenLinkedEntry,
                    uuid = accountId, modifier = Modifier.fillMaxSize())
            }
        } else {
            androidx.compose.runtime.LaunchedEffect(accountId, key) { detached = null }
        }
    }
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        when {
            // 宽屏：舒展三栏 —— 邮箱管理 / 邮件列表 / 邮件详情
            maxWidth >= 1000.dp -> {
                val prefs = controller.preferences
                val available = maxWidth.value - 40f
                var first by remember(prefs.mailboxAccountsWidth) { mutableStateOf(prefs.mailboxAccountsWidth.toFloat()) }
                var fraction by remember(prefs.mailboxListPercent) { mutableStateOf(prefs.mailboxListPercent / 100f) }
                val accounts = first.coerceIn(250f, minOf(540f, available - 650f))
                val rest = available - accounts
                val list = (rest * fraction).coerceIn(320f, rest - 320f)
                val persist = {
                    if (!controller.rememberMailboxLayout(first.roundToInt(), (fraction * 100).roundToInt())) {
                        first = prefs.mailboxAccountsWidth.toFloat()
                        fraction = prefs.mailboxListPercent / 100f
                    }
                }
                Row(Modifier.fillMaxSize().padding(8.dp)) {
                    MailboxPane(Modifier.width(accounts.dp).fillMaxHeight())
                    MailDivider(persist) { delta -> first = (accounts + delta).coerceIn(250f, minOf(540f, available - 650f)) }
                    MailListPaneContent(
                        modifier = Modifier.width(list.dp).fillMaxHeight(),
                        onBack = null,
                        onSelectMessage = { selectedMessageId = it }
                    )
                    MailDivider(persist) { delta ->
                        fraction = ((list + delta).coerceIn(320f, rest - 320f) / rest).coerceIn(.25f, .75f)
                    }
                    MailDetailPaneContent(Modifier.weight(1f).fillMaxHeight(), onBack = null)
                }
            }

            // 中屏：均衡两栏 —— 左侧邮箱管理（不低于 250dp）/ 右侧列表 ↔ 详情
            maxWidth >= 620.dp -> Row(
                modifier = Modifier.fillMaxSize().padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MailboxPane(Modifier.weight(0.42f).widthIn(min = 250.dp).fillMaxHeight())
                Box(modifier = Modifier.weight(0.58f).fillMaxHeight()) {
                    if (pane == 2 && selectedMessage != null) {
                        MailDetailPaneContent(Modifier.fillMaxSize(), onBack = { pane = 1 })
                    } else {
                        MailListPaneContent(
                            modifier = Modifier.fillMaxSize(),
                            onBack = null,
                            onSelectMessage = { selectedMessageId = it; pane = 2 }
                        )
                    }
                }
            }

            // 窄屏（小桌面窗口 / Android 手机）：三步单栏
            else -> when (pane) {
                0 -> MailboxPane(Modifier.fillMaxSize().padding(8.dp))
                1 -> MailListPaneContent(
                    modifier = Modifier.fillMaxSize().padding(8.dp),
                    onBack = { pane = 0 },
                    onSelectMessage = { selectedMessageId = it; pane = 2 }
                )
                else -> MailDetailPaneContent(
                    modifier = Modifier.fillMaxSize().padding(8.dp),
                    onBack = { pane = 1 }
                )
            }
        }

        if (showBulkImport) {
            BulkImportDialog(
                rawText = rawImportText,
                onRawTextChange = { rawImportText = it },
                onImport = { runBulkImport() },
                onClear = { rawImportText = "" },
                onAddManual = { showBulkImport = false; openEditor(null) },
                warnings = controller.lastMailboxImportWarnings,
                warningsDismissed = warningsDismissed,
                onDismissWarnings = { warningsDismissed = true },
                onDismiss = { showBulkImport = false }
            )
        }
        if (showExport) {
            MailboxExportDialog(
                controller = controller,
                groupLabel = group.label,
                filteredEntries = shownMailboxes,
                allEntries = allMailboxes,
                onDismiss = { showExport = false }
            )
        }
        if (showEditor) {
            MailboxEditorDialog(
                draft = draft,
                onDraftChange = { draft = it },
                onCopyField = { label, value, sensitive ->
                    if (value.isNotBlank()) {
                        controller.copySecret(label, value, isSensitive = sensitive)
                    } else {
                        controller.showMessage("$label 为空，无法复制")
                    }
                },
                onCopyFullLine = { currentDraft ->
                    val cfg = MailboxAccountConfig(
                        provider = currentDraft.provider,
                        authType = currentDraft.authType,
                        email = currentDraft.email.trim(),
                        clientId = currentDraft.clientId.trim(),
                        refreshToken = currentDraft.refreshToken.trim(),
                        imapHost = currentDraft.imapHost.trim(),
                        imapPort = currentDraft.imapPort.toIntOrNull() ?: 993,
                        aliasFilter = currentDraft.aliasFilter.trim()
                    )
                    val line = MailboxImporter.formatExportLine(currentDraft.email, currentDraft.password, cfg)
                    if (line.isNotBlank()) {
                        controller.copySecret("邮箱整行配置", line, isSensitive = true)
                    } else {
                        controller.showMessage("请先填写邮箱地址")
                    }
                },
                onDismiss = { showEditor = false },
                onSave = { savedDraft ->
                    controller.saveManualMailbox(
                        email = savedDraft.email,
                        password = savedDraft.password,
                        provider = savedDraft.provider,
                        authType = savedDraft.authType,
                        clientId = savedDraft.clientId,
                        refreshToken = savedDraft.refreshToken,
                        imapHost = savedDraft.imapHost,
                        imapPort = savedDraft.imapPort.toIntOrNull() ?: 993,
                        aliasFilter = savedDraft.aliasFilter,
                        existingUuid = savedDraft.uuid
                    ) { ok, _ -> if (ok) showEditor = false }
                }
            )
        }
        if (showQuery) {
            MailQueryDialog(sender, after, before, { showQuery = false }) { from, start, end ->
                sender = from
                after = start
                before = end
                showQuery = false
            }
        }
        if (showCache) {
            MailCacheDialog(controller, selectedMailbox) { showCache = false }
        }
        if (showProxy) {
            ProxyDialog(
                value = proxyDraft,
                onValueChange = { proxyDraft = it },
                onDismiss = { showProxy = false },
                onSave = { if (controller.updateMailboxProxyUrl(it)) showProxy = false }
            )
        }
        if (showLimitDialog) {
            FetchLimitDialog(
                currentLimit = controller.mailboxFetchLimit,
                draftText = limitDraft,
                onDraftChange = { input -> limitDraft = input.filter { it.isDigit() }.take(3) },
                onPickPreset = { preset ->
                    if (applyFetchLimit(preset)) showLimitDialog = false
                },
                onDismiss = { showLimitDialog = false },
                onConfirm = {
                    val parsed = limitDraft.toIntOrNull()
                    if (parsed == null || parsed !in 1..200) {
                        controller.showMessage("请输入 1～200 之间的邮件数量")
                    } else {
                        if (applyFetchLimit(parsed)) showLimitDialog = false
                    }
                }
            )
        }
    }
}

// -------------------------------------------------------------------------------------------------

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface
    )
}

@Composable
private fun MailCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surface, VaultDesignTokens.CardShape)
            .border(1.dp, VaultDesignTokens.cardBorderColor(), VaultDesignTokens.CardShape)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        content = content
    )
}

/** 单行分组筛选胶囊：横向可滚动，不再单独占一列。 */
@Composable
private fun GroupPill(
    item: MailboxGroup,
    selected: Boolean,
    count: Int,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = VaultDesignTokens.PillShape,
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f) else VaultDesignTokens.cardBorderColor()
        )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = item.label,
                style = MaterialTheme.typography.labelMedium,
                fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = "$count",
                style = MaterialTheme.typography.labelSmall,
                fontSize = 11.sp,
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

/** 导入警告：在邮箱列表顶部以紧凑可关闭提示条呈现，不再常驻占满左侧高度。 */
@Composable
private fun ImportWarningsBanner(
    warnings: List<String>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (warnings.isNotEmpty()) {
        Surface(
            shape = VaultDesignTokens.PillShape,
            color = MaterialTheme.colorScheme.errorContainer,
            border = BorderStrokeSafe(),
            modifier = modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = warnings.take(2).joinToString("；"),
                    style = MaterialTheme.typography.labelSmall,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(22.dp)) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "关闭导入提醒",
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(13.dp)
                    )
                }
            }
        }
    }
}

/** 首次空状态：在邮箱列表内部直接给出快速引导，避免空屏。 */
@Composable
private fun EmptyMailboxGuide(onBulkImport: () -> Unit, onAddManual: () -> Unit) {
    Surface(
        shape = VaultDesignTokens.CardShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        border = VaultDesignTokens.cardBorderStroke(),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                Icons.Default.Email,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(30.dp)
            )
            Text(
                "还没有邮箱账户",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Text(
                text = "批量粘贴导入，或手动添加一个邮箱，按需获取验证码邮件",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                textAlign = TextAlign.Center
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onBulkImport,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("批量导入", fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = onAddManual,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("手动添加", fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

/** 批量导入模态弹窗：释放常驻垂直空间，同时保留多行粘贴、识别导入、清空与警告提示。 */
@Composable
private fun BulkImportDialog(
    rawText: String,
    onRawTextChange: (String) -> Unit,
    onImport: () -> Unit,
    onClear: () -> Unit,
    onAddManual: () -> Unit,
    warnings: List<String>,
    warningsDismissed: Boolean,
    onDismissWarnings: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("批量导入邮箱") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "每行一个：Outlook / Hotmail 填「邮箱----密码----Client ID----Refresh Token」；iCloud / IMAP 填「邮箱----App 专用密码」",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = rawText,
                    onValueChange = onRawTextChange,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                    minLines = 5,
                    maxLines = 8,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                    placeholder = {
                        Text(
                            text = "Outlook: email----password----client-id----refresh-token\n或 iCloud: email----App专用密码",
                            style = MaterialTheme.typography.bodySmall,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    shape = VaultDesignTokens.InputShape
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = onClear,
                        modifier = Modifier.weight(0.4f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text("清空", fontSize = 12.sp, maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = onAddManual,
                        modifier = Modifier.weight(0.6f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(3.dp))
                        Text("手动添加", fontSize = 12.sp, maxLines = 1, softWrap = false)
                    }
                }
                if (warnings.isNotEmpty() && !warningsDismissed) {
                    Surface(
                        shape = VaultDesignTokens.PillShape,
                        color = MaterialTheme.colorScheme.errorContainer,
                        border = BorderStrokeSafe(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                warnings.take(4).forEach { warning ->
                                    Text(
                                        text = warning,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                            IconButton(onClick = onDismissWarnings, modifier = Modifier.size(24.dp)) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "关闭导入提醒",
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onImport) { Text("识别导入") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}

@Composable
private fun BorderStrokeSafe() = androidx.compose.foundation.BorderStroke(
    1.dp,
    MaterialTheme.colorScheme.error.copy(alpha = 0.25f)
)

/** 紧凑邮箱管理面板：标题 + 单行分组 + 搜索/排序同行 + 占满剩余高度的列表。 */
@Composable
private fun MailboxListPane(
    controller: VaultAppController,
    onCache: () -> Unit,
    entries: List<VaultEntry>,
    totalCount: Int,
    group: MailboxGroup,
    counts: Map<MailboxGroup, Int>,
    onGroup: (MailboxGroup) -> Unit,
    selectedUuid: String?,
    search: String,
    onSearch: (String) -> Unit,
    sortByEmail: Boolean,
    onToggleSort: () -> Unit,
    onSelect: (VaultEntry) -> Unit,
    onCopy: (VaultEntry) -> Unit,
    onEdit: (VaultEntry) -> Unit,
    onDelete: (VaultEntry) -> Unit,
    onBulkImport: () -> Unit,
    onExport: () -> Unit,
    onAddManual: () -> Unit,
    warnings: List<String>,
    warningsDismissed: Boolean,
    onDismissWarnings: () -> Unit,
    showEmptyGuide: Boolean,
    modifier: Modifier = Modifier
) {
    MailCard(modifier = modifier) {
        val mobile = mobileLayout
        val action = if (mobile) Modifier.size(36.dp) else Modifier
        var toolsOpen by remember { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("邮箱 ${entries.size}/$totalCount", style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            IconButton(
                modifier = action,
                enabled = entries.isNotEmpty() && controller.mailboxBatchStatus.isEmpty(),
                onClick = { controller.fetchMailboxGroup(entries.map { it.uuid }) }
            ) { Icon(Icons.Default.Refresh, "刷新本组", Modifier.size(20.dp)) }
            TextButton(onClick = onAddManual, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Icon(Icons.Default.Add, null, Modifier.size(17.dp))
                Text("添加")
            }
            Box {
                IconButton(modifier = action, onClick = { toolsOpen = true }) {
                    Icon(Icons.Default.MoreVert, "导入、导出与缓存管理", Modifier.size(20.dp))
                }
                DropdownMenu(expanded = toolsOpen, onDismissRequest = { toolsOpen = false }) {
                    DropdownMenuItem(text = { Text("批量导入") }, onClick = { toolsOpen = false; onBulkImport() })
                    DropdownMenuItem(text = { Text("导出") }, enabled = totalCount > 0,
                        onClick = { toolsOpen = false; onExport() })
                    DropdownMenuItem(text = { Text("缓存管理") }, onClick = { toolsOpen = false; onCache() })
                }
            }
        }
        if (controller.mailboxBatchStatus.isNotEmpty()) {
            Text(controller.mailboxBatchStatus, style = MaterialTheme.typography.labelMedium)
        }

        // 第二行：分组筛选（单行横向可滚动）
        Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            MailboxGroup.entries.forEach { item ->
                GroupPill(
                    item = item,
                    selected = group == item,
                    count = counts[item] ?: 0,
                    onClick = { onGroup(item) }
                )
                Spacer(Modifier.width(4.dp))
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (mobileLayout) MobileSearchField(search, onSearch, "搜索邮箱", Modifier.weight(1f))
            else OutlinedTextField(
                value = search,
                onValueChange = onSearch,
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall,
                leadingIcon = {
                    Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                },
                placeholder = { Text("搜索邮箱", style = MaterialTheme.typography.bodySmall) },
                shape = VaultDesignTokens.InputShape
            )
            Spacer(Modifier.width(4.dp))
            FilterChip(
                selected = sortByEmail,
                onClick = onToggleSort,
                label = {
                    Text(
                        if (sortByEmail) "按名称" else "默认",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            )
        }

        if (warnings.isNotEmpty() && !warningsDismissed) {
            ImportWarningsBanner(warnings = warnings, onDismiss = onDismissWarnings)
        }

        ScrollableList(
            modifier = Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(if (mobile) 5.dp else 6.dp)
        ) {
            if (showEmptyGuide) {
                item { EmptyMailboxGuide(onBulkImport = onBulkImport, onAddManual = onAddManual) }
            } else {
                items(entries, key = { it.uuid }) { entry ->
                    val config = EntryExtensions.parseMailboxConfig(entry)
                    val isSelected = entry.uuid == selectedUuid
                    var actionsOpen by remember { mutableStateOf(false) }
                    Surface(
                        onClick = { onSelect(entry) },
                        shape = VaultDesignTokens.InputShape,
                        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else VaultDesignTokens.softWellColor(),
                        border = BorderStrokeSafeNeutral(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(Modifier.padding(start = 10.dp, end = if (mobile) 3.dp else 0.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (mobile) 0.dp else 2.dp)) {
                                Text(entry.username, style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                when {
                                    entry.uuid in controller.fetchingMailboxUuids ->
                                        Text("取件中…", style = MaterialTheme.typography.labelSmall)
                                    entry.uuid in controller.mailboxErrorByUuid ->
                                        Text("上次取件失败", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                                    else -> Row(verticalAlignment = Alignment.CenterVertically) {
                                        ProviderBadge(config?.provider ?: MailboxProvider.GENERIC_IMAP)
                                        Spacer(Modifier.width(5.dp))
                                        Text(if (config?.authType == MailboxAuthType.MICROSOFT_OAUTH2) "OAuth2" else "IMAP",
                                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            IconButton(modifier = action, onClick = { onCopy(entry) }) {
                                Icon(Icons.Default.ContentCopy, "复制整行配置", Modifier.size(17.dp), tint = MaterialTheme.colorScheme.primary)
                            }
                            Box {
                                IconButton(modifier = action, onClick = { actionsOpen = true }) {
                                    Icon(Icons.Default.MoreVert, "邮箱操作", Modifier.size(18.dp))
                                }
                                DropdownMenu(expanded = actionsOpen, onDismissRequest = { actionsOpen = false }) {
                                    DropdownMenuItem(text = { Text("编辑邮箱") }, onClick = { actionsOpen = false; onEdit(entry) })
                                    DropdownMenuItem(text = { Text("删除邮箱", color = MaterialTheme.colorScheme.error) },
                                        onClick = { actionsOpen = false; onDelete(entry) })
                                }
                            }
                        }
                    }
                }
                if (entries.isEmpty()) {
                    item {
                        Text(
                            text = "没有匹配的邮箱账户",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BorderStrokeSafeNeutral() = androidx.compose.foundation.BorderStroke(
    1.dp,
    VaultDesignTokens.cardBorderColor()
)

@Composable
private fun ProviderBadge(provider: MailboxProvider) {
    Surface(
        shape = VaultDesignTokens.PillShape,
        color = when (provider) {
            MailboxProvider.OUTLOOK -> MaterialTheme.colorScheme.primaryContainer
            MailboxProvider.HOTMAIL -> MaterialTheme.colorScheme.secondaryContainer
            MailboxProvider.ICLOUD -> MaterialTheme.colorScheme.tertiaryContainer
            MailboxProvider.GENERIC_IMAP -> MaterialTheme.colorScheme.surfaceVariant
        }
    ) {
        Text(
            text = when (provider) {
                MailboxProvider.OUTLOOK -> "Outlook"
                MailboxProvider.HOTMAIL -> "Hotmail"
                MailboxProvider.ICLOUD -> "iCloud"
                MailboxProvider.GENERIC_IMAP -> "IMAP"
            },
            style = MaterialTheme.typography.labelSmall,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MailListPane(
    controller: VaultAppController,
    mailbox: VaultEntry?,
    messages: List<MailMessage>,
    selectedMessageId: String?,
    channel: String,
    lastFetched: Long?,
    folder: MailFolder,
    fetchLimit: Int,
    mailSearch: String,
    onlyWithCode: Boolean,
    onSelectMessage: (String) -> Unit,
    onQuery: () -> Unit,
    hasQuery: Boolean,
    onFetch: () -> Unit,
    onProxy: () -> Unit,
    onFolder: (MailFolder) -> Unit,
    onLimit: (Int) -> Unit,
    onOpenCustomLimit: () -> Unit,
    onSearch: (String) -> Unit,
    onOnlyWithCode: (Boolean) -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    MailCard(modifier = modifier) {
        if (onBack != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", modifier = Modifier.size(20.dp))
                }
                Text("邮件列表", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
        } else {
            SectionTitle("邮件列表")
        }
        ScrollableList(
            modifier = Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column(modifier = Modifier.fillMaxWidth().background(
                        VaultDesignTokens.softWellColor(),
                        VaultDesignTokens.PillShape
                    ).padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "当前邮箱：${mailbox?.username ?: "未选择"}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "生效通道：${channel.ifBlank { "尚未取件" }}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (lastFetched != null) {
                            Text(
                                text = "最近取件：${SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(lastFetched))}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        val route = mailbox?.let { controller.mailboxRoutes[it.uuid] }.orEmpty()
                        Text("网络 · ${MailRouteMode.of(controller.preferences.mailboxProxyUrl).label}" +
                            if (route.isEmpty()) "" else "\n上次请求 · $route", style = MaterialTheme.typography.labelSmall)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OutlinedButton(
                                onClick = onProxy,
                                modifier = Modifier.weight(0.65f).height(36.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(3.dp))
                                Text("代理", fontSize = 12.sp, maxLines = 1, softWrap = false)
                            }
                            Button(
                                onClick = onFetch,
                                modifier = Modifier.weight(1.35f).height(36.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                if (mailbox != null && mailbox.uuid in controller.fetchingMailboxUuids) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(15.dp),
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text("拉取中…", fontSize = 12.sp, maxLines = 1, softWrap = false)
                                } else {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("获取邮件", fontSize = 13.sp, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                        val error = mailbox?.uuid?.let { controller.mailboxErrorByUuid[it] }
                        if (!error.isNullOrBlank()) {
                            Text(
                                text = error,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    // 分组清晰的两行控制区：第 1 行文件夹，第 2 行内容筛选 + 可自定义拉取封数
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        MailFolder.entries.forEach { item ->
                            FilterChip(
                                selected = folder == item,
                                onClick = { onFolder(item) },
                                label = { Text(item.displayName, style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        listOf(false, true).forEach { codeOnly ->
                            FilterChip(
                                selected = onlyWithCode == codeOnly,
                                onClick = { onOnlyWithCode(codeOnly) },
                                label = {
                                    Text(
                                        text = if (codeOnly) "仅验证码" else "全部内容",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            )
                        }
                        FilterChip(
                            selected = fetchLimit == 1,
                            onClick = { onLimit(1) },
                            label = { Text("最新 1 封", style = MaterialTheme.typography.labelSmall) }
                        )
                        FilterChip(
                            selected = fetchLimit > 1,
                            onClick = onOpenCustomLimit,
                            label = {
                                Text(
                                    text = if (fetchLimit > 1) "拉取 $fetchLimit 封 ✎" else "自定义封数 ✎",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (mobileLayout) MobileSearchField(mailSearch, onSearch, "搜索邮件", Modifier.weight(1f))
                        else OutlinedTextField(
                            value = mailSearch,
                            onValueChange = onSearch,
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall,
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            placeholder = { Text("搜索邮件", style = MaterialTheme.typography.bodySmall) },
                            shape = VaultDesignTokens.InputShape
                        )
                    TextButton(onClick = onQuery) { Text(if (hasQuery) "已筛选" else "日期 / 发件人", fontSize = 12.sp) }
                    }
                    val latest = messages.firstOrNull { it.verificationCodes.isNotEmpty() }
                    if (latest != null) {
                        val code = latest.verificationCodes.first()
                        Surface(
                            onClick = { controller.copyMailboxVerificationCode(code) },
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = VaultDesignTokens.CardShape, modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(10.dp)) {
                                Text("复制最新验证码   $code", fontWeight = FontWeight.Bold)
                                Text("${latest.fromAddress} · ${latest.receivedAtText}", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
            items(messages, key = { it.key }) { message ->
                Surface(
                    onClick = { onSelectMessage(message.key) },
                    shape = VaultDesignTokens.PillShape,
                    color = if (message.key == selectedMessageId) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStrokeSafeNeutral(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                        Text(
                            text = message.subject.ifBlank { "（无主题）" },
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = "${message.fromName} ${message.fromAddress} · ${message.receivedAtText}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = message.snippet,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (message.hasVerificationCode) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                message.verificationCodes.take(3).forEach { code ->
                                    Surface(
                                        shape = VaultDesignTokens.PillShape,
                                        color = MaterialTheme.colorScheme.tertiaryContainer
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = code,
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                letterSpacing = 1.sp
                                            )
                                            IconButton(
                                                onClick = { controller.copyMailboxVerificationCode(code) },
                                                modifier = Modifier.size(26.dp)
                                            ) {
                                                Icon(
                                                    Icons.Default.ContentCopy,
                                                    contentDescription = "复制验证码",
                                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                                    modifier = Modifier.size(15.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (messages.isEmpty()) {
                item {
                    Text(
                        text = "暂无邮件，点击「获取邮件」按需拉取",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun MailDetailPane(
    controller: VaultAppController,
    message: MailMessage?,
    mailboxEmail: String,
    onBack: (() -> Unit)?,
    onOpenLinkedEntry: (VaultEntry) -> Unit,
    uuid: String?,
    onDetach: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    MailCard(modifier = modifier) {
        if (onBack != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", modifier = Modifier.size(20.dp))
                }
                Text("邮件详情", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
        } else {
            SectionTitle("邮件详情")
        }
        Surface(
            shape = VaultDesignTokens.PillShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                Text(
                    text = "纯文本阅读 · 不加载远程图片与脚本",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
        }
        if (message == null) {
            Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Default.Email,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(40.dp)
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "从左侧选择一封邮件查看详情",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            return@MailCard
        }
        var zoom by remember { mutableStateOf(16) }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { zoom -= 2 }, enabled = zoom > 12) { Text("A−") }
            TextButton(onClick = { zoom = 16 }) { Text("${zoom * 100 / 16}%") }
            TextButton(onClick = { zoom += 2 }, enabled = zoom < 32) { Text("A+") }
            if (onDetach != null) TextButton(onClick = onDetach) { Text("独立窗口") }
            TextButton(onClick = { controller.copySecret("邮件主题", message.subject) }) { Text("复制主题") }
            TextButton(onClick = { controller.copySecret("发件人", message.fromAddress) }) { Text("复制发件人") }
        }
        Column(modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
            Text(
                text = message.subject.ifBlank { "（无主题）" },
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(6.dp))
            DetailLine("发件人", "${message.fromName} <${message.fromAddress}>")
            DetailLine("收件人", message.toAddresses.joinToString("、"))
            DetailLine("接收时间", message.receivedAtText)
            Spacer(Modifier.height(10.dp))
            if (message.verificationCodes.isNotEmpty()) {
                Surface(
                    shape = VaultDesignTokens.CardShape,
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "提取到的验证码",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                        message.verificationCodes.forEach { code ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = code,
                                    style = MaterialTheme.typography.headlineMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    letterSpacing = 2.sp
                                )
                                IconButton(onClick = { controller.copyMailboxVerificationCode(code) }) {
                                    Icon(
                                        Icons.Default.ContentCopy,
                                        contentDescription = "复制验证码",
                                        tint = MaterialTheme.colorScheme.onTertiaryContainer
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
            HorizontalDivider(thickness = 1.dp, color = VaultDesignTokens.cardBorderColor())
            Spacer(Modifier.height(8.dp))
            if (!message.bodyLoaded && uuid != null) {
                Button(onClick = { controller.fetchMailboxBody(uuid, message) },
                    enabled = uuid !in controller.fetchingMailboxUuids) {
                    Text(if (uuid in controller.fetchingMailboxUuids) "正在读取…" else "读取完整正文")
                }
                controller.mailboxErrorByUuid[uuid]?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } else {
                TextButton(onClick = { controller.copySecret("邮件正文", message.bodyText.ifBlank { message.snippet }) }) {
                    Text("复制正文")
                }
            }
            SelectionContainer {
                Text(
                    text = message.bodyText.ifBlank { message.snippet },
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = zoom.sp, lineHeight = (zoom + 8).sp),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Spacer(Modifier.height(12.dp))
            val linked = if (mailboxEmail.isBlank()) emptyList() else controller.linkedVaultEntriesForEmail(mailboxEmail)
            if (linked.isNotEmpty()) {
                SectionTitle("密码库关联账号")
                Spacer(Modifier.height(6.dp))
                Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    linked.forEach { entry ->
                        Surface(
                            onClick = { onOpenLinkedEntry(entry) },
                            shape = VaultDesignTokens.PillShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.padding(end = 6.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.Email,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    text = entry.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "$label：",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(56.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

// -------------------------------------------------------------------------------------------------

@Composable
private fun MailboxEditorDialog(
    draft: MailboxDraft,
    onDraftChange: (MailboxDraft) -> Unit,
    onCopyField: (label: String, value: String, sensitive: Boolean) -> Unit,
    onCopyFullLine: (MailboxDraft) -> Unit,
    onDismiss: () -> Unit,
    onSave: (MailboxDraft) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (draft.uuid == null) "手动添加邮箱" else "查看与编辑邮箱") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SectionTitle("服务商")
                Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                    MailboxProvider.entries.forEach { provider ->
                        FilterChip(
                            selected = draft.provider == provider,
                            onClick = { onDraftChange(draft.copy(provider = provider)) },
                            label = { Text(provider.displayName, style = MaterialTheme.typography.labelMedium) },
                            modifier = Modifier.padding(end = 4.dp)
                        )
                    }
                }
                SectionTitle("认证方式")
                Row {
                    FilterChip(
                        selected = draft.authType == MailboxAuthType.MICROSOFT_OAUTH2,
                        onClick = { onDraftChange(draft.copy(authType = MailboxAuthType.MICROSOFT_OAUTH2)) },
                        label = { Text("微软 OAuth2 令牌", style = MaterialTheme.typography.labelMedium) },
                        modifier = Modifier.padding(end = 4.dp)
                    )
                    FilterChip(
                        selected = draft.authType == MailboxAuthType.IMAP_PASSWORD,
                        onClick = { onDraftChange(draft.copy(authType = MailboxAuthType.IMAP_PASSWORD)) },
                        label = { Text("IMAP 密码", style = MaterialTheme.typography.labelMedium) }
                    )
                }
                DialogField(
                    label = "邮箱地址",
                    value = draft.email,
                    onCopy = { onCopyField("邮箱地址", draft.email, false) }
                ) { onDraftChange(draft.copy(email = it)) }
                DialogField(
                    label = "密码 / App 专用密码",
                    value = draft.password,
                    password = true,
                    onCopy = { onCopyField("邮箱密码", draft.password, true) }
                ) {
                    onDraftChange(draft.copy(password = it))
                }
                if (draft.authType == MailboxAuthType.MICROSOFT_OAUTH2) {
                    DialogField(
                        label = "Client ID",
                        value = draft.clientId,
                        onCopy = { onCopyField("Client ID", draft.clientId, false) }
                    ) { onDraftChange(draft.copy(clientId = it)) }
                    DialogField(
                        label = "Refresh Token",
                        value = draft.refreshToken,
                        password = true,
                        onCopy = { onCopyField("Refresh Token", draft.refreshToken, true) }
                    ) {
                        onDraftChange(draft.copy(refreshToken = it))
                    }
                }
                DialogField("IMAP 主机", draft.imapHost) { onDraftChange(draft.copy(imapHost = it)) }
                DialogField("IMAP 端口", draft.imapPort) { onDraftChange(draft.copy(imapPort = it)) }
                DialogField("别名过滤（可选）", draft.aliasFilter) { onDraftChange(draft.copy(aliasFilter = it)) }
                if (draft.email.isNotBlank()) {
                    OutlinedButton(
                        onClick = { onCopyFullLine(draft) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("一键复制整行（email----password----…）", fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(draft) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun MailboxExportDialog(
    controller: VaultAppController,
    groupLabel: String,
    filteredEntries: List<VaultEntry>,
    allEntries: List<VaultEntry>,
    onDismiss: () -> Unit
) {
    val hasFilterDiff = filteredEntries.size != allEntries.size && filteredEntries.isNotEmpty()
    var exportAll by remember { mutableStateOf(!hasFilterDiff) }
    val targets = if (exportAll) allEntries else filteredEntries
    var revealPlaintext by remember(targets) { mutableStateOf(false) }
    val previewText = remember(targets, revealPlaintext) {
        if (revealPlaintext) {
            controller.formatMailboxExportLines(targets)
        } else {
            controller.formatMailboxMaskedExportLines(targets)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("一键导出邮箱账号") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = VaultDesignTokens.PillShape,
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStrokeSafe(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "导出格式为 email----password----client-id----refresh-token（iCloud/IMAP 为对应导入格式），包含明文凭据，请妥善保管并及时清理临时文件。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (hasFilterDiff) {
                        FilterChip(
                            selected = !exportAll,
                            onClick = { exportAll = false },
                            label = { Text("当前筛选（$groupLabel · ${filteredEntries.size}）") }
                        )
                    }
                    FilterChip(
                        selected = exportAll,
                        onClick = { exportAll = true },
                        label = { Text("全部邮箱（${allEntries.size}）") }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "导出预览（共 ${targets.size} 条）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = {
                        if (revealPlaintext) revealPlaintext = false
                        else controller.requestAuthentication("查看 ${targets.size} 条明文邮箱配置") { revealPlaintext = true }
                    }) {
                        Icon(
                            imageVector = if (revealPlaintext) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(if (revealPlaintext) "隐藏明文" else "查看明文", fontSize = 12.sp)
                    }
                }
                Surface(
                    shape = VaultDesignTokens.InputShape,
                    color = VaultDesignTokens.softWellColor(),
                    border = BorderStrokeSafeNeutral(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 84.dp, max = 180.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(10.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = previewText.ifBlank { "当前没有可导出的邮箱账户" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        enabled = targets.isNotEmpty(),
                        onClick = { controller.copyMailboxExportBulk(targets) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("一键复制", maxLines = 1, softWrap = false)
                    }
                    Button(
                        enabled = targets.isNotEmpty(),
                        onClick = {
                            val prefix = if (exportAll) "vaultkeep_mailboxes_all" else "vaultkeep_mailboxes_${groupLabel}"
                            controller.exportMailboxesToTxtFile(targets, prefix)
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("导出 TXT", maxLines = 1, softWrap = false)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )
}

@Composable
private fun DialogField(
    label: String,
    value: String,
    password: Boolean = false,
    onCopy: (() -> Unit)? = null,
    onChange: (String) -> Unit
) {
    var revealed by remember(label) { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        shape = VaultDesignTokens.InputShape,
        visualTransformation = if (password && !revealed) PasswordVisualTransformation()
        else VisualTransformation.None,
        trailingIcon = if (password || onCopy != null) {
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (password) {
                        IconButton(onClick = { revealed = !revealed }, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (revealed) "隐藏 $label" else "显示 $label",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    if (onCopy != null) {
                        IconButton(onClick = onCopy, enabled = value.isNotBlank(), modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = "复制 $label",
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        } else {
            null
        }
    )
}

@Composable
private fun ProxyDialog(
    value: String,
    onValueChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var mode by remember { mutableStateOf(MailRouteMode.of(value)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("取件网络") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MailRouteMode.entries.forEach { option ->
                        FilterChip(selected = mode == option, onClick = {
                            if (option == MailRouteMode.CUSTOM && MailRouteMode.of(value) != option) onValueChange("")
                            mode = option
                        }, label = { Text(option.label) })
                    }
                }
                when (mode) {
                    MailRouteMode.AUTO -> Text("尝试系统代理，网络连接失败时可能回退直连。")
                    MailRouteMode.DIRECT -> Text("忽略系统代理，始终直连邮箱服务。")
                    MailRouteMode.CUSTOM -> {
                        Text("只使用指定代理，失败时不会直连。支持 HTTP、SOCKS5，请填写主机和端口。")
                        OutlinedTextField(value, onValueChange, singleLine = true,
                            label = { Text("代理地址") }, placeholder = { Text("http://127.0.0.1:7890") })
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = mode != MailRouteMode.CUSTOM || MailRouteMode.of(value) == mode,
                onClick = { onSave(when (mode) {
                    MailRouteMode.AUTO -> ""
                    MailRouteMode.DIRECT -> "direct"
                    MailRouteMode.CUSTOM -> value
                }) }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun MailCacheDialog(controller: VaultAppController, selected: VaultEntry?, dismiss: () -> Unit) {
    var days by remember { mutableStateOf(controller.preferences.mailboxCacheDays.toString()) }
    val parsed = days.toIntOrNull()
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("邮件缓存") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("本机加密存储，按取件时间保留。设为 0 则只保留至锁库。清理缓存不会删除邮箱配置。")
                OutlinedTextField(days, { days = it.filter(Char::isDigit).take(3) },
                    singleLine = true, label = { Text("保留天数（0–365）") })
                if (selected != null) {
                    TextButton(onClick = { controller.clearMailboxCache(selected.uuid); dismiss() }) {
                        Text("清理当前邮箱 · ${selected.username}")
                    }
                }
                TextButton(onClick = { controller.clearMailboxCache(); dismiss() }) { Text("清理当前密码库全部邮件缓存") }
            }
        },
        confirmButton = {
            TextButton(enabled = parsed != null && parsed in 0..365, onClick = {
                if (parsed != null && controller.updateMailboxCacheDays(parsed)) dismiss()
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } }
    )
}

@Composable
private fun MailQueryDialog(
    sender: String, after: LocalDate?, before: LocalDate?, dismiss: () -> Unit,
    apply: (String, LocalDate?, LocalDate?) -> Unit
) {
    var from by remember { mutableStateOf(sender) }
    var start by remember { mutableStateOf(after?.toString().orEmpty()) }
    var end by remember { mutableStateOf(before?.toString().orEmpty()) }
    val first = runCatching { LocalDate.parse(start) }.getOrNull()
    val last = runCatching { LocalDate.parse(end) }.getOrNull()
    val valid = (start.isBlank() || first != null) && (end.isBlank() || last != null) &&
        (first == null || last == null || first <= last)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("筛选已获取的邮件") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(from, { from = it }, label = { Text("发件人名称或地址") }, singleLine = true)
                OutlinedTextField(start, { start = it.take(10) }, label = { Text("开始日期 YYYY-MM-DD") }, singleLine = true)
                OutlinedTextField(end, { end = it.take(10) }, label = { Text("结束日期 YYYY-MM-DD") }, singleLine = true)
                if (!valid) Text("请检查日期格式和先后顺序", color = MaterialTheme.colorScheme.error)
                Row {
                    TextButton(onClick = { start = LocalDate.now().toString(); end = start }) { Text("今天") }
                    TextButton(onClick = { start = LocalDate.now().minusDays(6).toString(); end = LocalDate.now().toString() }) { Text("近七天") }
                    TextButton(onClick = { apply("", null, null) }) { Text("清除") }
                }
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = { apply(from.trim(), first, last) }) { Text("筛选") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } }
    )
}

@Composable
internal expect fun MailboxWindow(onClose: () -> Unit, content: @Composable () -> Unit)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FetchLimitDialog(
    currentLimit: Int,
    draftText: String,
    onDraftChange: (String) -> Unit,
    onPickPreset: (Int) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("自定义拉取邮件数量") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "可快速选择常用封数，或输入 1～200 之间任意数字（将自动记住您的偏好）：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(1, 5, 10, 20, 50, 100).forEach { preset ->
                        FilterChip(
                            selected = currentLimit == preset,
                            onClick = { onPickPreset(preset) },
                            label = { Text("$preset 封", style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }
                OutlinedTextField(
                    value = draftText,
                    onValueChange = onDraftChange,
                    label = { Text("自定义封数（1 - 200）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = VaultDesignTokens.InputShape
                )
            }
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("确定并拉取") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun MailDivider(onFinish: () -> Unit, onDrag: (Float) -> Unit) {
    val density = LocalDensity.current.density
    Box(
        Modifier.width(12.dp).fillMaxHeight().draggable(
            state = rememberDraggableState { onDrag(it / density) },
            orientation = Orientation.Horizontal,
            onDragStopped = { onFinish() }
        ), contentAlignment = Alignment.Center
    ) {
        Box(Modifier.width(3.dp).height(42.dp).background(MaterialTheme.colorScheme.outlineVariant))
    }
}
