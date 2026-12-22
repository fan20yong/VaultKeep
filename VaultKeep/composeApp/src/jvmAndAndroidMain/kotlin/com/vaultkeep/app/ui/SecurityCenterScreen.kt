package com.vaultkeep.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CompareArrows
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.vaultkeep.app.state.SingleEntryRecoveryMode
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.core.backup.BackupCheckStatus
import com.vaultkeep.core.backup.BackupSnapshotInfo
import com.vaultkeep.core.backup.SnapshotDiffReport
import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.SecurityIssue
import com.vaultkeep.core.model.SecurityIssueType
import com.vaultkeep.core.model.VaultEntry
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SecurityCenterScreen(
    controller: VaultAppController,
    onEditEntry: (VaultEntry) -> Unit
) {
    val report = controller.auditReport
    val vault = controller.vaultData
    val ignored = remember(vault, report, controller.activeProfile.id, controller.preferences.ignoredRiskRevisions) {
        controller.ignoredSecurityIssues()
    }
    val pending = remember(report, ignored) { report?.issues.orEmpty().filterNot { it in ignored } }
    var showIgnored by remember(controller.activeProfile.id, vault?.rootGroupUuid) { mutableStateOf(false) }
    var showDryRunDialog by remember { mutableStateOf(false) }
    var showConflictDialog by remember { mutableStateOf(false) }
    var showSingleAccountRecovery by remember { mutableStateOf(false) }
    var showDeviceLostDialog by remember { mutableStateOf(false) }
    var showAutofillDiagnostics by remember { mutableStateOf(false) }
    var showMasterChangeDialog by remember { mutableStateOf(false) }
    var rotationEntry by remember { mutableStateOf<VaultEntry?>(null) }
    val fmt = remember { DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()) }

    val phone = mobileLayout
    val sectionPadding = if (phone) 11.dp else 14.dp
    val sectionGap = if (phone) 5.dp else 8.dp
    ScrollablePage(
        verticalArrangement = Arrangement.spacedBy(sectionGap)
    ) {

        val trialAt = controller.activeProfile.lastBackupTrialEpochMillis
            ?.takeIf { controller.activeProfile.backupTrialRootUuid == vault?.rootGroupUuid }
        val needsTrial = trialAt == null || System.currentTimeMillis() - trialAt >= 90L * 86_400_000L
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("安全中心", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (needsTrial) TextButton(onClick = {
                controller.clearDryRunResult()
                showDryRunDialog = true
            }) {
                Icon(Icons.Default.VerifiedUser, null, Modifier.size(17.dp))
                Spacer(Modifier.width(5.dp))
                Text(if (trialAt == null) "验证备份与密钥" else "重新验证备份")
            }
        }
        val tasks = remember(vault, pending) {
            val reused = pending.filter { it.type == SecurityIssueType.REUSED_PASSWORD }
                .mapTo(hashSetOf()) { it.entryUuid }
            vault?.activeEntries().orEmpty().mapNotNull { entry ->
                val (left, total) = EntryExtensions.remainingRecoveryCodesCount(entry)
                val critical = entry.isFavorite || entry.hasTotp ||
                    entry.customFields[VaultEntry.CUSTOM_FIELD_EMERGENCY_CRITICAL]?.lowercase() in setOf("true", "1")
                val reasons = buildList {
                    if (total > 0 && left <= 2) add("恢复码剩余 $left 个")
                    if (critical && entry.uuid in reused) add("重点账号密码重复")
                }
                if (reasons.isEmpty()) null else entry to reasons.joinToString(" · ")
            }
        }
        if (tasks.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth(), shape = VaultDesignTokens.CardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = VaultDesignTokens.cardBorderStroke()) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Text("安全待办", fontWeight = FontWeight.Bold)
                    var expanded by remember { mutableStateOf(false) }
                    (if (expanded) tasks else tasks.take(3)).forEach { (entry, reason) ->
                        TextButton(onClick = { onEditEntry(entry) }) { Text("${entry.title} · $reason") }
                    }
                    if (tasks.size > 3) TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) "收起" else "查看全部 ${tasks.size} 个账号")
                    }
                }
            }
        }

        // 若存在待解决同步冲突，置顶提醒
        if (controller.pendingConflicts.isNotEmpty()) {
            Card(
                shape = VaultDesignTokens.CardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)),
                border = VaultDesignTokens.cardBorderStroke(),
                modifier = Modifier.fillMaxWidth().clickable { showConflictDialog = true }
            ) {
                Row(
                    modifier = Modifier.padding(sectionPadding),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text("有 ${controller.pendingConflicts.size} 条多设备编辑冲突待裁决", fontWeight = FontWeight.Bold)
                            Text("点击进入冲突处理中心核对差异并保留所需版本", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    TextButton(onClick = { showConflictDialog = true }) { Text("立即处理") }
                }
            }
        }

        // ==================== 1. 密码库健康评分总览（F11 可信体检） ====================
        Card(
            shape = VaultDesignTokens.CardShape,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = VaultDesignTokens.cardBorderStroke(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(sectionPadding),
                verticalArrangement = Arrangement.spacedBy(if (phone) 5.dp else 7.dp)
            ) {
                val score = report?.healthScore ?: 100
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .background(VaultDesignTokens.iconWellColor(), VaultDesignTokens.InputShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Default.Shield,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("安全评分", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "已检查 ${report?.totalActiveEntries ?: 0} 个账号",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = "$score 分",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = when {
                            score >= 80 -> MaterialTheme.colorScheme.primary
                            score >= 60 -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.error
                        }
                    )
                }

                LinearProgressIndicator(
                    progress = { (score / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(8.dp)
                )

                val weakCount = report?.weakCount ?: 0
                val reusedCount = report?.reusedCount ?: 0
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricBadge(
                        label = "弱密码",
                        count = weakCount,
                        alert = weakCount > 0,
                        modifier = Modifier.weight(1f)
                    )
                    MetricBadge(
                        label = "重复密码",
                        count = reusedCount,
                        alert = reusedCount > 0,
                        modifier = Modifier.weight(1f)
                    )
                    MetricBadge(
                        label = "超期密码",
                        count = report?.oldCount ?: 0,
                        neutral = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "超过 180 天未改密时扣分",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = controller.preferences.penalizeStalePasswords,
                        onCheckedChange = { controller.updatePenalizeStalePasswords(it) }
                    )
                }
            }
        }

        RiskList(
            pending = pending, ignored = ignored, showIgnored = showIgnored,
            onSwitch = { showIgnored = it },
            onOpen = { issue -> vault?.entries?.firstOrNull { it.uuid == issue.entryUuid }?.let(onEditEntry) },
            onIgnore = { issue, ignore -> controller.setIssueIgnored(issue, ignore) }
        )

        // ==================== 1.5 安全工具（Bento 白卡） ====================
        Card(
            shape = VaultDesignTokens.CardShape,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = VaultDesignTokens.cardBorderStroke(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(sectionPadding),
                verticalArrangement = Arrangement.spacedBy(sectionGap)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text("安全工具", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                if (phone) {
                    MobileSecurityTools(
                        recover = { showSingleAccountRecovery = true }, lost = { showDeviceLostDialog = true },
                        diagnose = { showAutofillDiagnostics = true }, credentials = { showMasterChangeDialog = true }
                    )
                } else BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val singleRow = maxWidth >= 520.dp
                    val pad = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    val actions: List<Triple<String, ImageVector, () -> Unit>> = listOf(
                        Triple("恢复账号", Icons.Default.Restore) { showSingleAccountRecovery = true },
                        Triple("设备丢失", Icons.Default.Warning) { showDeviceLostDialog = true },
                        Triple("填充诊断", Icons.Default.VerifiedUser) { showAutofillDiagnostics = true },
                        Triple("更换主密码或密钥", Icons.Default.Key) { showMasterChangeDialog = true }
                    )
                    if (singleRow) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            actions.forEach { (label, icon, act) ->
                                PageAction(contentPadding = pad, onClick = act, modifier = Modifier.weight(1f)) {
                                    Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text(label, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    } else {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            actions.forEach { (label, icon, act) ->
                                PageAction(contentPadding = pad, onClick = act) {
                                    Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text(label)
                                }
                            }
                        }
                    }
                }
            }
        }

        // ==================== 2. 备份与恢复（Feature 3） ====================
        Card(
            shape = VaultDesignTokens.CardShape,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = VaultDesignTokens.cardBorderStroke(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(sectionPadding),
                verticalArrangement = Arrangement.spacedBy(sectionGap)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.HealthAndSafety, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text("备份与恢复", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }

                Text("独立备份验证  ${trialAt?.let { fmt.format(Instant.ofEpochMilli(it)) } ?: "尚未验证"}",
                    style = MaterialTheme.typography.bodyMedium)
                val verifiedAt = controller.activeProfile.lastRecoveryVerifiedEpochMillis
                Text(
                    text = "• 本机检查：${verifiedAt?.let { fmt.format(Instant.ofEpochMilli(it)) } ?: "尚未检查"}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (verifiedAt != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
                Text(
                    text = "• 密码库：${controller.currentVaultFile.name} · 快照：${controller.snapshots.size} 份",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = if (controller.selectedKeyFile != null) {
                        "• 密钥文件：${controller.selectedKeyFile!!.name}"
                    } else {
                        "• 密钥文件未启用"
                    },
                    style = MaterialTheme.typography.bodyMedium
                )

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(sectionGap)
                ) {
                    PageAction(
                        primary = true,
                        onClick = { controller.runFullBackupIntegrityAudit() },
                        enabled = !controller.isBusy
                    ) {
                        Icon(Icons.Default.VerifiedUser, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("检查备份")
                    }
                    PageAction(
                        onClick = {
                            controller.clearDryRunResult()
                            showDryRunDialog = true
                        },
                        enabled = !controller.isBusy
                    ) {
                        Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("恢复演练")
                    }
                }

                // 完整性体检详细结果
                controller.integrityReport?.let { ir ->
                    HorizontalDivider()
                    Surface(
                        color = if (ir.liveVaultHealthy && ir.healthySnapshots == ir.totalSnapshots) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                        } else {
                            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                        },
                        shape = VaultDesignTokens.InputShape,
                        border = VaultDesignTokens.cardBorderStroke(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "体检结论：主库 ${ir.liveVaultStatus.label}（${ir.liveFormatVersion} · SHA ${ir.liveVaultSha256Short}）",
                                fontWeight = FontWeight.SemiBold
                            )
                            if (ir.keyFilePresent) {
                                Text(
                                    text = "密钥文件校验：${if (ir.keyFileMatched) "匹配通过" else "不匹配"}（SHA ${ir.keyFileSha256Short}）",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            Text(
                                text = "历史加密备份验真：${ir.healthySnapshots} / ${ir.totalSnapshots} 份完整可解密",
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }

                    if (ir.snapshotResults.isNotEmpty()) {
                        val shown = ir.snapshotResults.take(5)
                        Surface(
                            color = VaultDesignTokens.softWellColor(),
                            shape = VaultDesignTokens.InputShape,
                            border = VaultDesignTokens.cardBorderStroke(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                shown.forEachIndexed { idx, item ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(item.snapshot.file.name, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                            Text(
                                                text = "${item.status.label} · ${item.entryCount} 条账号 / ${item.totpCount} 条 2FA",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (item.status == BackupCheckStatus.HEALTHY) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                                            )
                                        }
                                        if (item.status == BackupCheckStatus.HEALTHY) {
                                            TextButton(
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                                modifier = Modifier.height(28.dp),
                                                onClick = { controller.inspectSnapshotDiff(item.snapshot) }
                                            ) {
                                                Icon(Icons.AutoMirrored.Filled.CompareArrows, contentDescription = null, modifier = Modifier.size(14.dp))
                                                Spacer(Modifier.width(3.dp))
                                                Text("差异预览", fontSize = 12.sp)
                                            }
                                        }
                                    }
                                    if (idx < shown.lastIndex) HorizontalDivider(color = VaultDesignTokens.cardBorderColor())
                                }
                            }
                        }
                    }
                } ?: run {
                    if (controller.snapshots.isNotEmpty()) {
                        HorizontalDivider()
                        Text("最近快照 · 可预览差异并恢复", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val shown = controller.snapshots.take(3)
                        Surface(
                            color = VaultDesignTokens.softWellColor(),
                            shape = VaultDesignTokens.InputShape,
                            border = VaultDesignTokens.cardBorderStroke(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                shown.forEachIndexed { idx, snap ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(snap.file.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                        TextButton(
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                            modifier = Modifier.height(28.dp),
                                            onClick = { controller.inspectSnapshotDiff(snap) }
                                        ) {
                                            Text("差异预览", fontSize = 12.sp)
                                        }
                                    }
                                    if (idx < shown.lastIndex) HorizontalDivider(color = VaultDesignTokens.cardBorderColor())
                                }
                            }
                        }
                    }
                }
            }
        }

        // ==================== 3. 本机防护状态 ====================
        Card(
            shape = VaultDesignTokens.CardShape,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = VaultDesignTokens.cardBorderStroke(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(sectionPadding),
                verticalArrangement = Arrangement.spacedBy(sectionGap)
            ) {
                Text("本机防护策略", style = MaterialTheme.typography.titleMedium)
                val clipLabel = if (controller.preferences.clipboardClearSeconds > 0) {
                    "复制密码后 ${controller.preferences.clipboardClearSeconds} 秒自动清空"
                } else {
                    "已设为从不自动清理"
                }
                val lockLabel = if (controller.preferences.autoLockSeconds > 0) {
                    "空闲 ${controller.preferences.autoLockSeconds} 秒自动锁定"
                } else {
                    "已设为从不自动锁定"
                }
                Text("• 剪贴板：$clipLabel", style = MaterialTheme.typography.bodyMedium)
                Text("• 自动锁定：$lockLabel", style = MaterialTheme.typography.bodyMedium)
                if (!controller.platformBridge.isDesktop) {
                    val autofillOn = controller.platformBridge.isSystemAutofillEnabled()
                    Text(
                        text = "• 截屏保护：${if (controller.preferences.screenCaptureProtection) "已开启" else "已关闭，可在设置中开启"}\n• 系统自动填充：${if (autofillOn) "已开启" else "未设为默认服务"}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (!autofillOn) {
                        PageAction(onClick = {
                            if (!controller.platformBridge.openSystemAutofillSettings()) {
                                controller.showMessage("请在系统设置 → 密码与自动填充中选择 VaultKeep")
                            }
                        }) {
                            Text("开启自动填充")
                        }
                    }
                }

                HorizontalDivider()
                val activeEntries = vault?.activeEntries().orEmpty()
                val passkeyMetadataCount = activeEntries.sumOf { EntryExtensions.parsePasskeys(it).size }
                val recoveryCodeTotal = activeEntries.sumOf { EntryExtensions.parseRecoveryCodes(it).size }
                val siteRuleCount = controller.preferences.siteRules.size
                Text("Passkey 记录 $passkeyMetadataCount · 恢复码 $recoveryCodeTotal · 网站规则 $siteRuleCount",
                    style = MaterialTheme.typography.bodyMedium)
                if (controller.platformBridge.isDesktop) {
                    Text("浏览器连接 ${if (controller.browserBridgeRunning) "已开启" else "未开启"} · Alt+Shift+L 快速填充",
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }

    if (showDryRunDialog) {
        RecoveryDryRunDialog(controller = controller, onDismiss = { showDryRunDialog = false })
    }
    if (showConflictDialog) {
        ConflictResolutionDialog(controller = controller, onDismiss = { showConflictDialog = false })
    }
    controller.snapshotDiffPreview?.let { (snap, diff) ->
        SnapshotDiffPreviewDialog(
            controller = controller,
            snapshot = snap,
            diff = diff,
            onConfirmRestore = {
                controller.clearSnapshotDiffPreview()
                controller.restoreFromSnapshot(snap)
            },
            onDismiss = { controller.clearSnapshotDiffPreview() }
        )
    }
    if (showSingleAccountRecovery) {
        SingleAccountBackupRecoveryDialog(controller, null) { showSingleAccountRecovery = false }
    }
    if (showDeviceLostDialog) {
        DeviceLostEmergencyDialog(
            controller,
            {
                showDeviceLostDialog = false
                val entry = controller.vaultData?.activeEntries()?.firstOrNull()
                if (entry != null) {
                    rotationEntry = entry
                } else {
                    controller.showMessage("当前密码库暂无可用于安全改密的活跃账号")
                }
            },
            {
                showDeviceLostDialog = false
                showMasterChangeDialog = true
            },
            { showDeviceLostDialog = false }
        )
    }
    if (showAutofillDiagnostics) {
        AutofillDiagnosticsAndRulesDialog(controller, "", {}, { showAutofillDiagnostics = false })
    }
    if (showMasterChangeDialog) {
        MasterCredentialsChangeDialog(controller) { showMasterChangeDialog = false }
    }
    rotationEntry?.let { entry ->
        SafePasswordRotationDialog(controller, entry) { rotationEntry = null }
    }
}

@Composable
private fun RecoveryDryRunDialog(
    controller: VaultAppController,
    onDismiss: () -> Unit
) {
    var candidateFile by remember { mutableStateOf<File?>(null) }
    var testKeyFile by remember { mutableStateOf<File?>(null) }
    var cleanupVault by remember { mutableStateOf<() -> Unit>({}) }
    var cleanupKey by remember { mutableStateOf<() -> Unit>({}) }
    val open = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose { open.set(false); cleanupVault(); cleanupKey() }
    }
    var testPassword by remember { mutableStateOf("") }
    val fmt = remember { DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()) }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.widthIn(min = 320.dp, max = 560.dp).fillMaxWidth(),
            shape = VaultDesignTokens.CardShape,
            color = MaterialTheme.colorScheme.surface,
            border = VaultDesignTokens.cardBorderStroke()
        ) {
            Column(
                modifier = Modifier.padding(18.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("换机恢复预演", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "请从备份位置选择本库的 .kdbx 副本。启用密钥的库还需选择单独保存的密钥副本。只读验证，不覆盖当前库。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "目标文件：${candidateFile?.name ?: "未选择"}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = {
                        controller.platformBridge.pickTransientImportFile("选择独立 .kdbx 备份", listOf("kdbx")) { f, clean ->
                            if (!open.get() || f == null) clean() else {
                                cleanupVault(); cleanupVault = clean; candidateFile = f; controller.clearDryRunResult()
                            }
                        }
                    }) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("选择备份")
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "密钥文件：${testKeyFile?.name ?: "不使用"}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = {
                        controller.platformBridge.pickTransientImportFile("选择密钥副本", listOf("keyx", "key", "xml")) { f, clean ->
                            if (!open.get() || f == null) clean() else {
                                cleanupKey(); cleanupKey = clean; testKeyFile = f; controller.clearDryRunResult()
                            }
                        }
                    }) {
                        Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("选密钥")
                    }
                    if (testKeyFile != null) {
                        TextButton(onClick = { cleanupKey(); cleanupKey = {}; testKeyFile = null; controller.clearDryRunResult() }) { Text("清除") }
                    }
                }

                OutlinedTextField(
                    value = testPassword,
                    onValueChange = { testPassword = it; controller.clearDryRunResult() },
                    label = { Text("输入该备份的主密码进行解密验证") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = {
                        val f = candidateFile ?: return@Button
                        controller.runRecoveryDryRun(f, testPassword, testKeyFile)
                    },
                    enabled = !controller.isBusy && candidateFile != null && testPassword.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("开始只读模拟换机恢复")
                }

                controller.dryRunResult?.let { res ->
                    Surface(
                        color = if (res.success) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                        shape = VaultDesignTokens.InputShape,
                        border = VaultDesignTokens.cardBorderStroke(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (res.success) {
                                Text("所选文件已成功解密", fontWeight = FontWeight.Bold)
                                Text("库名：${res.vaultName}（${res.formatVersion}）")
                                Text("包含：${res.entryCount} 条账号 · ${res.totpCount} 条 2FA · ${res.groupCount} 个分组")
                                Text("最近修改：${fmt.format(Instant.ofEpochMilli(res.lastModifiedEpochMillis))}", style = MaterialTheme.typography.labelMedium)
                                Text("UUID：${res.rootGroupUuid.take(18)}… · SHA：${res.sha256Short}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
                            } else {
                                Text("❌ 预演失败", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
                                Text(res.errorMessage.orEmpty(), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("关闭") }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SnapshotDiffPreviewDialog(
    controller: VaultAppController,
    snapshot: BackupSnapshotInfo,
    diff: SnapshotDiffReport,
    onConfirmRestore: () -> Unit,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.widthIn(min = 320.dp, max = 620.dp).fillMaxWidth(),
            shape = VaultDesignTokens.CardShape,
            color = MaterialTheme.colorScheme.surface,
            border = VaultDesignTokens.cardBorderStroke()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("历史快照差异预览", style = MaterialTheme.typography.titleLarge)
                Text(
                    "目标快照：${diff.snapshotName}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "推荐逐条 / 逐字段局部恢复：只改动你点选的那一条账号，其余账号与删除墓碑全部保持现状。只有确需整体回到快照状态时，才使用底部「整库验真并覆盖恢复」。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (diff.totalChanges == 0) {
                        Text("该历史快照与当前活跃密码库内容完全一致，恢复不会产生变化。")
                    } else {
                        // ============ 块 1：快照中存在、当前库已删除 ============
                        if (diff.entriesRestoredBySnapshot.isNotEmpty()) {
                            Text(
                                "🟢 快照中存在、当前库已删除的账号（${diff.entriesRestoredBySnapshot.size} 条）",
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "可逐条另存为新条目：不影响其他条目，并保留原删除墓碑。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            diff.entriesRestoredBySnapshot.forEach { e ->
                                Surface(
                                    color = VaultDesignTokens.softWellColor(),
                                    shape = VaultDesignTokens.InputShape,
                                    border = VaultDesignTokens.cardBorderStroke(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(e.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                e.username.ifBlank { "-" },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        TextButton(onClick = {
                                            controller.recoverSingleEntryFromSnapshot(
                                                snapshot = snapshot,
                                                entryUuid = e.uuid,
                                                mode = SingleEntryRecoveryMode.RESTORE_AS_NEW_COPY
                                            ) { outcome ->
                                                controller.showMessage(outcome.message)
                                            }
                                        }) {
                                            Text("另存为新条目")
                                        }
                                    }
                                }
                            }
                        }

                        // ============ 块 2：两边内容不同的账号 ============
                        if (diff.modifiedEntries.isNotEmpty()) {
                            Text(
                                "🟡 两边内容不同的账号（${diff.modifiedEntries.size} 条）",
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "可整条回退到快照版本，或只把密码 / 2FA 密钥单字段恢复为快照值。",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            diff.modifiedEntries.forEach { m ->
                                Surface(
                                    color = VaultDesignTokens.softWellColor(),
                                    shape = VaultDesignTokens.InputShape,
                                    border = VaultDesignTokens.cardBorderStroke(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(m.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                        Text(
                                            "变更字段：${m.changedFields.joinToString("、")}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            TextButton(onClick = {
                                                controller.recoverSingleEntryFromSnapshot(
                                                    snapshot = snapshot,
                                                    entryUuid = m.entryUuid,
                                                    mode = SingleEntryRecoveryMode.OVERWRITE_EXISTING_ENTRY
                                                ) { outcome ->
                                                    controller.showMessage(outcome.message)
                                                }
                                            }) {
                                                Text("仅恢复该条目")
                                            }
                                            if (m.changedFields.contains("密码")) {
                                                TextButton(onClick = {
                                                    controller.recoverSingleEntryFromSnapshot(
                                                        snapshot = snapshot,
                                                        entryUuid = m.entryUuid,
                                                        mode = SingleEntryRecoveryMode.RESTORE_FIELDS_ONLY,
                                                        selectedFields = setOf("password")
                                                    ) { outcome ->
                                                        controller.showMessage(outcome.message)
                                                    }
                                                }) {
                                                    Text("仅恢复密码")
                                                }
                                            }
                                            if (m.changedFields.contains("2FA 密钥")) {
                                                TextButton(onClick = {
                                                    controller.recoverSingleEntryFromSnapshot(
                                                        snapshot = snapshot,
                                                        entryUuid = m.entryUuid,
                                                        mode = SingleEntryRecoveryMode.RESTORE_FIELDS_ONLY,
                                                        selectedFields = setOf("totp")
                                                    ) { outcome ->
                                                        controller.showMessage(outcome.message)
                                                    }
                                                }) {
                                                    Text("仅恢复 2FA")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // ============ 块 3：仅当前库存在、快照里还没有 ============
                        if (diff.entriesLostIfRestored.isNotEmpty()) {
                            Text(
                                "🔴 若整库覆盖恢复，将丢失以下较新账号（${diff.entriesLostIfRestored.size} 条）：推荐优先使用上方单条目恢复",
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.error
                            )
                            diff.entriesLostIfRestored.forEach { e ->
                                Surface(
                                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                                    shape = VaultDesignTokens.InputShape,
                                    border = VaultDesignTokens.cardBorderStroke(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                                        Text(
                                            e.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onErrorContainer
                                        )
                                        Text(
                                            e.username.ifBlank { "-" },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                HorizontalDivider()
                Text(
                    text = "整库验真并覆盖恢复会用快照整体替换当前密码库（包含上方全部找回、回滚与丢失），与单条目局部恢复互不叠加。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("取消") }
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = onConfirmRestore,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f))
                    ) {
                        Text("整库验真并覆盖恢复")
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricBadge(
    label: String,
    count: Int,
    modifier: Modifier = Modifier,
    alert: Boolean = false,
    neutral: Boolean = false
) {
    val container = when {
        alert && count > 0 -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
        neutral -> VaultDesignTokens.iconWellColor()
        else -> VaultDesignTokens.softWellColor()
    }
    val countColor = when {
        alert && count > 0 -> MaterialTheme.colorScheme.onErrorContainer
        neutral -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        color = container,
        shape = VaultDesignTokens.InputShape,
        border = VaultDesignTokens.cardBorderStroke(),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "$count",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = countColor
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RiskList(
    pending: List<SecurityIssue>,
    ignored: Set<SecurityIssue>,
    showIgnored: Boolean,
    onSwitch: (Boolean) -> Unit,
    onOpen: (SecurityIssue) -> Unit,
    onIgnore: (SecurityIssue, Boolean) -> Unit
) {
    val reviewing = showIgnored && ignored.isNotEmpty()
    val rows = if (reviewing) ignored.toList() else pending
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (ignored.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !reviewing, onClick = { onSwitch(false) },
                    label = { Text("待处理风险项 ${pending.size}") })
                FilterChip(selected = reviewing, onClick = { onSwitch(true) },
                    label = { Text("已忽略 ${ignored.size}") })
            }
        } else if (pending.isNotEmpty()) {
            Text("待处理风险项 ${pending.size}", style = MaterialTheme.typography.titleMedium)
        }
        if (ignored.isNotEmpty()) {
            Text("仅本机隐藏提醒，评分不变。条目更新后会再次提醒。",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Surface(shape = VaultDesignTokens.CardShape, border = VaultDesignTokens.cardBorderStroke(),
            color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
            Column {
                if (rows.isEmpty()) {
                    Text(if (ignored.isEmpty()) "暂未发现密码风险" else "暂无待处理项", Modifier.padding(12.dp))
                }
                rows.forEachIndexed { index, issue ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 12.dp),
                        color = VaultDesignTokens.cardBorderColor())
                    val stale = issue.type == SecurityIssueType.OLD_PASSWORD
                    val color = if (stale || reviewing) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.error
                    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "编辑账号") { onOpen(issue) }
                        .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (stale || reviewing) Icons.Default.Info else Icons.Default.Warning,
                            null, Modifier.size(18.dp), tint = color)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(issue.entryTitle.ifBlank { issue.username.ifBlank { "未命名账号" } },
                                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                            // Prefer the actionable hint over the full entropy breakdown on narrow screens.
                            val detail = if (mobileLayout && issue.type == SecurityIssueType.WEAK_PASSWORD)
                                issue.detail.substringAfter(" - ") else issue.detail
                            Text("${issue.type.label} · $detail", style = MaterialTheme.typography.bodySmall, color = color)
                        }
                        TextButton(onClick = {
                            onIgnore(issue, !reviewing)
                            if (reviewing && ignored.size == 1) onSwitch(false)
                        }) { Text(if (reviewing) "恢复" else "忽略") }
                    }
                }
            }
        }
    }
}

@Composable
private fun MobileSecurityTools(
    recover: () -> Unit, lost: () -> Unit, diagnose: () -> Unit, credentials: () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth / LocalDensity.current.fontScale < 270.dp
        val tool: @Composable (Modifier, ImageVector, String, () -> Unit) -> Unit = { size, icon, label, click ->
            Surface(onClick = click, modifier = size, shape = VaultDesignTokens.InputShape,
                color = VaultDesignTokens.softWellColor()) {
                Column(Modifier.padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(label, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        val gap = Arrangement.spacedBy(5.dp)
        Column(verticalArrangement = gap) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = gap) {
                tool(Modifier.weight(1f), Icons.Default.Restore, "恢复账号", recover)
                tool(Modifier.weight(1f), Icons.Default.Warning, "设备丢失", lost)
                if (!narrow) {
                    tool(Modifier.weight(1f), Icons.Default.VerifiedUser, "填充诊断", diagnose)
                    tool(Modifier.weight(1f), Icons.Default.Key, "密码与密钥", credentials)
                }
            }
            if (narrow) Row(Modifier.fillMaxWidth(), horizontalArrangement = gap) {
                tool(Modifier.weight(1f), Icons.Default.VerifiedUser, "填充诊断", diagnose)
                tool(Modifier.weight(1f), Icons.Default.Key, "密码与密钥", credentials)
            }
        }
    }
}
