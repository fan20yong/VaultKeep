package com.vaultkeep.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.vaultkeep.app.state.SingleEntryRecoveryMode
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.core.autofill.AutofillDiagnosticCheck
import com.vaultkeep.core.autofill.AutofillDiagnosticReport
import com.vaultkeep.core.autofill.SiteRule
import com.vaultkeep.core.autofill.SiteRuleEngine
import com.vaultkeep.core.backup.BackupSnapshotInfo
import com.vaultkeep.core.model.VaultEntry
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val uiGreen = Color(0xFF22C55E)

private val recoveryFieldOptions = listOf(
    "password" to "密码", "notes" to "备注", "username" to "账号", "url" to "网址",
    "tags" to "标签", "totp" to "2FA", "title" to "标题"
)

private val snapshotTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

private enum class SnapshotEntryState(val label: String) {
    DELETED("已删除"), DIFFERENT("有差异"), IDENTICAL("一致")
}

/**
 * 自动填充诊断与网站规则弹窗：实时诊断未填充原因，并按规范化站点键编辑、保存与总览规则。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AutofillDiagnosticsAndRulesDialog(
    controller: VaultAppController,
    initialUrl: String = "",
    onOpenEntry: (VaultEntry) -> Unit = {},
    onDismiss: () -> Unit
) {
    var urlInput by remember { mutableStateOf(initialUrl) }
    val rules = controller.preferences.siteRules
    val report = remember(urlInput, rules, controller.vaultData) {
        if (urlInput.isBlank()) null else controller.diagnoseAutofillForSite(urlInput.trim())
    }
    val entries = controller.vaultData?.entries.orEmpty()
    val matchedEntries = report?.matchedEntryUuids.orEmpty().mapNotNull { id -> entries.firstOrNull { it.uuid == id } }

    var loadedKey by remember { mutableStateOf<String?>(null) }
    var neverPromptSave by remember { mutableStateOf(false) }
    var manualFillOnly by remember { mutableStateOf(false) }
    var disableAutofill by remember { mutableStateOf(false) }
    var linkedDomainsText by remember { mutableStateOf("") }
    var preferredEntryUuid by remember { mutableStateOf("") }

    val loadRuleIntoEditor: (String, SiteRule?) -> Unit = { host, rule ->
        loadedKey = host
        neverPromptSave = rule?.neverPromptSave == true
        manualFillOnly = rule?.manualFillOnly == true
        disableAutofill = rule?.disableAutofill == true
        linkedDomainsText = rule?.linkedDomains?.joinToString(", ").orEmpty()
        preferredEntryUuid = rule?.preferredEntryUuid.orEmpty()
    }

    val activeHost = report?.normalizedHost.orEmpty()
    LaunchedEffect(activeHost, rules) {
        if (activeHost.isBlank() || loadedKey == activeHost) return@LaunchedEffect
        loadRuleIntoEditor(activeHost, rules.firstOrNull { SiteRuleEngine.normalizeSiteKey(it.siteKey) == activeHost })
    }
    val preferredTitle = entries.firstOrNull { preferredEntryUuid.isNotBlank() && it.uuid == preferredEntryUuid }?.title

    WizardDialogFrame("自动填充诊断与网站规则", "逐项定位未填充原因，并按站点固化规则", onDismiss) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                urlInput, { urlInput = it }, Modifier.weight(1f), singleLine = true,
                shape = VaultDesignTokens.InputShape,
                label = { Text("输入网站地址（如 https://example.com:8443）或 Android 包名") }
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = { controller.showMessage(report?.summary ?: "请输入要诊断的网站地址或 Android 包名") },
                enabled = urlInput.isNotBlank()
            ) { Text("立即诊断") }
        }

        if (report == null) {
            Hint("输入站点地址后将实时生成诊断报告。")
        } else {
            AutofillAnalysisCard(report, matchedEntries, preferredEntryUuid, onOpenEntry) { entry ->
                preferredEntryUuid = entry.uuid
                controller.showMessage("已将「${entry.title}」填入默认首选账号，请保存网站规则生效")
            }
            if (activeHost.isNotBlank()) {
                WellCard(spacing = 8.dp) {
                    Text("网站规则 · $activeHost", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                    RuleSwitchRow("永不提示保存", "提交表单后不再询问是否保存新账号", neverPromptSave) { neverPromptSave = it }
                    RuleSwitchRow("仅手动填充", "不自动弹出填充面板，仅在你手动选择时填充", manualFillOnly) { manualFillOnly = it }
                    RuleSwitchRow("禁止此网站/应用自动填充", "彻底禁止该站点匹配与填充", disableAutofill) { disableAutofill = it }
                    Hint("关联域名（逗号分隔，如 gist.github.com, api.github.com）")
                    OutlinedTextField(
                        linkedDomainsText, { linkedDomainsText = it }, Modifier.fillMaxWidth(),
                        singleLine = true, shape = VaultDesignTokens.InputShape
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            when {
                                preferredTitle != null -> "默认首选账号：$preferredTitle"
                                preferredEntryUuid.isBlank() -> "默认首选账号：未设置"
                                else -> "默认首选账号：该账号已不在库中"
                            },
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f)
                        )
                        if (preferredEntryUuid.isNotBlank()) TextButton(onClick = {
                            preferredEntryUuid = ""
                            controller.showMessage("已清除默认首选账号，请保存网站规则生效")
                        }) { Text("清除") }
                    }
                    Button(
                        onClick = {
                            val linked = linkedDomainsText.split(',', '，', ';', '；', ' ', '\n')
                                .map { it.trim() }.filter { it.isNotEmpty() }
                            val ok = controller.upsertSiteRule(
                                SiteRule(
                                    siteKey = activeHost, neverPromptSave = neverPromptSave, manualFillOnly = manualFillOnly,
                                    disableAutofill = disableAutofill, preferredEntryUuid = preferredEntryUuid,
                                    linkedDomains = linked
                                )
                            )
                            controller.showMessage(if (ok) "已保存网站规则：$activeHost" else "保存网站规则失败，请检查站点地址")
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("保存网站规则") }
                }
            } else {
                Hint("无法识别站点键，请检查地址格式（仅支持 http/https 或 Android 包名）。", MaterialTheme.colorScheme.error)
            }
        }

        HorizontalDivider()
        Text("已配置网站规则（${rules.size}）", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        if (rules.isEmpty()) Hint("尚未配置任何网站规则。保存上方规则后会出现在这里。")
        rules.sortedBy { it.siteKey }.forEach { rule ->
            WellCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            rule.siteKey, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Hint(siteRuleSummary(rule))
                    }
                    TextButton(onClick = {
                        loadRuleIntoEditor(rule.siteKey, rule)
                        urlInput = rule.siteKey
                        controller.showMessage("已载入网站规则：${rule.siteKey}")
                    }) { Text("载入") }
                    IconButton(onClick = {
                        val ok = controller.deleteSiteRule(rule.siteKey)
                        controller.showMessage(if (ok) "已删除网站规则：${rule.siteKey}" else "删除网站规则失败：${rule.siteKey}")
                    }) { Icon(Icons.Default.Delete, "删除规则", tint = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AutofillAnalysisCard(
    report: AutofillDiagnosticReport,
    matchedEntries: List<VaultEntry>,
    preferredEntryUuid: String,
    onOpenEntry: (VaultEntry) -> Unit,
    onSetPreferred: (VaultEntry) -> Unit
) {
    WellCard {
        Text("自动填充分析", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
        Text("当前目标：${report.targetSite}", style = MaterialTheme.typography.bodySmall)
        Text(
            "规范化键：${report.normalizedHost}", style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(report.summary, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        report.checks.forEach { check -> AutofillCheckRow(check) }

        HorizontalDivider()
        Text("匹配账号（${matchedEntries.size}）", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
        if (matchedEntries.isEmpty()) Hint("当前密匣中没有与该站点匹配的账号。")
        matchedEntries.forEach { entry ->
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        entry.title.ifBlank { "（未命名）" }, style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        listOf(entry.username.ifBlank { "（无账号）" }, entry.url).filter { it.isNotBlank() }.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    TextButton(onClick = { onOpenEntry(entry) }) { Text("打开详情") }
                    TextButton(onClick = { onSetPreferred(entry) }, enabled = entry.uuid != preferredEntryUuid) {
                        Text(if (entry.uuid == preferredEntryUuid) "默认首选" else "设为默认首选账号")
                    }
                }
            }
        }
    }
}

@Composable
private fun AutofillCheckRow(check: AutofillDiagnosticCheck) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(
            if (check.passed) "✓" else "✗", color = if (check.passed) uiGreen else MaterialTheme.colorScheme.error,
            fontWeight = FontWeight.Bold, modifier = Modifier.width(20.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(check.label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            if (!check.passed && check.detail.isNotBlank()) Hint(check.detail)
        }
    }
}

@Composable
private fun RuleSwitchRow(label: String, description: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            Hint(description)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * 单账号历史快照恢复弹窗：选择快照 → 搜索账号 → 逐字段对比并按需恢复，其余账号与墓碑保持不变。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SingleAccountBackupRecoveryDialog(
    controller: VaultAppController,
    initialSnapshot: BackupSnapshotInfo? = null,
    onDismiss: () -> Unit
) {
    val snapshots = controller.snapshots
    var selectedSnapshot by remember { mutableStateOf(initialSnapshot ?: controller.snapshots.firstOrNull()) }
    var snapshotMenuOpen by remember { mutableStateOf(false) }
    var snapshotEntries by remember { mutableStateOf<List<VaultEntry>>(emptyList()) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var selectedUuid by remember { mutableStateOf<String?>(null) }
    var revealPassword by remember { mutableStateOf(false) }
    var selectedFields by remember { mutableStateOf(setOf("password")) }

    LaunchedEffect(snapshots) {
        if (selectedSnapshot == null) selectedSnapshot = snapshots.firstOrNull()
    }
    LaunchedEffect(selectedSnapshot) {
        val snap = selectedSnapshot
        loading = snap != null
        loadError = null
        snapshotEntries = emptyList()
        selectedUuid = null
        if (snap == null) return@LaunchedEffect
        controller.loadSnapshotEntriesForRecovery(snap) { entries, err ->
            if (selectedSnapshot != snap) return@loadSnapshotEntriesForRecovery
            loading = false
            if (entries != null) snapshotEntries = entries else loadError = err ?: "读取快照失败"
        }
    }

    val currentByUuid = controller.vaultData?.entries.orEmpty().associateBy { it.uuid }
    val trimmedQuery = query.trim()
    val visibleEntries = snapshotEntries.filter { entry ->
        trimmedQuery.isEmpty() || entry.title.contains(trimmedQuery, true) ||
            entry.username.contains(trimmedQuery, true) || entry.url.contains(trimmedQuery, true) ||
            entry.tags.any { it.contains(trimmedQuery, true) }
    }
    val selectedEntry = snapshotEntries.firstOrNull { it.uuid == selectedUuid }

    WizardDialogFrame("单账号快照恢复", "只读解密历史快照，按字段或整条找回，绝不影响其他账号", onDismiss) {
        RecoveryStepHeader(1, "选择历史快照")
        Box(modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { snapshotMenuOpen = true }, enabled = snapshots.isNotEmpty(), modifier = Modifier.fillMaxWidth()
            ) {
                Text(selectedSnapshot?.let { snapshotLabel(it) } ?: "暂无历史快照", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(snapshotMenuOpen, onDismissRequest = { snapshotMenuOpen = false }) {
                snapshots.forEach { snap ->
                    DropdownMenuItem(
                        text = { Text(snapshotLabel(snap)) },
                        onClick = { selectedSnapshot = snap; snapshotMenuOpen = false }
                    )
                }
            }
        }

        RecoveryStepHeader(2, "搜索需要恢复的账号")
        OutlinedTextField(
            query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("搜索标题、账号、网址或标签") },
            leadingIcon = { Icon(Icons.Default.Search, null) },
            shape = VaultDesignTokens.InputShape, enabled = selectedSnapshot != null
        )
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            when {
                loading -> Text("正在只读解密该快照…", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                loadError != null -> Hint(loadError.orEmpty(), MaterialTheme.colorScheme.error)
                snapshotEntries.isEmpty() -> Hint("该快照内没有活跃账号。")
                visibleEntries.isEmpty() -> Hint("没有匹配「$trimmedQuery」的账号。")
                else -> visibleEntries.forEach { entry ->
                    val state = compareSnapshotEntry(entry, currentByUuid[entry.uuid])
                    Surface(
                        color = if (entry.uuid == selectedUuid) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                        else VaultDesignTokens.softWellColor(),
                        shape = VaultDesignTokens.InputShape,
                        border = VaultDesignTokens.cardBorderStroke(),
                        modifier = Modifier.fillMaxWidth().clickable { selectedUuid = entry.uuid; revealPassword = false }
                    ) {
                        Row(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    entry.title.ifBlank { "（未命名）" }, style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                                Hint(entry.username.ifBlank { "（无账号）" })
                            }
                            SnapshotStateBadge(state)
                        }
                    }
                }
            }
        }

        RecoveryStepHeader(3, "对比并恢复")
        val snap = selectedSnapshot
        if (snap == null || selectedEntry == null) {
            Hint("请在上方选择一条快照账号，查看当前版本与历史版本的逐字段差异。")
        } else {
            val currentEntry = currentByUuid[selectedEntry.uuid]
            SnapshotCompareCard(selectedEntry, currentEntry, revealPassword) { revealPassword = !revealPassword }
            if (currentEntry == null) {
                Hint("当前库中该账号已被删除，恢复会另存为新账号并保留原删除墓碑。")
                Button(
                    onClick = {
                        recoverSnapshotEntry(controller, snap, selectedEntry.uuid, SingleEntryRecoveryMode.RESTORE_AS_NEW_COPY)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("另存为新账号（保留原删除墓碑）") }
            } else {
                Hint("勾选要恢复的字段（仅对「仅恢复勾选字段」生效）：")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    recoveryFieldOptions.forEach { (key, label) ->
                        FilterChip(
                            selected = key in selectedFields,
                            onClick = {
                                selectedFields = if (key in selectedFields) selectedFields - key else selectedFields + key
                            },
                            label = { Text(label) }
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(enabled = selectedFields.isNotEmpty(), onClick = {
                        recoverSnapshotEntry(
                            controller, snap, selectedEntry.uuid,
                            SingleEntryRecoveryMode.RESTORE_FIELDS_ONLY, selectedFields
                        )
                    }) { Text("仅恢复勾选字段") }
                    OutlinedButton(onClick = {
                        recoverSnapshotEntry(controller, snap, selectedEntry.uuid, SingleEntryRecoveryMode.OVERWRITE_EXISTING_ENTRY)
                    }) { Text("恢复整个账号") }
                    OutlinedButton(onClick = {
                        recoverSnapshotEntry(controller, snap, selectedEntry.uuid, SingleEntryRecoveryMode.RESTORE_AS_NEW_COPY)
                    }) { Text("另存为新副本") }
                }
            }
        }

        Hint("其余所有账号保持不变。")
    }
}

@Composable
private fun SnapshotCompareCard(
    snapshotEntry: VaultEntry,
    currentEntry: VaultEntry?,
    revealPassword: Boolean,
    onToggleReveal: () -> Unit
) {
    WellCard {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("逐字段对比", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            IconButton(onClick = onToggleReveal) {
                Icon(
                    if (revealPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = if (revealPassword) "隐藏密码" else "显示密码", modifier = Modifier.size(18.dp)
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth()) {
            Text("字段", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(0.8f))
            Text("历史版本", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1.6f))
            Text("当前版本", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1.6f))
        }
        HorizontalDivider()
        SnapshotCompareRow("标题", snapshotEntry.title.ifBlank { "（空）" }, currentEntry?.title)
        SnapshotCompareRow("账号", snapshotEntry.username.ifBlank { "（空）" }, currentEntry?.username)
        SnapshotCompareRow("密码", maskedOrNull(snapshotEntry.password, revealPassword).orEmpty(),
            maskedOrNull(currentEntry?.password, revealPassword))
        SnapshotCompareRow("网址", snapshotEntry.url.ifBlank { "（空）" }, currentEntry?.url)
        SnapshotCompareRow("备注", snapshotEntry.notes.ifBlank { "（空）" }, currentEntry?.notes)
        SnapshotCompareRow("标签", snapshotEntry.tags.joinToString("、").ifBlank { "（空）" }, currentEntry?.tags?.joinToString("、"))
        SnapshotCompareRow("2FA", if (snapshotEntry.hasTotp) "已配置" else "未配置", currentEntry?.let { if (it.hasTotp) "已配置" else "未配置" })
    }
}

@Composable
private fun SnapshotCompareRow(label: String, historyValue: String, currentValue: String?) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Hint(label, MaterialTheme.colorScheme.onSurfaceVariant, Modifier.weight(0.8f))
        Text(historyValue, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.6f))
        Text(
            currentValue?.ifBlank { "（空）" } ?: "已删除", style = MaterialTheme.typography.bodySmall,
            color = if (currentValue == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.6f)
        )
    }
}

@Composable
private fun SnapshotStateBadge(state: SnapshotEntryState) {
    val (background, foreground) = when (state) {
        SnapshotEntryState.DELETED -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        SnapshotEntryState.DIFFERENT -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        SnapshotEntryState.IDENTICAL -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
    }
    Surface(color = background, shape = VaultDesignTokens.PillShape) {
        Text(state.label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = foreground,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp))
    }
}

@Composable
private fun RecoveryStepHeader(index: Int, title: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(color = VaultDesignTokens.iconWellColor(), shape = VaultDesignTokens.PillShape) {
            Text("$index", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
        }
        Spacer(Modifier.width(8.dp))
        Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun WizardDialogFrame(title: String, subtitle: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.widthIn(min = 320.dp, max = 720.dp).fillMaxWidth(),
            shape = VaultDesignTokens.CardShape,
            color = MaterialTheme.colorScheme.surface,
            border = VaultDesignTokens.cardBorderStroke()
        ) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Hint(subtitle)
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 540.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    content = content
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
            }
        }
    }
}

@Composable
private fun WellCard(spacing: Dp = 6.dp, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = VaultDesignTokens.softWellColor(),
        shape = VaultDesignTokens.InputShape,
        border = VaultDesignTokens.cardBorderStroke(),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
    }
}

@Composable
private fun Hint(
    text: String,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier: Modifier = Modifier
) = Text(text, style = MaterialTheme.typography.labelSmall, color = color, modifier = modifier)

private fun siteRuleSummary(rule: SiteRule): String {
    val labels = buildList {
        if (rule.disableAutofill) add("禁止填充")
        if (rule.manualFillOnly) add("仅手动")
        if (rule.neverPromptSave) add("永不提示")
        if (rule.linkedDomains.isNotEmpty()) add("关联域 ${rule.linkedDomains.size} 个")
        if (rule.preferredEntryUuid.isNotBlank()) add("已设默认账号")
    }
    return if (labels.isEmpty()) "无额外限制" else labels.joinToString(" / ")
}

private fun maskedOrNull(raw: String?, reveal: Boolean): String? = when {
    raw == null -> null
    raw.isBlank() -> "（空）"
    reveal -> raw
    else -> "••••••••"
}

private fun snapshotLabel(snapshot: BackupSnapshotInfo): String =
    "${snapshotTimeFormatter.format(Instant.ofEpochMilli(snapshot.createdEpochMillis))} · " +
        "${snapshot.file.name} · ${snapshot.sizeBytes / 1024} KB"

private fun recoverSnapshotEntry(
    controller: VaultAppController,
    snapshot: BackupSnapshotInfo,
    entryUuid: String,
    mode: SingleEntryRecoveryMode,
    fields: Set<String> = emptySet()
) {
    controller.recoverSingleEntryFromSnapshot(snapshot, entryUuid, mode, fields) { outcome ->
        controller.showMessage(outcome.message)
    }
}

private fun compareSnapshotEntry(snapshotEntry: VaultEntry, currentEntry: VaultEntry?): SnapshotEntryState =
    when {
        currentEntry == null -> SnapshotEntryState.DELETED
        !currentEntry.hasSameContentAs(snapshotEntry) -> SnapshotEntryState.DIFFERENT
        else -> SnapshotEntryState.IDENTICAL
    }
