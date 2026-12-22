package com.vaultkeep.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.vaultkeep.app.state.ConflictResolutionChoice
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.state.VaultCategory
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.core.model.EntryHistoryItem
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.VaultConflictRecord
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 1. 多设备同步管理中心卡片（展示在线状态、当前版本 Vxx、待上传、待解决冲突、各授权设备确认版本号与历史入口）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SyncCenterDashboardCard(
    controller: VaultAppController,
    onOpenConflicts: () -> Unit,
    onOpenHistory: () -> Unit
) {
    val phone = mobileLayout
    var showDiagnostics by remember { mutableStateOf(false) }
    val cfg = controller.preferences.syncConfig
    if (cfg.mode == SyncMode.LOCAL_ONLY) return

    val status = controller.vaultSyncStatus
    val timeFmt = remember { DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault()) }
    val dateTimeFmt = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault()) }

    Card(
        shape = VaultDesignTokens.CardShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = VaultDesignTokens.cardBorderStroke(),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(if (phone) 12.dp else 18.dp),
            verticalArrangement = Arrangement.spacedBy(if (phone) 7.dp else 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CloudDone, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text("多设备同步中心", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                val onlineBadge = when {
                    controller.privateDeviceRevoked -> "🔴 已吊销"
                    cfg.mode == SyncMode.PRIVATE_SYNC_V1 && controller.privateWsConnected -> "🟢 在线"
                    cfg.mode == SyncMode.PRIVATE_SYNC_V1 && status != null -> "🟡 已连接"
                    cfg.syncEnabled -> "🔵 已就绪"
                    else -> "⚪ 已暂停"
                }
                Surface(
                    color = if (controller.privateDeviceRevoked) MaterialTheme.colorScheme.errorContainer
                    else VaultDesignTokens.iconWellColor(),
                    shape = VaultDesignTokens.PillShape
                ) {
                    Text(
                        text = onlineBadge,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            // 核心指标单行 4 等分统计栏（手机与桌面端均严格收敛在一行，无孤行）
            val serverTimeLabel = status?.updatedAt?.takeIf { it > 0L }
                ?.let { dateTimeFmt.format(Instant.ofEpochMilli(it)) } ?: "未获取"
            val lastTimeLabel = (controller.lastSyncEpochMillis ?: status?.updatedAt?.takeIf { it > 0L })
                ?.let { dateTimeFmt.format(Instant.ofEpochMilli(it)) } ?: "未同步"
            Surface(
                color = VaultDesignTokens.softWellColor(),
                shape = VaultDesignTokens.InputShape,
                border = VaultDesignTokens.cardBorderStroke(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = if (phone) 7.dp else 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SyncStatCell(
                        label = if (phone) "远端" else "服务器最新",
                        value = serverTimeLabel,
                        highlightError = false,
                        compact = phone,
                        modifier = Modifier.weight(1.2f)
                    )
                    SyncStatDivider()
                    SyncStatCell(
                        label = if (phone) "本机" else "本机最近",
                        value = lastTimeLabel,
                        highlightError = false,
                        compact = phone,
                        modifier = Modifier.weight(1.2f)
                    )
                    SyncStatDivider()
                    SyncStatCell(
                        label = "待上传",
                        value = "${controller.pendingLocalUploadCount} 条",
                        highlightError = controller.pendingLocalUploadCount > 0,
                        compact = phone,
                        modifier = Modifier.weight(0.8f)
                    )
                    SyncStatDivider()
                    SyncStatCell(
                        label = "冲突",
                        value = "${controller.pendingConflicts.size} 条",
                        highlightError = controller.pendingConflicts.isNotEmpty(),
                        compact = phone,
                        onClick = if (controller.pendingConflicts.isNotEmpty()) onOpenConflicts else null,
                        modifier = Modifier.weight(0.8f)
                    )
                }
            }

            // 已授权设备确认版本号列表（方案 B 服务端设备回执）
            if (cfg.mode == SyncMode.PRIVATE_SYNC_V1) {
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("已授权设备确认进度", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = { controller.refreshVaultSyncStatus() }) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("刷新回执")
                    }
                }
                val deviceReceipts = status?.devices.orEmpty().filter { !it.isRevoked }
                if (deviceReceipts.isEmpty()) {
                    Text(
                        text = "点击「刷新回执」查看每台设备的已确认版本号（需服务端启用 device-receipts）。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    val serverCurVer = status?.currentVersion ?: 0L
                    deviceReceipts.forEach { dev ->
                        val isBehind = serverCurVer > 0L && dev.ackedVersion < serverCurVer
                        Surface(
                            color = VaultDesignTokens.softWellColor(),
                            shape = VaultDesignTokens.PillShape,
                            border = VaultDesignTokens.cardBorderStroke(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                    Icon(
                                        imageVector = if (dev.platform.equals("Android", ignoreCase = true)) Icons.Default.PhoneAndroid else Icons.Default.Computer,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text(
                                            text = "${dev.name}${if (dev.isCurrent) "（本机）" else ""}",
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${dev.platform} · 最近活跃 ${dateTimeFmt.format(Instant.ofEpochMilli(dev.lastSeenAt))}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                Surface(
                                    color = if (isBehind) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
                                    else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                    shape = VaultDesignTokens.PillShape
                                ) {
                                    val devSyncTime = (dev.ackedAt.takeIf { it > 0L } ?: dev.lastSeenAt.takeIf { it > 0L })
                                        ?.let { dateTimeFmt.format(Instant.ofEpochMilli(it)) }
                                    val verText = if (dev.ackedVersion > 0L) {
                                        if (isBehind) "待更新 · ${devSyncTime ?: "未同步"}" else "已同步 · ${devSyncTime ?: "刚刚"}"
                                    } else {
                                        "待首次同步"
                                    }
                                    Text(
                                        text = verText,
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (isBehind) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 4 个操作按钮严格单行均分（宽屏完整标签、窄屏/手机紧凑标签，杜绝 3+1 孤行）
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val compactButtons = phone || maxWidth < 500.dp
                val btnPadding = if (compactButtons) PaddingValues(horizontal = 4.dp, vertical = 4.dp) else PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                val btnHeight = if (compactButtons) 34.dp else 38.dp
                val iconSz = if (compactButtons) 14.dp else 16.dp
                val textSz = if (compactButtons) 11.5.sp else 13.sp
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(if (compactButtons) 5.dp else 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PageAction(
                        primary = true,
                        onClick = { controller.syncNow() },
                        enabled = !controller.isBusy && cfg.syncEnabled,
                        shape = VaultDesignTokens.InputShape,
                        contentPadding = btnPadding,
                        modifier = Modifier.weight(1f).height(btnHeight)
                    ) {
                        Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(iconSz))
                        Spacer(Modifier.width(if (compactButtons) 3.dp else 5.dp))
                        Text(if (compactButtons) "同步" else "立即同步", fontSize = textSz, maxLines = 1, softWrap = false)
                    }
                    PageAction(
                        onClick = { showDiagnostics = true },
                        shape = VaultDesignTokens.InputShape,
                        contentPadding = btnPadding,
                        modifier = Modifier.weight(1f).height(btnHeight)
                    ) {
                        Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(iconSz))
                        Spacer(Modifier.width(if (compactButtons) 3.dp else 5.dp))
                        Text(if (compactButtons) "诊断" else "同步诊断", fontSize = textSz, maxLines = 1, softWrap = false)
                    }
                    PageAction(
                        onClick = onOpenHistory,
                        shape = VaultDesignTokens.InputShape,
                        contentPadding = btnPadding,
                        modifier = Modifier.weight(1f).height(btnHeight)
                    ) {
                        Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(iconSz))
                        Spacer(Modifier.width(if (compactButtons) 3.dp else 5.dp))
                        Text(if (compactButtons) "记录" else "同步记录", fontSize = textSz, maxLines = 1, softWrap = false)
                    }
                    PageAction(
                        onClick = onOpenConflicts,
                        shape = VaultDesignTokens.InputShape,
                        contentPadding = btnPadding,
                        modifier = Modifier.weight(1f).height(btnHeight)
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = if (controller.pendingConflicts.isNotEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(iconSz)
                        )
                        Spacer(Modifier.width(if (compactButtons) 3.dp else 5.dp))
                        Text(
                            text = if (compactButtons) "冲突(${controller.pendingConflicts.size})" else "冲突中心(${controller.pendingConflicts.size})",
                            fontSize = textSz,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }

    if (showDiagnostics) {
        SyncDiagnosticsDialog(
            controller = controller,
            onOpenConflicts = {
                showDiagnostics = false
                onOpenConflicts()
            },
            onDismiss = { showDiagnostics = false }
        )
    }
}

@Composable
private fun SyncStatChip(
    label: String,
    value: String,
    highlightError: Boolean,
    onClick: (() -> Unit)? = null
) {
    Surface(
        color = if (highlightError) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
        else VaultDesignTokens.softWellColor(),
        shape = VaultDesignTokens.InputShape,
        border = VaultDesignTokens.cardBorderStroke(),
        modifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                text = value,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = if (highlightError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun SyncStatDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(24.dp)
            .background(VaultDesignTokens.cardBorderColor())
    )
}

@Composable
private fun SyncStatCell(
    label: String,
    value: String,
    highlightError: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    Column(
        modifier = modifier
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = if (compact) 4.dp else 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontSize = if (compact) 10.5.sp else 11.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            fontFamily = FontFamily.Monospace,
            fontSize = if (compact) 11.sp else 13.sp,
            fontWeight = FontWeight.Bold,
            color = if (highlightError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * F02：同步去向与状态诊断弹窗（回答「为什么没同步」）。
 * 纯只读：绝不修改 awaitingRestoreApproval、绝不触发任何自动同步 / 自动清除门禁。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SyncDiagnosticsDialog(
    controller: VaultAppController,
    onOpenConflicts: () -> Unit,
    onDismiss: () -> Unit
) {
    val diag = controller.diagnoseSyncStatus()
    val cfg = controller.preferences.syncConfig
    val isLocalOnly = cfg.mode == SyncMode.LOCAL_ONLY
    val isPrivateMode = cfg.mode == SyncMode.PRIVATE_SYNC_V1
    val canManualSync = controller.isUnlocked && cfg.syncEnabled &&
        !controller.privateDeviceRevoked && !isLocalOnly && !controller.isBusy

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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text("同步去向与状态诊断（为什么没同步）", style = MaterialTheme.typography.titleLarge)
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // 主诊断结论卡
                    Surface(
                        color = if (diag.isBlocked) MaterialTheme.colorScheme.errorContainer
                        else MaterialTheme.colorScheme.primaryContainer,
                        shape = VaultDesignTokens.CardShape,
                        border = VaultDesignTokens.cardBorderStroke(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = if (diag.isBlocked) Icons.Default.Warning else Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = if (diag.isBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = diag.primaryReason,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = if (diag.isBlocked) MaterialTheme.colorScheme.onErrorContainer
                                    else MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            if (diag.detail.isNotBlank()) {
                                Text(
                                    text = diag.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (diag.isBlocked) MaterialTheme.colorScheme.onErrorContainer
                                    else MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                            if (diag.actionHint.isNotBlank()) {
                                Text(
                                    text = "建议：${diag.actionHint}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (diag.isBlocked) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }

                    // 同步目标
                    Surface(
                        color = VaultDesignTokens.softWellColor(),
                        shape = VaultDesignTokens.PillShape,
                        border = VaultDesignTokens.cardBorderStroke(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "同步目标",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = diag.targetSummary,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    val diagTimeFmt = remember {
                        DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())
                    }
                    // 关键指标网格
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val localSyncText = controller.lastSyncEpochMillis
                            ?.let { diagTimeFmt.format(Instant.ofEpochMilli(it)) }
                            ?: if (diag.currentConfirmedVersion != null) "已确认" else "待确认"
                        val serverSyncText = controller.vaultSyncStatus?.updatedAt?.takeIf { it > 0L }
                            ?.let { diagTimeFmt.format(Instant.ofEpochMilli(it)) }
                            ?: if (diag.serverLatestVersion != null) "已连接" else "未获取"
                        SyncStatChip(
                            label = "本机最近同步",
                            value = localSyncText,
                            highlightError = false
                        )
                        SyncStatChip(
                            label = "服务器最新同步",
                            value = serverSyncText,
                            highlightError = false
                        )
                        SyncStatChip(
                            label = "待上传",
                            value = "${diag.pendingUploadCount} 条",
                            highlightError = diag.pendingUploadCount > 0
                        )
                        SyncStatChip(
                            label = "待处理冲突",
                            value = "${diag.pendingConflictCount} 条",
                            highlightError = diag.pendingConflictCount > 0,
                            onClick = if (diag.pendingConflictCount > 0) onOpenConflicts else null
                        )
                        SyncStatChip(
                            label = "恢复门禁",
                            value = if (diag.awaitingRestoreApproval) "已暂停自动同步" else "正常",
                            highlightError = diag.awaitingRestoreApproval
                        )
                    }

                    HorizontalDivider()
                    Text("设备回执", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    val devices = controller.vaultSyncStatus?.devices.orEmpty().filter { !it.isRevoked }
                    if (devices.isEmpty()) {
                        Text(
                            text = "尚未拉取到其他设备回执，不能据此判断其他设备已收到最新数据。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        val timeFmt = remember {
                            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault())
                        }
                        val serverVersion = diag.serverLatestVersion ?: 0L
                        devices.forEach { dev ->
                            val isBehind = serverVersion > 0L && dev.ackedVersion < serverVersion
                            Surface(
                                color = VaultDesignTokens.softWellColor(),
                                shape = VaultDesignTokens.PillShape,
                                border = VaultDesignTokens.cardBorderStroke(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${dev.name}${if (dev.isCurrent) "（本机）" else ""}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${dev.platform} · 最近活跃 ${timeFmt.format(Instant.ofEpochMilli(dev.lastSeenAt))}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    val devSyncTime = (dev.ackedAt.takeIf { it > 0L } ?: dev.lastSeenAt.takeIf { it > 0L })
                                        ?.let { timeFmt.format(Instant.ofEpochMilli(it)) }
                                    Text(
                                        text = if (dev.ackedVersion > 0L) {
                                            if (isBehind) "待更新 · ${devSyncTime ?: "未同步"}" else "已同步 · ${devSyncTime ?: "刚刚"}"
                                        } else {
                                            "待首次同步"
                                        },
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (isBehind) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                    if (!diag.hasDeviceReceipts) {
                        Text(
                            text = "说明：设备回执仅代表该设备最后一次上报的已确认版本，本机无法据此推断其他设备当前磁盘上的真实内容。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider()

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { controller.refreshVaultSyncStatus() },
                        enabled = isPrivateMode && !controller.privateDeviceRevoked,
                        shape = VaultDesignTokens.PillShape
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("刷新回执")
                    }
                    Button(
                        onClick = { controller.syncNow() },
                        enabled = canManualSync,
                        shape = VaultDesignTokens.PillShape
                    ) {
                        Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("立即手动同步")
                    }
                    if (diag.pendingConflictCount > 0) {
                        OutlinedButton(onClick = onOpenConflicts, shape = VaultDesignTokens.PillShape) {
                            Icon(Icons.Default.Warning, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("前往冲突中心")
                        }
                    }
                    TextButton(onClick = onDismiss) {
                        Text("关闭")
                    }
                }
            }
        }
    }
}

/**
 * 同步历史记录弹窗（同时展示服务端提交历史与本机同步日志）。
 */
@Composable
fun SyncHistoryDialog(
    controller: VaultAppController,
    onDismiss: () -> Unit
) {
    val fmt = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()) }
    val serverVersions = controller.vaultSyncStatus?.recentVersions.orEmpty()

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.widthIn(min = 320.dp, max = 560.dp).fillMaxWidth(),
            shape = VaultDesignTokens.CardShape,
            color = MaterialTheme.colorScheme.surface,
            border = VaultDesignTokens.cardBorderStroke()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("同步版本与操作记录", style = MaterialTheme.typography.titleLarge)
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (serverVersions.isNotEmpty()) {
                        Text("云端版本提交轨迹（方案 B 服务端）", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        serverVersions.forEach { v ->
                            Surface(
                                color = VaultDesignTokens.softWellColor(),
                                shape = VaultDesignTokens.PillShape,
                                border = VaultDesignTokens.cardBorderStroke(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("${fmt.format(Instant.ofEpochMilli(v.createdAt))} · 提交设备：${v.deviceName}", fontWeight = FontWeight.SemiBold)
                                        Text(
                                            "${v.sizeBytes} 字节",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(v.etag.take(14), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                        HorizontalDivider()
                    }
                    Text("本机近期同步日志", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    if (controller.localSyncLogs.isEmpty()) {
                        Text("本会话尚未触发同步操作。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        controller.localSyncLogs.forEach { log ->
                            Surface(
                                color = if (log.success) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                                else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                                shape = VaultDesignTokens.PillShape,
                                border = VaultDesignTokens.cardBorderStroke(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text(fmt.format(Instant.ofEpochMilli(log.timestampEpochMillis)), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                    Text(log.summary, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Button(onClick = onDismiss, shape = VaultDesignTokens.PillShape) { Text("关闭") }
                }
            }
        }
    }
}

/**
 * 2. 密码冲突处理中心弹窗（密码默认遮蔽，支持保留本机版 / 保留远端版 / 保留两个版本 / 稍后处理）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConflictResolutionDialog(
    controller: VaultAppController,
    onDismiss: () -> Unit
) {
    if (!controller.isUnlocked) return
    val conflicts = controller.pendingConflicts
    val currentEntriesByUuid = remember(controller.vaultData) {
        controller.vaultData?.entries.orEmpty().associateBy { it.uuid }
    }
    val fmt = remember { DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()) }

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
                Text("密码冲突处理中心（${conflicts.size} 条待处理）", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "多设备离线同时编辑同一账号时，两个版本均已安全保留。密码默认遮蔽，点击眼睛图标可临时核对差异。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (conflicts.isEmpty()) {
                        Surface(
                            color = VaultDesignTokens.softWellColor(),
                            shape = VaultDesignTokens.CardShape,
                            border = VaultDesignTokens.cardBorderStroke(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text("当前没有待裁决的多端冲突，所有账号版本均已清晰一致。")
                            }
                        }
                    } else {
                        conflicts.forEach { conflict ->
                            val liveEntry = currentEntriesByUuid[conflict.entryUuid]
                            val modifiedAfterConflict = controller.isConflictStaleAgainstCurrentEntry(conflict)
                            ConflictItemCard(
                                conflict = conflict,
                                liveEntrySnapshot = liveEntry?.toHistoryItem(),
                                modifiedAfterConflict = modifiedAfterConflict,
                                isBusy = controller.isBusy,
                                formatter = fmt,
                                onResolve = { choice, confirmed ->
                                    controller.resolveConflict(conflict, choice, confirmOverwriteNewer = confirmed)
                                }
                            )
                        }
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("稍后处理 / 关闭") }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConflictItemCard(
    conflict: VaultConflictRecord,
    liveEntrySnapshot: EntryHistoryItem?,
    modifiedAfterConflict: Boolean,
    isBusy: Boolean,
    formatter: DateTimeFormatter,
    onResolve: (ConflictResolutionChoice, Boolean) -> Unit
) {
    var revealPassword by remember(conflict.id) { mutableStateOf(false) }
    var confirmedOverwrite by remember(conflict.id) { mutableStateOf(false) }

    Card(
        shape = VaultDesignTokens.CardShape,
        colors = CardDefaults.cardColors(containerColor = VaultDesignTokens.softWellColor()),
        border = VaultDesignTokens.cardBorderStroke(),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(conflict.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        text = "变更字段：${conflict.changedFields.joinToString("、").ifBlank { "内容差异" }}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                IconButton(onClick = { revealPassword = !revealPassword }) {
                    Icon(
                        imageVector = if (revealPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = "切换显示明文密码"
                    )
                }
            }

            if (modifiedAfterConflict) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                    shape = VaultDesignTokens.PillShape,
                    border = VaultDesignTokens.cardBorderStroke(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = if (liveEntrySnapshot == null) {
                                "警告：该账号在冲突后已被删除，继续裁决将按旧快照重新恢复。请先点击下方二次确认。"
                            } else {
                                "警告：该账号在冲突后又被新编辑修改，直接裁决会覆盖当前最新版本（旧版仍留存在历史中）。请先核对当前最新版本并二次确认。"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        if (liveEntrySnapshot != null) {
                            ConflictSideBox("当前现网最新版本", liveEntrySnapshot, revealPassword, formatter)
                        }
                        OutlinedButton(
                            onClick = { confirmedOverwrite = !confirmedOverwrite },
                            shape = VaultDesignTokens.PillShape
                        ) {
                            Text(if (confirmedOverwrite) "✓ 已核对，允许应用旧冲突裁决" else "我已核对当前最新版本，解锁裁决按钮")
                        }
                    }
                }
            }

            ConflictSideBox(conflict.localSourceLabel.ifBlank { "本机版本" }, conflict.localSnapshot, revealPassword, formatter)
            ConflictSideBox(conflict.remoteSourceLabel.ifBlank { "远端版本" }, conflict.remoteSnapshot, revealPassword, formatter)

            val canApply = !isBusy && (!modifiedAfterConflict || confirmedOverwrite)
            val localIsDeleted = conflict.localSnapshot.isDeleted
            val remoteIsDeleted = conflict.remoteSnapshot.isDeleted
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Button(
                    enabled = canApply,
                    onClick = { onResolve(ConflictResolutionChoice.KEEP_LOCAL, confirmedOverwrite) },
                    shape = VaultDesignTokens.PillShape
                ) {
                    Text(if (localIsDeleted) "确认按本机永久删除" else "保留${conflict.localSourceLabel.ifBlank { "本机版" }}")
                }
                OutlinedButton(
                    enabled = canApply,
                    onClick = { onResolve(ConflictResolutionChoice.KEEP_REMOTE, confirmedOverwrite) },
                    shape = VaultDesignTokens.PillShape
                ) {
                    Text(if (remoteIsDeleted) "确认按远端永久删除" else "保留${conflict.remoteSourceLabel.ifBlank { "远端版" }}")
                }
                if (!localIsDeleted && !remoteIsDeleted) {
                    OutlinedButton(
                        enabled = canApply,
                        onClick = { onResolve(ConflictResolutionChoice.KEEP_BOTH, confirmedOverwrite) },
                        shape = VaultDesignTokens.PillShape
                    ) {
                        Text("保留两个版本")
                    }
                }
            }
        }
    }
}

@Composable
private fun ConflictSideBox(
    label: String,
    item: EntryHistoryItem,
    revealPassword: Boolean,
    formatter: DateTimeFormatter
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = VaultDesignTokens.PillShape,
        border = VaultDesignTokens.cardBorderStroke(),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "$label · ${if (item.isDeleted) "永久删除于" else "修改于"} ${formatter.format(Instant.ofEpochMilli(item.modifiedEpochMillis))}",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (item.isDeleted) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
            if (item.isDeleted) {
                Text(
                    text = "该端已永久删除此账号（选择此项将从密码库永久删除并写入同步删除墓碑）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            } else {
                Text("账号：${item.username.ifBlank { "-" }}", style = MaterialTheme.typography.bodySmall)
                val pwdDisplay = if (item.password.isEmpty()) "(空)" else if (revealPassword) item.password else "•••••••••• (${item.password.length}位)"
                Text("密码：$pwdDisplay", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
            if (item.notes.isNotBlank()) {
                Text("备注：${item.notes.take(80)}", style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (!item.isDeleted && item.customFields["otp"] != null) {
                Text("2FA：已配置 TOTP 密钥", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
            }
        }
    }
}

/**
 * 5. 多密码库管理中心弹窗（支持独立个人/工作/运维/2FA/离线档案切换与创建，每库完全独立）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MultiVaultManagerDialog(
    controller: VaultAppController,
    onDismiss: () -> Unit
) {
    var showCreateForm by remember { mutableStateOf(false) }
    var newVaultName by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf(VaultCategory.AUTHENTICATOR_ONLY) }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.widthIn(min = 320.dp, max = 580.dp).fillMaxWidth(),
            shape = VaultDesignTokens.CardShape,
            color = MaterialTheme.colorScheme.surface,
            border = VaultDesignTokens.cardBorderStroke()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.FolderCopy, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text("多密码库管理中心", style = MaterialTheme.typography.titleLarge)
                    }
                    OutlinedButton(onClick = { showCreateForm = !showCreateForm }, shape = VaultDesignTokens.PillShape) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (showCreateForm) "收起新建" else "新建独立库")
                    }
                }

                Text(
                    text = "每个密码库完全隔离：独立主密码、独立 .keyx 密钥文件、独立同步服务器与滚动备份目录。推荐为重要 2FA 密钥单独建立「独立 2FA 验证器库」。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (showCreateForm) {
                    Surface(
                        color = VaultDesignTokens.softWellColor(),
                        shape = VaultDesignTokens.CardShape,
                        border = VaultDesignTokens.cardBorderStroke(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("选择库用途分类", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                VaultCategory.entries.forEach { cat ->
                                    FilterChip(
                                        selected = selectedCategory == cat,
                                        onClick = {
                                            selectedCategory = cat
                                            if (newVaultName.isBlank()) newVaultName = cat.displayName
                                        },
                                        label = { Text(cat.displayName) },
                                        shape = VaultDesignTokens.PillShape
                                    )
                                }
                            }
                            OutlinedTextField(
                                value = newVaultName,
                                onValueChange = { newVaultName = it },
                                label = { Text("新密码库名称") },
                                placeholder = { Text(selectedCategory.displayName) },
                                singleLine = true,
                                shape = VaultDesignTokens.InputShape,
                                modifier = Modifier.fillMaxWidth()
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Button(
                                    onClick = {
                                        controller.createVaultProfile(newVaultName.ifBlank { selectedCategory.displayName }, selectedCategory)
                                        newVaultName = ""
                                        showCreateForm = false
                                        onDismiss()
                                    },
                                    shape = VaultDesignTokens.PillShape
                                ) {
                                    Text("创建并切换设置主密码")
                                }
                                OutlinedButton(
                                    onClick = {
                                        controller.platformBridge.pickOpenFile(
                                            title = "选择已有 .kdbx 文件作为独立密码库",
                                            extensions = listOf("kdbx")
                                        ) { file ->
                                            if (file != null) {
                                                controller.createVaultProfile(
                                                    name = newVaultName.ifBlank { file.nameWithoutExtension },
                                                    category = selectedCategory,
                                                    existingFile = file
                                                )
                                                showCreateForm = false
                                                onDismiss()
                                            }
                                        }
                                    },
                                    shape = VaultDesignTokens.PillShape
                                ) {
                                    Text("导入已有 .kdbx 档案")
                                }
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    controller.vaultProfiles.forEach { profile ->
                        val isCurrent = profile.id == controller.activeProfile.id
                        Surface(
                            color = if (isCurrent) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                            else VaultDesignTokens.softWellColor(),
                            shape = VaultDesignTokens.CardShape,
                            border = VaultDesignTokens.cardBorderStroke(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (!isCurrent) {
                                        controller.switchToVaultProfile(profile.id)
                                        onDismiss()
                                    }
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(profile.name, fontWeight = FontWeight.Bold)
                                        if (isCurrent) {
                                            Text("当前使用", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                        }
                                    }
                                    Text(
                                        text = "${profile.category.displayName} · ${profile.syncConfig.mode.displayName}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = profile.vaultFilePath,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Row {
                                    if (!isCurrent) {
                                        TextButton(onClick = {
                                            controller.switchToVaultProfile(profile.id)
                                            onDismiss()
                                        }) {
                                            Text("切换")
                                        }
                                    }
                                    if (controller.vaultProfiles.size > 1) {
                                        IconButton(onClick = { controller.removeVaultProfile(profile.id) }) {
                                            Icon(Icons.Default.Delete, contentDescription = "移出列表", tint = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                }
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
