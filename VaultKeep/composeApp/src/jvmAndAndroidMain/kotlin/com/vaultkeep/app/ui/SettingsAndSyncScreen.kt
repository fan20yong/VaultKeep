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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.theme.ThemePreference
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.core.crypto.QrCodeCodec
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.sync.AuthorizedDeviceInfo
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsAndSyncScreen(controller: VaultAppController) {
    val cfg = controller.preferences.syncConfig
    var biometricEnabled by remember(controller.currentVaultFile, controller.isUnlocked) {
        mutableStateOf(controller.hasBiometricEnrolled())
    }
    var exportedSharePair by remember { mutableStateOf<Pair<String, String>?>(null) }
    var importShareCodeText by remember { mutableStateOf("") }
    var importSharePinText by remember { mutableStateOf("") }
    var privatePairingInput by remember { mutableStateOf("") }
    var privateDeviceNameInput by remember {
        mutableStateOf(
            cfg.privateSyncDeviceName.ifBlank {
                if (controller.platformBridge.isDesktop) "Windows 电脑" else "Android 手机"
            }
        )
    }
    var newDeviceHintInput by remember { mutableStateOf("新设备") }
    var newDeviceGrantAdmin by remember { mutableStateOf(false) }
    var customPollMinutesInput by remember(cfg.foregroundPollSeconds) {
        mutableStateOf(
            if (cfg.foregroundPollSeconds >= 60 && cfg.foregroundPollSeconds % 60 == 0) {
                (cfg.foregroundPollSeconds / 60).toString()
            } else {
                ""
            }
        )
    }
    val timeFormatter = remember {
        DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    }
    var showConflictDialog by remember { mutableStateOf(false) }
    var showSyncHistoryDialog by remember { mutableStateOf(false) }
    var deviceFilter by remember { mutableStateOf("all") } // all | active | revoked
    var renameTargetDevice by remember { mutableStateOf<AuthorizedDeviceInfo?>(null) }
    var renameInputText by remember { mutableStateOf("") }
    var revokeTargetDevice by remember { mutableStateOf<AuthorizedDeviceInfo?>(null) }
    var deleteTargetDevice by remember { mutableStateOf<AuthorizedDeviceInfo?>(null) }
    var roleChangeTarget by remember { mutableStateOf<Pair<AuthorizedDeviceInfo, Boolean>?>(null) }
    var confirmPurgeRevokedDialog by remember { mutableStateOf(false) }
    var showMasterCredentialsDialog by remember { mutableStateOf(false) }
    var showAutofillRulesDialog by remember { mutableStateOf(false) }
    var showDeviceLostDialog by remember { mutableStateOf(false) }
    var rotationEntry by remember { mutableStateOf<VaultEntry?>(null) }

    val backgroundSyncState = controller.backgroundSyncStateSummary()
    val backgroundSyncLabel = backgroundSyncState.first
    val backgroundSyncDotColor = when {
        backgroundSyncLabel == "已同步" || backgroundSyncLabel.startsWith("纯本地") -> MaterialTheme.colorScheme.primary
        backgroundSyncLabel.startsWith("待上传") -> MaterialTheme.colorScheme.tertiary
        backgroundSyncLabel == "等待解锁" || backgroundSyncLabel == "同步已暂停" -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }

    val phone = mobileLayout
    val cardInset = if (phone) 12.dp else 18.dp
    val rowGap = if (phone) 7.dp else 12.dp
    ScrollablePage(
        verticalArrangement = Arrangement.spacedBy(if (phone) 9.dp else 16.dp)
    ) {
        Text(if (phone) "设置 · ${controller.activeProfile.name}" else "多端同步与安全设置（${controller.activeProfile.name}）", style = MaterialTheme.typography.titleLarge)

        // 后台同步状态胶囊：一眼判断等待解锁 / 异常 / 待上传 / 已同步
        Surface(
            color = VaultDesignTokens.softWellColor(),
            shape = VaultDesignTokens.PillShape,
            border = VaultDesignTokens.cardBorderStroke(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .background(backgroundSyncDotColor, CircleShape)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "后台同步状态：$backgroundSyncLabel",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        // ==================== 0. 多设备同步管理中心（含服务端设备回执） ====================
        SyncCenterDashboardCard(
            controller = controller,
            onOpenConflicts = { showConflictDialog = true },
            onOpenHistory = { showSyncHistoryDialog = true }
        )

        // ==================== 1. 多模式同步配置 ====================
        Card(
            shape = VaultDesignTokens.CardShape,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = VaultDesignTokens.cardBorderStroke(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(cardInset),
                verticalArrangement = Arrangement.spacedBy(rowGap)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.CloudSync, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(if (phone) "同步方式" else "多端同步方式（随时自由切换）", style = MaterialTheme.typography.titleMedium)
                }

                SyncMode.entries.forEach { mode ->
                    val selected = cfg.mode == mode
                    Surface(
                        color = if (selected) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        } else {
                            VaultDesignTokens.softWellColor()
                        },
                        shape = VaultDesignTokens.InputShape,
                        border = VaultDesignTokens.cardBorderStroke(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .selectable(selected, role = Role.RadioButton) { controller.updateSyncConfig(cfg.copy(mode = mode)) }
                                .padding(horizontal = if (phone) 12.dp else 10.dp, vertical = if (phone) 9.dp else 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(if (phone) mode.mobileLabel() else mode.displayName,
                                    style = if (phone) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium)
                                if (!phone || selected) Text(
                                    mode.description,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                // 动态参数表单
                when (cfg.mode) {
                    SyncMode.LOCAL_ONLY -> {
                        if (!phone) Text(
                            text = "纯离线模式不会发起任何网络请求，你可以通过下方「加密备份导出」手动跨设备拷贝 .kdbx 文件。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    SyncMode.PRIVATE_SYNC_V1 -> {
                        val isPaired = cfg.privateSyncAccessToken.isNotBlank() && cfg.privateSyncUrl.isNotBlank()
                        val canManageDevices = controller.currentDeviceCanManage != false
                        LaunchedEffect(isPaired, cfg.privateSyncDeviceId, cfg.privateSyncUrl, controller.privateDeviceRevoked) {
                            if (isPaired && !controller.privateDeviceRevoked && controller.currentDeviceCanManage == null) {
                                controller.refreshAuthorizedDevices()
                            }
                        }
                        Surface(
                            color = if (controller.privateDeviceRevoked) {
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
                            } else {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                            },
                            shape = VaultDesignTokens.InputShape,
                            border = VaultDesignTokens.cardBorderStroke(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "实时推送状态：${controller.privateWsStatusText}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (isPaired) {
                                    Text(
                                        text = "服务器：${cfg.privateSyncServerName.ifBlank { "私人同步服" }}（${cfg.privateSyncUrl}）",
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                    Text(
                                        text = "本机设备：${cfg.privateSyncDeviceName}（${cfg.privateSyncDeviceId}） · 库 ID：${cfg.privateSyncVaultId.take(12)}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontFamily = FontFamily.Monospace
                                    )
                                    val roleSummary = when (controller.currentDeviceCanManage) {
                                        true -> "设备权限：管理员设备（可签发配对码、授权与吊销其他设备）"
                                        false -> "设备权限：普通同步设备（仅同步当前库，不可签发配对码）"
                                        null -> "设备权限：正在同步或点击下方「刷新列表」获取"
                                    }
                                    Text(
                                        text = roleSummary,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = when (controller.currentDeviceCanManage) {
                                            true -> MaterialTheme.colorScheme.primary
                                            false -> MaterialTheme.colorScheme.tertiary
                                            null -> MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                } else {
                                    Text(
                                        text = "本机尚未配对授权：请在下方粘贴或扫码输入「一次性配对码」（配对即接入你的私人同步空间，支持随时单设备吊销）。",
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            }
                        }

                        if (!isPaired || controller.privateDeviceRevoked) {
                            CompactInputField(
                                value = privateDeviceNameInput,
                                onValueChange = { privateDeviceNameInput = it },
                                label = "本机设备名称（用于设备列表与吊销识别）",
                                placeholder = "如：主力电脑 / 安卓手机",
                                modifier = Modifier.fillMaxWidth()
                            )
                            CompactInputField(
                                value = privatePairingInput,
                                onValueChange = { privatePairingInput = it },
                                label = "一次性配对码（vaultkeep-pair://v1/...）",
                                placeholder = "粘贴或扫码填入配对码",
                                singleLine = false,
                                minHeight = 58.dp,
                                modifier = Modifier.fillMaxWidth()
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(if (phone) 5.dp else 8.dp)
                            ) {
                                PageAction(
                                    onClick = {
                                        controller.scanQrForPairingBundle { scanned ->
                                            privatePairingInput = scanned
                                        }
                                    },
                                    enabled = !controller.isBusy
                                ) {
                                    Icon(Icons.Default.PhotoCamera, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (phone) "扫码填入" else "摄像头扫码填入")
                                }
                                PageAction(
                                    primary = true,
                                    onClick = {
                                        controller.redeemPrivatePairingBundle(
                                            bundleText = privatePairingInput,
                                            deviceName = privateDeviceNameInput,
                                            downloadToLocal = false
                                        ) { ok, _ ->
                                            if (ok) privatePairingInput = ""
                                        }
                                    },
                                    enabled = !controller.isBusy && privatePairingInput.isNotBlank()
                                ) {
                                    Text(if (phone) "配对并启用同步" else "完成单设备授权配对并启用实时同步")
                                }
                            }
                        } else {
                            if (controller.currentDeviceCanManage == false) {
                                Surface(
                                    color = VaultDesignTokens.softWellColor(),
                                    shape = VaultDesignTokens.InputShape,
                                    border = VaultDesignTokens.cardBorderStroke(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = "当前设备为普通同步设备，无法直接签发新设备配对码",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            text = "请前往任意一台「管理员设备」生成配对码，或在管理员设备的「已授权设备管理」中将本机设为管理员，然后点击下方刷新权限即可生效。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        PageAction(
                                            onClick = { controller.refreshAuthorizedDevices() },
                                            enabled = !controller.isBusy
                                        ) {
                                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("刷新本机权限")
                                        }
                                    }
                                }
                            } else {
                                // 为第二台电脑或手机签发 10 分钟一次性配对码（输入框与按钮严格等高单行对齐）
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    CompactInputField(
                                        value = newDeviceHintInput,
                                        onValueChange = { newDeviceHintInput = it },
                                        placeholder = "新设备备注名（如：办公电脑）",
                                        minHeight = if (phone) 36.dp else 38.dp,
                                        modifier = Modifier.weight(1f)
                                    )
                                    PageAction(
                                        primary = true,
                                        onClick = {
                                            val grantAdmin = newDeviceGrantAdmin
                                            controller.createNewDevicePairingBundle(newDeviceHintInput, grantManage = grantAdmin)
                                            newDeviceGrantAdmin = false
                                        },
                                        enabled = !controller.isBusy,
                                        modifier = Modifier.height(if (phone) 36.dp else 38.dp)
                                    ) {
                                        Text(if (phone) "生成配对码" else "生成新设备配对码", maxLines = 1, softWrap = false)
                                    }
                                }
                                if (controller.currentDeviceCanManage == true) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Checkbox(
                                            checked = newDeviceGrantAdmin,
                                            onCheckedChange = { newDeviceGrantAdmin = it },
                                            enabled = !controller.isBusy
                                        )
                                        Text(
                                            text = "同时授予管理员权限（可签发配对码与吊销设备，仅建议本人主力设备勾选）",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (newDeviceGrantAdmin) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }

                            controller.generatedPairingBundle?.let { bundle ->
                                val pairQr = remember(bundle) {
                                    runCatching { QrCodeCodec.encodeQrMatrix(bundle, size = 220) }.getOrNull()
                                }
                                Surface(
                                    color = VaultDesignTokens.softWellColor(),
                                    shape = VaultDesignTokens.InputShape,
                                    border = VaultDesignTokens.cardBorderStroke(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(if (phone) 5.dp else 8.dp)) {
                                        Text(
                                            text = if (controller.generatedPairingGrantsAdmin) {
                                                "一次性管理员设备配对码（10 分钟有效，用完即废 · 新设备将获得管理员权限）"
                                            } else {
                                                "一次性新设备配对码（10 分钟有效，用完即废 · 新设备可直接扫码）"
                                            },
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (controller.generatedPairingGrantsAdmin) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                        )
                                        if (pairQr != null) {
                                            Box(
                                                modifier = Modifier
                                                    .size(180.dp)
                                                    .background(Color.White, VaultDesignTokens.InputShape)
                                                    .padding(8.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                QrMatrixCanvas(matrix = pairQr, modifier = Modifier.fillMaxSize())
                                            }
                                        }
                                        Text(bundle.take(72) + "...", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelMedium)
                                        PageAction(onClick = {
                                            controller.copySecret("新设备配对码", bundle, isSensitive = true)
                                        }) {
                                            Icon(Icons.Default.ContentCopy, contentDescription = null)
                                            Spacer(Modifier.width(4.dp))
                                            Text("安全复制配对码发给新设备")
                                        }
                                    }
                                }
                            }

                            HorizontalDivider()
                            val activeDevicesCount = controller.authorizedDevices.count { !it.isRevoked }
                            val revokedDevicesCount = controller.authorizedDevices.count { it.isRevoked }
                            val activeAdminCount = controller.authorizedDevices.count { !it.isRevoked && it.canManage }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalArrangement = Arrangement.spacedBy(if (phone) 3.dp else 6.dp)
                            ) {
                                Column {
                                    Text(
                                        text = if (canManageDevices) "已授权设备管理（权限 / 重命名 / 吊销 / 删除）" else "已授权设备列表",
                                        style = MaterialTheme.typography.titleMedium
                                    )
                                    if (controller.authorizedDevices.isNotEmpty()) {
                                        Text(
                                            text = "活跃 $activeDevicesCount 台（管理员 $activeAdminCount 台） · 已吊销 $revokedDevicesCount 台",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (revokedDevicesCount > 0 && canManageDevices) {
                                        TextButton(
                                            enabled = !controller.isBusy,
                                            onClick = { confirmPurgeRevokedDialog = true }
                                        ) {
                                            Icon(
                                                Icons.Default.DeleteSweep,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text("清理已吊销 ($revokedDevicesCount)", color = MaterialTheme.colorScheme.error)
                                        }
                                    }
                                    TextButton(
                                        enabled = !controller.isBusy,
                                        onClick = { controller.refreshAuthorizedDevices() }
                                    ) {
                                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("刷新列表")
                                    }
                                }
                            }

                            if (controller.authorizedDevices.isNotEmpty() && revokedDevicesCount > 0) {
                                CompactSegmentBar(
                                    options = listOf(
                                        "all" to "全部 (${controller.authorizedDevices.size})",
                                        "active" to "仅活跃 ($activeDevicesCount)",
                                        "revoked" to "已吊销 ($revokedDevicesCount)"
                                    ),
                                    selected = deviceFilter,
                                    onSelect = { deviceFilter = it }
                                )
                            }

                            val displayedDevices = when (deviceFilter) {
                                "active" -> controller.authorizedDevices.filter { !it.isRevoked }
                                "revoked" -> controller.authorizedDevices.filter { it.isRevoked }
                                else -> controller.authorizedDevices
                            }

                            if (controller.authorizedDevices.isEmpty()) {
                                Text(
                                    text = "点击「刷新列表」查看所有已授权设备。",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else if (displayedDevices.isEmpty()) {
                                Text(
                                    text = "当前筛选分类下暂无设备记录。",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                displayedDevices.forEach { dev ->
                                    Surface(
                                        color = if (dev.isRevoked) {
                                            VaultDesignTokens.softWellColor().copy(alpha = 0.6f)
                                        } else {
                                            VaultDesignTokens.softWellColor()
                                        },
                                        shape = VaultDesignTokens.InputShape,
                                        border = VaultDesignTokens.cardBorderStroke(),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        AdaptiveSingleRow(
                                            breakWidth = 540.dp,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                            horizontalSpacing = 10.dp,
                                            verticalSpacing = 4.dp,
                                            leading = {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Icon(
                                                        imageVector = if (dev.platform.equals("Android", ignoreCase = true)) {
                                                            Icons.Default.PhoneAndroid
                                                        } else {
                                                            Icons.Default.Computer
                                                        },
                                                        contentDescription = null,
                                                        tint = if (dev.isRevoked) {
                                                            MaterialTheme.colorScheme.onSurfaceVariant
                                                        } else {
                                                            MaterialTheme.colorScheme.primary
                                                        },
                                                        modifier = Modifier.size(20.dp)
                                                    )
                                                    Spacer(Modifier.width(8.dp))
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        val statusTag = when {
                                                            dev.isRevoked -> "已吊销"
                                                            dev.isCurrent -> "本机"
                                                            else -> "活跃"
                                                        }
                                                        val roleTag = when {
                                                            dev.isRevoked || !dev.hasRoleInfo -> ""
                                                            dev.canManage -> " · 管理员"
                                                            else -> " · 普通设备"
                                                        }
                                                        Text(
                                                            text = "${dev.name} [${dev.platform} · $statusTag$roleTag]",
                                                            fontWeight = FontWeight.SemiBold,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            color = if (dev.isRevoked) {
                                                                MaterialTheme.colorScheme.onSurfaceVariant
                                                            } else {
                                                                MaterialTheme.colorScheme.onSurface
                                                            }
                                                        )
                                                        Text(
                                                            text = "${dev.deviceId} · 最近活跃 ${timeFormatter.format(Instant.ofEpochMilli(dev.lastSeenAt))}",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                            },
                                            trailing = {
                                                FlowRow(
                                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                                ) {
                                                    val actionPad = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                                    if (!dev.isRevoked && (dev.isCurrent || canManageDevices)) {
                                                        TextButton(
                                                            enabled = !controller.isBusy,
                                                            contentPadding = actionPad,
                                                            onClick = {
                                                                renameTargetDevice = dev
                                                                renameInputText = dev.name
                                                            }
                                                        ) {
                                                            Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(15.dp))
                                                            Spacer(Modifier.width(3.dp))
                                                            Text("重命名", fontSize = 12.5.sp)
                                                        }
                                                    }
                                                    if (controller.currentDeviceCanManage == true && !dev.isRevoked && dev.hasRoleInfo) {
                                                        if (!dev.canManage) {
                                                            TextButton(
                                                                enabled = !controller.isBusy,
                                                                contentPadding = actionPad,
                                                                onClick = { roleChangeTarget = dev to true }
                                                            ) {
                                                                Text("设为管理员", fontSize = 12.5.sp)
                                                            }
                                                        } else if (activeAdminCount > 1) {
                                                            TextButton(
                                                                enabled = !controller.isBusy,
                                                                contentPadding = actionPad,
                                                                onClick = { roleChangeTarget = dev to false }
                                                            ) {
                                                                Text("取消管理员", fontSize = 12.5.sp)
                                                            }
                                                        }
                                                    }
                                                    if (canManageDevices && !dev.isRevoked && !dev.isCurrent) {
                                                        TextButton(
                                                            enabled = !controller.isBusy,
                                                            contentPadding = actionPad,
                                                            onClick = { revokeTargetDevice = dev }
                                                        ) {
                                                            Text("吊销授权", fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error)
                                                        }
                                                    }
                                                    if (canManageDevices && !dev.isCurrent) {
                                                        TextButton(
                                                            enabled = !controller.isBusy,
                                                            contentPadding = actionPad,
                                                            onClick = { deleteTargetDevice = dev }
                                                        ) {
                                                            Icon(
                                                                Icons.Default.Delete,
                                                                contentDescription = null,
                                                                tint = MaterialTheme.colorScheme.error,
                                                                modifier = Modifier.size(15.dp)
                                                            )
                                                            Spacer(Modifier.width(3.dp))
                                                            Text(
                                                                text = if (dev.isRevoked) "删除记录" else "吊销并删除",
                                                                fontSize = 12.5.sp,
                                                                color = MaterialTheme.colorScheme.error
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                            }

                            renameTargetDevice?.let { target ->
                                AlertDialog(
                                    onDismissRequest = { renameTargetDevice = null },
                                    title = { Text("重命名设备") },
                                    text = {
                                        Column(verticalArrangement = Arrangement.spacedBy(if (phone) 5.dp else 8.dp)) {
                                            Text(
                                                text = "设备 ID：${target.deviceId}（${target.platform}）",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            OutlinedTextField(
                                                value = renameInputText,
                                                onValueChange = { renameInputText = it.take(64) },
                                                label = { Text("设备名称（如：家用台式机 / 办公电脑 / 主力手机）") },
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                    },
                                    confirmButton = {
                                        PageAction(
                                            primary = true,
                                            enabled = renameInputText.trim().isNotEmpty(),
                                            onClick = {
                                                val next = renameInputText.trim()
                                                renameTargetDevice = null
                                                controller.renameAuthorizedDevice(target.deviceId, next)
                                            }
                                        ) {
                                            Text("保存名称")
                                        }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { renameTargetDevice = null }) {
                                            Text("取消")
                                        }
                                    }
                                )
                            }

                            roleChangeTarget?.let { (target, makeAdmin) ->
                                AlertDialog(
                                    onDismissRequest = { roleChangeTarget = null },
                                    title = { Text(if (makeAdmin) "确认设为管理员设备？" else "确认取消管理员权限？") },
                                    text = {
                                        Text(
                                            if (makeAdmin) {
                                                "将「${target.name}」（${target.deviceId}）设为管理员后，该设备可以签发新设备配对码、调整设备权限并吊销其他设备。请仅授予本人信任的主力设备。"
                                            } else {
                                                val selfHint = if (target.isCurrent) "（取消本机管理员后，本机将不能再签发配对码或吊销其他设备，须由其余管理员设备重新授权）" else ""
                                                "将取消「${target.name}」（${target.deviceId}）的管理员权限，但保留其正常密码库同步读写能力。$selfHint"
                                            }
                                        )
                                    },
                                    confirmButton = {
                                        PageAction(
                                            primary = true,
                                            onClick = {
                                                roleChangeTarget = null
                                                controller.setAuthorizedDeviceAdminRole(target.deviceId, makeAdmin)
                                            }
                                        ) {
                                            Text(if (makeAdmin) "确认设为管理员" else "确认取消管理员")
                                        }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { roleChangeTarget = null }) {
                                            Text("取消")
                                        }
                                    }
                                )
                            }

                            revokeTargetDevice?.let { target ->
                                AlertDialog(
                                    onDismissRequest = { revokeTargetDevice = null },
                                    title = { Text("确认吊销设备授权？") },
                                    text = {
                                        Text("吊销「${target.name}」（${target.deviceId}）后，该设备会立即断开实时连接并无法再上传或下载密文（记录会保留在已吊销分类，稍后也可删除）。")
                                    },
                                    confirmButton = {
                                        PageAction(
                                            primary = true,
                                            onClick = {
                                                revokeTargetDevice = null
                                                controller.revokeAuthorizedDevice(target.deviceId)
                                            }
                                        ) {
                                            Text("确认吊销")
                                        }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { revokeTargetDevice = null }) {
                                            Text("取消")
                                        }
                                    }
                                )
                            }

                            deleteTargetDevice?.let { target ->
                                AlertDialog(
                                    onDismissRequest = { deleteTargetDevice = null },
                                    title = { Text(if (target.isRevoked) "删除已吊销设备记录？" else "吊销并永久删除该设备？") },
                                    text = {
                                        Text(
                                            if (target.isRevoked) {
                                                "将从服务器彻底移除「${target.name}」（${target.deviceId}）的设备记录与回执，不会影响已同步的密码库密文与历史版本。"
                                            } else {
                                                "将立即切断「${target.name}」（${target.deviceId}）的访问授权并彻底移除其记录，该设备后续将无法同步。不会影响密码库数据。"
                                            }
                                        )
                                    },
                                    confirmButton = {
                                        PageAction(
                                            primary = true,
                                            onClick = {
                                                deleteTargetDevice = null
                                                controller.deleteAuthorizedDevice(target.deviceId)
                                            }
                                        ) {
                                            Text("确认删除")
                                        }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { deleteTargetDevice = null }) {
                                            Text("取消")
                                        }
                                    }
                                )
                            }

                            if (confirmPurgeRevokedDialog) {
                                val revokedTargets = controller.authorizedDevices.filter { it.isRevoked && !it.isCurrent }
                                val previewNames = revokedTargets.take(8).joinToString("\n") { d ->
                                    "• ${d.name} [${d.platform}] (${d.deviceId})"
                                } + if (revokedTargets.size > 8) "\n……等共 ${revokedTargets.size} 台" else ""
                                AlertDialog(
                                    onDismissRequest = { confirmPurgeRevokedDialog = false },
                                    title = { Text("确认清理已预览的 ${revokedTargets.size} 台已吊销设备？") },
                                    text = {
                                        Column(verticalArrangement = Arrangement.spacedBy(if (phone) 5.dp else 8.dp)) {
                                            Text("仅永久删除以下已吊销设备记录（按显式设备 ID 精确清理，不影响活跃设备、密码库密文与版本历史）：")
                                            if (previewNames.isNotBlank()) {
                                                Text(
                                                    text = previewNames,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontFamily = FontFamily.Monospace
                                                )
                                            }
                                        }
                                    },
                                    confirmButton = {
                                        PageAction(
                                            primary = true,
                                            enabled = revokedTargets.isNotEmpty(),
                                            onClick = {
                                                val idsToPurge = revokedTargets.map { it.deviceId }
                                                confirmPurgeRevokedDialog = false
                                                controller.purgeRevokedAuthorizedDevices(idsToPurge)
                                            }
                                        ) {
                                            Text("确认精确清理 (${revokedTargets.size})")
                                        }
                                    },
                                    dismissButton = {
                                        TextButton(onClick = { confirmPurgeRevokedDialog = false }) {
                                            Text("取消")
                                        }
                                    }
                                )
                            }

                            PageAction(
                                onClick = { controller.disconnectPrivateSyncBinding() },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("断开本机绑定（保留本地与远端密文）")
                            }
                        }
                    }

                    SyncMode.LOCAL_FOLDER -> {
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CompactInputField(
                                value = cfg.localFolderPath,
                                onValueChange = { controller.updateSyncConfig(cfg.copy(localFolderPath = it)) },
                                label = "同步目录路径（Syncthing / OneDrive 文件夹）",
                                placeholder = "选择或输入本地同步文件夹路径",
                                modifier = Modifier.weight(1f)
                            )
                            PageAction(
                                onClick = {
                                    controller.platformBridge.pickDirectory("选择同步目录") { dir ->
                                        if (dir != null) controller.updateSyncConfig(cfg.copy(localFolderPath = dir.absolutePath))
                                    }
                                },
                                modifier = Modifier.height(if (phone) 38.dp else 40.dp)
                            ) {
                                Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                            }
                        }
                        CompactInputField(
                            value = cfg.remoteFileName,
                            onValueChange = { controller.updateSyncConfig(cfg.copy(remoteFileName = it)) },
                            label = "同步文件名",
                            placeholder = "vault.kdbx",
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    SyncMode.WEBDAV, SyncMode.SELF_HOSTED_SERVER -> {
                        val isSelfHosted = cfg.mode == SyncMode.SELF_HOSTED_SERVER
                        if (isSelfHosted) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
                                shape = VaultDesignTokens.InputShape,
                                border = VaultDesignTokens.cardBorderStroke(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "2C2G 服务器建议：支持 Tailscale 私网免公网端口，或直连 HTTPS + 64 位证书指纹锁定；建议本地启用 .keyx 密钥文件且永不上云。",
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }
                        CompactInputField(
                            value = cfg.webDavUrl,
                            onValueChange = { controller.updateSyncConfig(cfg.copy(webDavUrl = it, webDavPassword = "", syncEnabled = false)) },
                            label = if (isSelfHosted) "自建同步服地址" else "WebDAV 目录地址",
                            placeholder = if (isSelfHosted) "https://sync.example.com:18443/v_xxx" else "https://dav.jianguoyun.com/dav/VaultKeep",
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (phone) {
                            CompactInputField(
                                value = cfg.remoteFileName,
                                onValueChange = { controller.updateSyncConfig(cfg.copy(remoteFileName = it)) },
                                label = "远端文件名",
                                placeholder = "vault.kdbx",
                                modifier = Modifier.fillMaxWidth()
                            )
                            CompactInputField(
                                value = cfg.webDavUsername,
                                onValueChange = { controller.updateSyncConfig(cfg.copy(webDavUsername = it)) },
                                label = "WebDAV 用户名",
                                placeholder = "输入账号名",
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CompactInputField(
                                    value = cfg.remoteFileName,
                                    onValueChange = { controller.updateSyncConfig(cfg.copy(remoteFileName = it)) },
                                    label = "远端文件名",
                                    placeholder = "vault.kdbx",
                                    modifier = Modifier.weight(1f)
                                )
                                CompactInputField(
                                    value = cfg.webDavUsername,
                                    onValueChange = { controller.updateSyncConfig(cfg.copy(webDavUsername = it)) },
                                    label = "WebDAV 用户名",
                                    placeholder = "输入账号名",
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        CompactInputField(
                            value = cfg.webDavPassword,
                            onValueChange = { controller.updateSyncConfig(cfg.copy(webDavPassword = it)) },
                            label = "WebDAV 独立传输密码（切勿与主密码相同）",
                            placeholder = "输入独立应用密码",
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        CompactInputField(
                            value = cfg.tlsCertSha256Pin,
                            onValueChange = { controller.updateSyncConfig(cfg.copy(tlsCertSha256Pin = it.trim())) },
                            label = "可选：自签名 TLS 证书 SHA-256 指纹（64 位十六进制）",
                            placeholder = "留空则使用系统受信任证书",
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    SyncMode.LAN_DIRECT -> {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.4f),
                            shape = VaultDesignTokens.InputShape,
                            border = VaultDesignTokens.cardBorderStroke(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(if (phone) 5.dp else 8.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Wifi, contentDescription = null)
                                    Spacer(Modifier.width(8.dp))
                                    Text("作为局域网被连接方（如电脑端点击开启）", fontWeight = FontWeight.SemiBold)
                                }
                                if (controller.lanServerRunning) {
                                    val ipText = controller.lanServerIps.firstOrNull() ?: "请查看本机 Wi-Fi IP"
                                    Text(
                                        text = "本机地址：$ipText:${controller.lanServerPort}\n5 分钟配对密钥：${controller.lanServerPairingCode}",
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        PageAction(onClick = { controller.copySecret("配对密钥", controller.lanServerPairingCode) }) {
                                            Text("复制配对密钥")
                                        }
                                        PageAction(onClick = { controller.stopLanSyncServer() }) {
                                            Text("关闭局域网共享")
                                        }
                                    }
                                } else {
                                    PageAction(onClick = { controller.startLanSyncServer(cfg.lanPeerPort) }) {
                                        Text("开启本机局域网加密同步接收")
                                    }
                                }
                            }
                        }

                        HorizontalDivider()
                        Text("连接局域网另一台设备（零外网直连）", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CompactInputField(
                                value = cfg.lanPeerHost,
                                onValueChange = { controller.updateSyncConfig(cfg.copy(lanPeerHost = it)) },
                                label = "对端局域网 IP",
                                placeholder = "192.168.x.x",
                                modifier = Modifier.weight(2f)
                            )
                            CompactInputField(
                                value = cfg.lanPeerPort.toString(),
                                onValueChange = { v ->
                                    v.toIntOrNull()?.let { controller.updateSyncConfig(cfg.copy(lanPeerPort = it)) }
                                },
                                label = "端口",
                                placeholder = "18444",
                                modifier = Modifier.weight(1f)
                            )
                        }
                        CompactInputField(
                            value = cfg.lanPairingCode,
                            onValueChange = { controller.updateSyncConfig(cfg.copy(lanPairingCode = it.trim().take(22))) },
                            label = "对端屏幕显示的 22 位配对密钥",
                            placeholder = "输入 22 位配对密钥",
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                if (cfg.mode != SyncMode.LOCAL_ONLY) {
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("当前库同步总开关", fontWeight = FontWeight.SemiBold)
                            Text(
                                "关闭后立即停止一切自动与手动远端传输，保留本地修改",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = cfg.syncEnabled,
                            onCheckedChange = { controller.updateSyncConfig(cfg.copy(syncEnabled = it)) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val delayLabel = when (cfg.autoUploadDebounceMillis) {
                                500L -> "0.5 秒极速"
                                1500L -> "1.5 秒防抖"
                                else -> "${cfg.autoUploadDebounceMillis / 1000L} 秒延迟"
                            }
                            Text("保存后自动上传（$delayLabel）")
                            Text(
                                "待上传变更：${controller.pendingLocalUploadCount} 次",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = cfg.autoSyncOnSave,
                            enabled = cfg.syncEnabled,
                            onCheckedChange = { controller.updateSyncConfig(cfg.copy(autoSyncOnSave = it)) }
                        )
                    }

                    if (cfg.autoSyncOnSave && cfg.syncEnabled) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("保存后自动上传延迟", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            CompactSegmentBar(
                                options = listOf(
                                    500L to "0.5秒",
                                    1500L to "1.5秒",
                                    5000L to "5秒",
                                    30000L to "30秒"
                                ),
                                selected = cfg.autoUploadDebounceMillis,
                                onSelect = { ms -> controller.updateSyncConfig(cfg.copy(autoUploadDebounceMillis = ms)) }
                            )
                        }
                    }

                    if (cfg.mode == SyncMode.PRIVATE_SYNC_V1) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("WebSocket 实时秒级推送")
                                Text(
                                    "开启后他端改动 1-2 秒到达；关闭后仅按下方定时周期或手动同步",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = cfg.realtimePushEnabled,
                                enabled = cfg.syncEnabled,
                                onCheckedChange = { controller.updateSyncConfig(cfg.copy(realtimePushEnabled = it)) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("解锁/回前台自动拉取（轻量 HEAD 探测）")
                            Text(
                                "远端无变化仅耗约 200 字节，零解密零写盘",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = cfg.autoPullOnUnlock,
                            enabled = cfg.syncEnabled,
                            onCheckedChange = { controller.updateSyncConfig(cfg.copy(autoPullOnUnlock = it)) }
                        )
                    }

                    if (cfg.mode != SyncMode.LAN_DIRECT && cfg.syncEnabled) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("定时同步检查间隔", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                listOf(
                                    0 to "关闭",
                                    60 to "1分",
                                    300 to "5分"
                                ).forEach { (sec, label) ->
                                    CompactPillToggle(
                                        label = label,
                                        selected = cfg.foregroundPollSeconds == sec,
                                        onClick = {
                                            controller.updateSyncConfig(cfg.copy(foregroundPollSeconds = sec))
                                            controller.showMessage(
                                                if (sec == 0) "已关闭定时轮询检查"
                                                else "已将定时同步间隔设置为：$label"
                                            )
                                        }
                                    )
                                }
                                CompactInputField(
                                    value = customPollMinutesInput,
                                    onValueChange = { v -> customPollMinutesInput = v.filter { it.isDigit() }.take(4) },
                                    placeholder = "自定义(分)",
                                    minHeight = 32.dp,
                                    modifier = Modifier.weight(1f)
                                )
                                PageAction(
                                    onClick = {
                                        val mins = customPollMinutesInput.toIntOrNull()
                                        if (mins == null || mins !in 1..1440) {
                                            controller.showMessage("请输入 1 到 1440 之间的整数分钟")
                                        } else {
                                            controller.updateSyncConfig(
                                                cfg.copy(
                                                    foregroundPollSeconds = mins * 60,
                                                    androidPeriodicMinutes = mins
                                                )
                                            )
                                            controller.showMessage("已设置自定义定时同步：每 $mins 分钟检查一次")
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.height(32.dp)
                                ) {
                                    Text("应用", fontSize = 12.sp, maxLines = 1, softWrap = false)
                                }
                            }
                            Surface(
                                color = VaultDesignTokens.softWellColor(),
                                shape = VaultDesignTokens.InputShape,
                                border = VaultDesignTokens.cardBorderStroke(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                val lastTimeText = controller.lastSyncEpochMillis?.let {
                                    " · 上次 ${timeFormatter.format(Instant.ofEpochMilli(it))}"
                                }.orEmpty()
                                Text(
                                    text = "生效策略：${controller.syncScheduleSummary()}$lastTimeText",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                                )
                            }
                        }
                    }

                    // F12：后台同步能力边界（默认紧凑折叠，点击展开完整说明）
                    var showSyncBoundaryDetail by remember { mutableStateOf(false) }
                    Surface(
                        color = VaultDesignTokens.softWellColor(),
                        shape = VaultDesignTokens.InputShape,
                        border = VaultDesignTokens.cardBorderStroke(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showSyncBoundaryDetail = !showSyncBoundaryDetail }
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.CloudSync,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "后台同步运行边界说明",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = if (showSyncBoundaryDetail) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            if (showSyncBoundaryDetail) {
                                Text(
                                    text = "桌面端在窗口打开或最小化常驻系统托盘期间，支持保存后自动防抖上传、WebSocket 实时推送及定时检查。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (controller.platformBridge.isDesktop) MaterialTheme.colorScheme.onSurface
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "Android 端支持解锁拉取、保存后自动上传、回前台检查与系统自动填充；受 Android 后台省电策略限制，App 彻底被杀后台期间不会静默拉起定时同步，下次解锁或唤醒自动填充时将自动同步。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (controller.platformBridge.isDesktop) MaterialTheme.colorScheme.onSurfaceVariant
                                    else MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PageAction(
                            onClick = { controller.testSyncConnection() },
                            enabled = !controller.isBusy,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("测试连接")
                        }
                        PageAction(
                            primary = true,
                            onClick = { controller.syncNow() },
                            enabled = !controller.isBusy && cfg.syncEnabled,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (phone) "立即同步" else "立即双向同步")
                        }
                    }

                    // 多设备加密配置一键导入/导出（免手输 64 位证书指纹）
                    if (cfg.mode == SyncMode.WEBDAV || cfg.mode == SyncMode.SELF_HOSTED_SERVER) {
                        HorizontalDivider()
                        Text("配置码 5 分钟内可复用，不含密码和 .keyx。请分开传递配置码与密钥。", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PageAction(
                                onClick = { exportedSharePair = controller.exportSyncShareCode() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("生成加密配对码")
                            }
                            if (exportedSharePair != null) {
                                PageAction(
                                    onClick = {
                                        controller.copySecret(
                                            "多设备同步配置码",
                                            exportedSharePair!!.second,
                                            isSensitive = true
                                        )
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("复制配置码")
                                }
                            }
                        }
                        exportedSharePair?.let { (pin, code) ->
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                                shape = VaultDesignTokens.InputShape,
                                border = VaultDesignTokens.cardBorderStroke(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("5 分钟内有效的密钥：$pin", fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                                    TextButton(onClick = { controller.copySecret("配置密钥", pin) }) { Text("复制配置密钥") }
                                    Text(code.take(64) + "...", style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
                                }
                            }
                        }
                        CompactInputField(
                            value = importShareCodeText,
                            onValueChange = { importShareCodeText = it },
                            label = "在新设备粘贴 vaultkeep-sync://v2/... 配置码",
                            placeholder = "vaultkeep-sync://v2/...",
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            CompactInputField(
                                value = importSharePinText,
                                onValueChange = { importSharePinText = it.trim().take(22) },
                                placeholder = "22 位配置密钥",
                                minHeight = if (phone) 36.dp else 38.dp,
                                modifier = Modifier.weight(1f)
                            )
                            PageAction(
                                primary = true,
                                onClick = {
                                    if (controller.importSyncShareCode(importShareCodeText, importSharePinText)) {
                                        importShareCodeText = ""
                                        importSharePinText = ""
                                    }
                                },
                                modifier = Modifier.height(if (phone) 36.dp else 38.dp)
                            ) {
                                Text("解密导入")
                            }
                        }
                    }

                    controller.lastSyncMessage?.let { msg ->
                        Text(
                            text = "最近状态：$msg",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // ==================== 2. 浏览器导入与 Chrome/Edge 插件联动 ====================
        Card(
            shape = VaultDesignTokens.CardShape,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = VaultDesignTokens.cardBorderStroke(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(cardInset),
                verticalArrangement = Arrangement.spacedBy(rowGap)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Extension, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(if (phone) "导入密码" else "Chrome / Edge 密码导入与浏览器插件联动", style = MaterialTheme.typography.titleMedium)
                }

                Text(
                    text = if (phone) "支持 Chrome、Edge、Bitwarden 和 KeePass，自动去重。" else "支持导入 Chrome（chrome://password-manager/settings → 导出密码）、Edge（edge://wallet/passwords → 导出密码）、Bitwarden 与 KeePass 的标准 CSV 文件，自动去重并保留修改历史。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                PageAction(

                    primary = true,
                    onClick = {
                        controller.platformBridge.pickTransientImportFile(
                            title = "选择 Chrome / Edge / Bitwarden 导出的 CSV 文件",
                            extensions = listOf("csv")
                        ) { file, cleanup ->
                            if (file != null) controller.importFromBrowserCsv(file, cleanup) else cleanup()
                        }
                    },
                    enabled = !controller.isBusy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.UploadFile, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (phone) "导入 CSV 密码" else "从 Chrome / Edge / Bitwarden CSV 导入密码")
                }

                if (controller.platformBridge.isDesktop) {
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("浏览器插件本地安全桥接（127.0.0.1）", style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = if (controller.browserBridgeRunning) {
                                    "运行中 · 仅监听 127.0.0.1:${controller.browserBridgeActualPort}（拦截普通网页跨域）"
                                } else {
                                    "未运行 · 开启后可自动监测网页密码并一键填充与保存"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = if (controller.browserBridgeRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = controller.preferences.browserBridgeEnabled,
                            onCheckedChange = { controller.setBrowserBridgeEnabled(it) }
                        )
                    }

                    if (controller.preferences.browserBridgeEnabled) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
                            shape = VaultDesignTokens.InputShape,
                            border = VaultDesignTokens.cardBorderStroke(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(if (phone) 3.dp else 6.dp)
                            ) {
                                Text(
                                    text = "桥接地址：http://127.0.0.1:${controller.browserBridgeActualPort}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = FontFamily.Monospace
                                )
                                Text(
                                    text = "配对令牌：${controller.preferences.browserBridgeToken}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(if (phone) 3.dp else 6.dp)
                                ) {
                                    PageAction(onClick = {
                                        controller.copySecret(
                                            "浏览器插件配对令牌",
                                            controller.preferences.browserBridgeToken,
                                            isSensitive = true
                                        )
                                    }) {
                                        Icon(Icons.Default.ContentCopy, contentDescription = null)
                                        Spacer(Modifier.width(4.dp))
                                        Text("安全复制令牌")
                                    }
                                    PageAction(onClick = { controller.regenerateBrowserBridgeToken() }) {
                                        Icon(Icons.Default.Refresh, contentDescription = null)
                                        Spacer(Modifier.width(4.dp))
                                        Text("重置令牌")
                                    }
                                }
                                Text(
                                    text = "安装插件：在 Chrome/Edge 打开扩展管理页 → 开启「开发者模式」→「加载已解压的扩展程序」选中项目里的 browser-extension 文件夹，粘贴上方配对令牌即可自动监测并保存网页密码。",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        // ==================== 3. 安全锁定与生物识别 ====================
        Card(
            shape = VaultDesignTokens.CardShape,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = VaultDesignTokens.cardBorderStroke(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(cardInset),
                verticalArrangement = Arrangement.spacedBy(rowGap)
            ) {
                Text("安全策略与外观", style = MaterialTheme.typography.titleMedium)

                if (!controller.platformBridge.isDesktop) {
                    var confirmCapture by remember { mutableStateOf(false) }
                    val captureProtected = controller.preferences.screenCaptureProtection
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("截屏保护")
                            Text(
                                if (captureProtected) "阻止主界面截屏、录屏和最近任务预览"
                                else "主界面可被截屏和录屏，最近任务可能显示敏感信息",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (captureProtected) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                            )
                        }
                        Switch(
                            checked = captureProtected,
                            onCheckedChange = { enable ->
                                if (enable) controller.updateScreenCaptureProtection(true)
                                else confirmCapture = true
                            }
                        )
                    }
                    if (confirmCapture) {
                        AlertDialog(
                            onDismissRequest = { confirmCapture = false },
                            title = { Text("关闭截屏保护？") },
                            text = { Text("此设备上的所有密码库都将允许主界面截屏和录屏。密码、验证码等内容也可能出现在最近任务预览中。关闭后，重启应用仍会保留此设置。") },
                            confirmButton = {
                                TextButton(onClick = {
                                    confirmCapture = false
                                    controller.updateScreenCaptureProtection(false)
                                }) { Text("关闭保护", color = MaterialTheme.colorScheme.error) }
                            },
                            dismissButton = { TextButton(onClick = { confirmCapture = false }) { Text("保持开启") } }
                        )
                    }
                    HorizontalDivider()
                }

                if (controller.platformBridge.supportsBiometric) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Fingerprint, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(if (phone) "生物识别解锁" else "指纹 / 生物识别快速解锁")
                                Text(
                                    "基于 Android Keystore 硬件加密，仅限本机有效",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Switch(
                            checked = biometricEnabled,
                            onCheckedChange = { want ->
                                biometricEnabled = want
                                controller.toggleBiometricUnlock(want)
                            }
                        )
                    }
                    HorizontalDivider()
                }

                if (controller.platformBridge.isDesktop) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("关闭窗口时最小化到 Windows 系统托盘")
                            Text(
                                text = "关闭主窗口后安静常驻托盘，继续保持加密同步与浏览器插件联动；右键托盘图标支持一键锁定或彻底退出",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = controller.preferences.minimizeToTrayOnClose,
                            onCheckedChange = { controller.updateMinimizeToTrayOnClose(it) }
                        )
                    }
                    HorizontalDivider()
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("空闲自动锁定时间", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    CompactSegmentBar(
                        options = listOf(
                            60 to "1分",
                            180 to "3分",
                            300 to "5分",
                            900 to "15分",
                            0 to "关闭"
                        ),
                        selected = controller.preferences.autoLockSeconds,
                        onSelect = { controller.updateAutoLockSeconds(it) }
                    )
                }
                if (controller.preferences.autoLockSeconds == 0) {
                    Text(
                        text = "提示：已关闭空闲自动锁定，离开设备时可随时点右上角锁图标手动锁定。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("剪贴板密码自动清理", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    CompactSegmentBar(
                        options = listOf(
                            15 to "15秒",
                            30 to "30秒",
                            60 to "60秒",
                            0 to "关闭"
                        ),
                        selected = controller.preferences.clipboardClearSeconds,
                        onSelect = { controller.updateClipboardClearSeconds(it) }
                    )
                }
                if (controller.preferences.clipboardClearSeconds == 0) {
                    Text(
                        text = if (controller.platformBridge.isDesktop) "已关闭定时清理，仍可通过托盘手动清理，锁库时也会清理。"
                            else "已关闭剪贴板自动清理，请及时手动清理。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("主题模式", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    CompactSegmentBar(
                        options = ThemePreference.entries.map { it to it.label },
                        selected = controller.themePreference,
                        onSelect = { controller.updateTheme(it) }
                    )
                }
            }
        }

        // ==================== 3. 备份与滚动历史快照 ====================
        Card(
            shape = VaultDesignTokens.CardShape,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = VaultDesignTokens.cardBorderStroke(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(cardInset),
                verticalArrangement = Arrangement.spacedBy(if (phone) 6.dp else 10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.History, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(if (phone) "备份与快照" else "本地独立备份与历史快照（同步 ≠ 备份）", style = MaterialTheme.typography.titleMedium)
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PageAction(
                        onClick = { controller.exportEncryptedBackup() },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("导出加密库")
                    }
                    PageAction(
                        onClick = { controller.createManualSnapshot() },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (phone) "创建快照" else "立即创建快照")
                    }
                }

                PageAction(
                    onClick = { controller.backupCurrentKey() },
                    enabled = controller.selectedKeyFile != null,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Key, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (phone) "备份密钥文件（离线保管）" else "单独备份当前密钥文件（请离线保管）")
                }

                HorizontalDivider()
                Text(
                    text = if (phone) "安全操作" else "本机数据、安全策略与备份快捷操作",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(if (phone) 6.dp else 8.dp)
                ) {
                    val actionPad = if (phone) PaddingValues(horizontal = 6.dp, vertical = 5.dp) else PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    PageAction(
                        onClick = { showMasterCredentialsDialog = true },
                        contentPadding = actionPad,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (phone) "换密/密钥" else "更换主密码/密钥", maxLines = 1, softWrap = false, fontSize = if (phone) 12.sp else 13.sp)
                    }
                    PageAction(
                        onClick = { showAutofillRulesDialog = true },
                        contentPadding = actionPad,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Extension, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (phone) "规则(${controller.preferences.siteRules.size})" else "填充规则 (${controller.preferences.siteRules.size})", maxLines = 1, softWrap = false, fontSize = if (phone) 12.sp else 13.sp)
                    }
                    PageAction(
                        onClick = { showDeviceLostDialog = true },
                        contentPadding = actionPad,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Warning, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("设备丢失", maxLines = 1, softWrap = false, fontSize = if (phone) 12.sp else 13.sp)
                    }
                }

                if (controller.snapshots.isNotEmpty()) {
                    HorizontalDivider()
                    Text(
                        text = "本机自动滚动快照（共 ${controller.snapshots.size} 份，误删或同步出错可随时回滚）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val shownSnapshots = controller.snapshots.take(6)
                    Surface(
                        color = VaultDesignTokens.softWellColor(),
                        shape = VaultDesignTokens.InputShape,
                        border = VaultDesignTokens.cardBorderStroke(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            shownSnapshots.forEachIndexed { idx, snap ->
                                AdaptiveSingleRow(
                                    breakWidth = 420.dp,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    horizontalSpacing = 8.dp,
                                    verticalSpacing = 2.dp,
                                    leading = {
                                        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                            Text(
                                                text = snap.file.name,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "${timeFormatter.format(Instant.ofEpochMilli(snap.createdEpochMillis))} · ${snap.sizeBytes} 字节",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontSize = 11.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    },
                                    trailing = {
                                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                            TextButton(
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                                modifier = Modifier.height(28.dp),
                                                onClick = { controller.inspectSnapshotDiff(snap) }
                                            ) { Text("差异预览", fontSize = 12.sp) }
                                            TextButton(
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                                modifier = Modifier.height(28.dp),
                                                onClick = { controller.restoreFromSnapshot(snap) }
                                            ) { Text("恢复", fontSize = 12.sp) }
                                        }
                                    }
                                )
                                if (idx < shownSnapshots.lastIndex) {
                                    HorizontalDivider(color = VaultDesignTokens.cardBorderColor())
                                }
                            }
                        }
                    }
                }
            }
        }

        // ==================== 4. 版本与安全架构信息 ====================
        Card(
            shape = VaultDesignTokens.CardShape,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = VaultDesignTokens.cardBorderStroke(),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(cardInset),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text("关于 VaultKeep 密匣", style = MaterialTheme.typography.titleMedium)
                if (controller.platformBridge.isDesktop) DesktopUpdatePanel(controller)
                Text(
                    text = "版本：v${com.vaultkeep.core.VaultVersion.NAME} (Build ${com.vaultkeep.core.VaultVersion.BUILD}) · 平台：${controller.platformBridge.platformName}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "密码库格式：KDBX 4.1 · 冲突收件箱独立加密",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(Modifier.height(24.dp))
    }

    if (showConflictDialog) {
        ConflictResolutionDialog(controller = controller, onDismiss = { showConflictDialog = false })
    }
    if (showSyncHistoryDialog) {
        SyncHistoryDialog(controller = controller, onDismiss = { showSyncHistoryDialog = false })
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
    if (showMasterCredentialsDialog) {
        MasterCredentialsChangeDialog(controller) { showMasterCredentialsDialog = false }
    }
    if (showAutofillRulesDialog) {
        AutofillDiagnosticsAndRulesDialog(controller, "", {}, { showAutofillRulesDialog = false })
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
                showMasterCredentialsDialog = true
            },
            { showDeviceLostDialog = false }
        )
    }
    rotationEntry?.let { entry ->
        SafePasswordRotationDialog(controller, entry) { rotationEntry = null }
    }
}

private fun SyncMode.mobileLabel() = when (this) {
    SyncMode.LOCAL_ONLY -> "仅本机"
    SyncMode.PRIVATE_SYNC_V1 -> "私人实时同步"
    SyncMode.LOCAL_FOLDER -> "本地文件夹 / 网盘"
    SyncMode.WEBDAV -> "WebDAV"
    SyncMode.SELF_HOSTED_SERVER -> "自建 WebDAV"
    SyncMode.LAN_DIRECT -> "局域网直连"
}
