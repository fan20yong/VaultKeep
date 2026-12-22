package com.vaultkeep.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.Image
import org.jetbrains.compose.resources.painterResource
import vaultkeep.composeapp.generated.resources.Res
import vaultkeep.composeapp.generated.resources.vault_alice
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.state.MainTab
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.app.theme.VaultKeepTheme
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.VaultEntry
import kotlinx.coroutines.delay

data class VaultWindowHeader(
    val title: String,
    val profile: String,
    val status: String,
    val statusColor: Color,
    val vaultCount: Int,
    val conflicts: Int,
    val onStatus: () -> Unit,
    val onVaults: () -> Unit,
    val onConflicts: () -> Unit,
    val onLock: () -> Unit
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultKeepApp(
    platformBridge: PlatformBridge,
    externalController: VaultAppController? = null,
    desktopHeader: (@Composable (VaultWindowHeader?) -> Unit)? = null
) {
    val controller = externalController ?: remember(platformBridge) { VaultAppController(platformBridge) }
    val snackbarHostState = remember { SnackbarHostState() }

    var editingEntry by remember { mutableStateOf<VaultEntry?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var showMultiVaultDialog by remember { mutableStateOf(false) }
    var showConflictDialog by remember { mutableStateOf(false) }
    var showSyncDiagnosticsDialog by remember { mutableStateOf(false) }

    // 统一消息条提示
    LaunchedEffect(controller.snackbarMessage) {
        val msg = controller.snackbarMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            controller.dismissSnackbar()
        }
    }

    // 锁库或切换密码库时立即销毁所有敏感弹窗状态，杜绝锁屏界面残留编辑框或冲突快照
    LaunchedEffect(controller.isUnlocked, controller.activeProfile.id) {
        showSyncDiagnosticsDialog = false
        if (!controller.isUnlocked) {
            editingEntry = null
            showCreateDialog = false
            showConflictDialog = false
        }
    }

    // 自动空闲锁定巡检协程
    LaunchedEffect(controller.isUnlocked) {
        while (controller.isUnlocked) {
            delay(5_000L)
            controller.checkAutoLockTimeout()
        }
    }

    // 前台定时轻量 HEAD 同步校对协程（支持用户自定义间隔；设为 0 则关闭定时轮询）
    LaunchedEffect(
        controller.isUnlocked,
        controller.preferences.syncConfig.syncEnabled,
        controller.preferences.syncConfig.autoPullOnUnlock,
        controller.preferences.syncConfig.foregroundPollSeconds,
        controller.preferences.syncConfig.mode
    ) {
        val pollSec = controller.preferences.syncConfig.foregroundPollSeconds
        if (pollSec > 0) {
            val safeSec = pollSec.coerceAtLeast(10)
            while (controller.isUnlocked && controller.preferences.syncConfig.syncEnabled) {
                delay(safeSec * 1000L)
                controller.checkRemoteHeadAndPullIfNeeded(silent = true)
            }
        }
    }

    VaultKeepTheme(preference = controller.themePreference) {
        if (controller.preferenceProblem != null) {
            if (desktopHeader == null) PreferenceRecoveryScreen(controller)
            else Column {
                desktopHeader(null)
                PreferenceRecoveryScreen(controller)
            }
            return@VaultKeepTheme
        }
        val borderColor = VaultDesignTokens.cardBorderColor()
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val useSideRail = platformBridge.isDesktop && maxWidth >= 680.dp
            val compactTopBar = maxWidth < 560.dp
            val narrowTitle = maxWidth < 370.dp

            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    if (controller.isUnlocked) {
                        val syncCfg = controller.preferences.syncConfig
                        val syncStateText = when {
                            syncCfg.mode == SyncMode.LOCAL_ONLY -> "纯本地"
                            !syncCfg.syncEnabled -> "同步已关"
                            syncCfg.mode == SyncMode.PRIVATE_SYNC_V1 && controller.privateDeviceRevoked -> "已吊销"
                            controller.awaitingRestoreApproval -> "恢复待确认"
                            controller.pendingLocalUploadCount > 0 -> "待上传 ${controller.pendingLocalUploadCount}"
                            syncCfg.mode == SyncMode.PRIVATE_SYNC_V1 && controller.privateWsConnected -> "实时同步中"
                            else -> "同步已就绪"
                        }
                        val syncDotColor = when {
                            syncCfg.mode == SyncMode.LOCAL_ONLY || !syncCfg.syncEnabled -> MaterialTheme.colorScheme.onSurfaceVariant
                            syncCfg.mode == SyncMode.PRIVATE_SYNC_V1 && controller.privateDeviceRevoked -> MaterialTheme.colorScheme.error
                            controller.awaitingRestoreApproval -> MaterialTheme.colorScheme.error
                            controller.pendingLocalUploadCount > 0 -> MaterialTheme.colorScheme.tertiary
                            syncCfg.mode == SyncMode.PRIVATE_SYNC_V1 && controller.privateWsConnected -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.primary
                        }
                        if (desktopHeader != null) {
                            desktopHeader(VaultWindowHeader(
                                title = controller.vaultData?.metadata?.name ?: "VaultKeep 密匣",
                                profile = controller.activeProfile.name,
                                status = syncStateText,
                                statusColor = syncDotColor,
                                vaultCount = controller.vaultProfiles.size,
                                conflicts = controller.pendingConflicts.size,
                                onStatus = { showSyncDiagnosticsDialog = true },
                                onVaults = { showMultiVaultDialog = true },
                                onConflicts = { showConflictDialog = true },
                                onLock = { controller.lockVault("密码库已手动锁定") }
                            ))
                        } else Column {
                            TopAppBar(
                                colors = TopAppBarDefaults.topAppBarColors(
                                    containerColor = MaterialTheme.colorScheme.surface,
                                    titleContentColor = MaterialTheme.colorScheme.onSurface
                                ),
                                title = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            modifier = Modifier
                                                .size(36.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(VaultDesignTokens.iconWellColor()),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Image(painterResource(Res.drawable.vault_alice), null, Modifier.size(36.dp))
                                        }
                                        Spacer(Modifier.width(10.dp))
                                        Column(
                                            modifier = Modifier.clip(RoundedCornerShape(8.dp))
                                                .clickable(onClickLabel = "同步诊断") { showSyncDiagnosticsDialog = true }
                                                .heightIn(min = 48.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)
                                        ) {
                                            Text(
                                                text = controller.vaultData?.metadata?.name ?: "VaultKeep 密匣",
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Surface(
                                                shape = RoundedCornerShape(50),
                                                color = MaterialTheme.colorScheme.primaryContainer,
                                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(6.dp)
                                                            .clip(RoundedCornerShape(50))
                                                            .background(syncDotColor)
                                                    )
                                                    Spacer(Modifier.width(5.dp))
                                                    Text(
                                                        text = if (controller.activeProfile.name == controller.vaultData?.metadata?.name || narrowTitle) {
                                                            syncStateText
                                                        } else "${controller.activeProfile.name} · $syncStateText",
                                                        style = MaterialTheme.typography.labelMedium,
                                                        fontSize = 11.sp,
                                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                        }
                                    }
                                },
                                actions = {
                                    if (controller.pendingConflicts.isNotEmpty()) {
                                        Surface(
                                            onClick = { showConflictDialog = true },
                                            shape = RoundedCornerShape(50),
                                            color = MaterialTheme.colorScheme.errorContainer,
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.22f))
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Warning,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.size(15.dp)
                                                )
                                                Spacer(Modifier.width(4.dp))
                                                Text(
                                                    text = "冲突 ${controller.pendingConflicts.size}",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.error
                                                )
                                            }
                                        }
                                        Spacer(Modifier.width(8.dp))
                                    }
                                    Surface(
                                        onClick = { showMultiVaultDialog = true },
                                        shape = RoundedCornerShape(50),
                                        color = MaterialTheme.colorScheme.surface,
                                        border = VaultDesignTokens.cardBorderStroke()
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.FolderCopy,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Spacer(Modifier.width(5.dp))
                                            Text(
                                                text = if (compactTopBar) "${controller.vaultProfiles.size}库" else "多库 (${controller.vaultProfiles.size})",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                    }
                                    IconButton(onClick = { controller.lockVault("密码库已手动锁定") }) {
                                        Icon(
                                            imageVector = Icons.Default.Lock,
                                            contentDescription = "立即锁定密码库",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    Spacer(Modifier.width(4.dp))
                                }
                            )
                            HorizontalDivider(thickness = 1.dp, color = borderColor)
                        }
                    }
                },
                bottomBar = {
                    if (controller.isUnlocked && !useSideRail) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            tonalElevation = 0.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                HorizontalDivider(thickness = 1.dp, color = borderColor)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .windowInsetsPadding(NavigationBarDefaults.windowInsets)
                                        .height(64.dp)
                                        .padding(horizontal = if (compactTopBar) 4.dp else 8.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(if (compactTopBar) 2.dp else 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    MainTab.entries.forEach { tab ->
                                        val selected = controller.activeTab == tab
                                        Surface(
                                            onClick = {
                                                controller.recordUserActivity()
                                                controller.activeTab = tab
                                            },
                                            shape = RoundedCornerShape(14.dp),
                                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(52.dp)
                                        ) {
                                            Column(
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(vertical = 4.dp)
                                            ) {
                                                Icon(
                                                    imageVector = tabIcon(tab),
                                                    contentDescription = tab.title,
                                                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                                Text(
                                                    text = tab.title,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontSize = if (compactTopBar) 10.sp else 11.sp,
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                    if (!controller.isUnlocked) {
                        UnlockScreen(controller = controller)
                        if (desktopHeader != null) {
                            Box(modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth()) {
                                desktopHeader(null)
                            }
                        }
                    } else {
                        Row(modifier = Modifier.fillMaxSize()) {
                            // 宽屏窗口使用左侧 NavigationRail；窗口缩窄 (<680dp) 自动切换到底部导航栏，让正文区获得 100% 宽度
                            if (useSideRail) {
                                NavigationRail(
                                    containerColor = MaterialTheme.colorScheme.surface,
                                    modifier = Modifier.width(80.dp).fillMaxHeight()
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.padding(vertical = 10.dp)
                                    ) {
                                        MainTab.entries.forEach { tab ->
                                            val selected = controller.activeTab == tab
                                            Surface(
                                                onClick = {
                                                    controller.recordUserActivity()
                                                    controller.activeTab = tab
                                                },
                                                shape = RoundedCornerShape(50),
                                                color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                                                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                                            ) {
                                                Column(
                                                    horizontalAlignment = Alignment.CenterHorizontally,
                                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = tabIcon(tab),
                                                        contentDescription = tab.title,
                                                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(22.dp)
                                                    )
                                                    Text(
                                                        text = tab.title,
                                                        style = MaterialTheme.typography.labelMedium,
                                                        fontSize = 11.sp,
                                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .width(1.dp)
                                        .fillMaxHeight()
                                        .background(borderColor)
                                )
                            }

                            Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                                TabLayout(mobile = !platformBridge.isDesktop) {
                                    when (controller.activeTab) {
                                        MainTab.VAULT -> VaultListScreen(
                                            controller = controller,
                                            onOpenEntry = { editingEntry = it },
                                            onCreateEntry = { showCreateDialog = true }
                                        )
                                        MainTab.AUTHENTICATOR -> AuthenticatorScreen(
                                            controller = controller,
                                            onEditEntry = { editingEntry = it }
                                        )
                                        MainTab.MAILBOX -> MailboxScreen(
                                            controller = controller,
                                            onOpenLinkedEntry = { editingEntry = it }
                                        )
                                        MainTab.GENERATOR -> GeneratorScreen(controller = controller)
                                        MainTab.SECURITY -> SecurityCenterScreen(
                                            controller = controller,
                                            onEditEntry = { editingEntry = it }
                                        )
                                        MainTab.SETTINGS -> SettingsAndSyncScreen(controller = controller)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (controller.isUnlocked) {
            if (showCreateDialog) {
                EntryEditorDialog(
                    controller = controller,
                    existingEntry = null,
                    onDismiss = { showCreateDialog = false }
                )
            }
            editingEntry?.let { entry ->
                EntryEditorDialog(
                    controller = controller,
                    existingEntry = entry,
                    onDismiss = { editingEntry = null }
                )
            }
            if (showConflictDialog) {
                ConflictResolutionDialog(
                    controller = controller,
                    onDismiss = { showConflictDialog = false }
                )
            }
            if (showSyncDiagnosticsDialog) {
                SyncDiagnosticsDialog(
                    controller = controller,
                    onOpenConflicts = {
                        showSyncDiagnosticsDialog = false
                        showConflictDialog = true
                    },
                    onDismiss = { showSyncDiagnosticsDialog = false }
                )
            }
        }
        if (showMultiVaultDialog) {
            MultiVaultManagerDialog(
                controller = controller,
                onDismiss = { showMultiVaultDialog = false }
            )
        }
        controller.authenticationRequest?.let { request ->
            key(request) { ConfirmSensitiveAction(controller, request) }
        }
        // 顶层非抢焦点 Popup 承载消息提示条，确保在任何编辑/冲突/代理弹窗打开时均浮于最前、绝不被遮挡
        val activeSnackbar = snackbarHostState.currentSnackbarData
        if (activeSnackbar != null) {
            key(activeSnackbar) {
                Popup(
                    alignment = Alignment.BottomCenter,
                    properties = PopupProperties(focusable = false)
                ) {
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 16.dp, vertical = 20.dp)
                            .widthIn(max = 560.dp)
                    ) {
                        SnackbarHost(hostState = snackbarHostState)
                    }
                }
            }
        }
    }
}

private fun tabIcon(tab: MainTab): ImageVector = when (tab) {
    MainTab.VAULT -> Icons.Default.VpnKey
    MainTab.AUTHENTICATOR -> Icons.Default.QrCode2
    MainTab.MAILBOX -> Icons.Default.Email
    MainTab.GENERATOR -> Icons.Default.Password
    MainTab.SECURITY -> Icons.Default.Security
    MainTab.SETTINGS -> Icons.Default.Settings
}
