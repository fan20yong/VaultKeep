package com.vaultkeep.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultkeep.app.state.SyncDiagnosticReport
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.state.VaultFilter
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.core.crypto.TotpCodeSnapshot
import com.vaultkeep.core.crypto.TotpEngine
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.model.VaultGroup
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VaultListScreen(
    controller: VaultAppController,
    onOpenEntry: (VaultEntry) -> Unit,
    onCreateEntry: () -> Unit
) {
    val vault = controller.vaultData ?: return
    val activeEntries = remember(vault) { vault.activeEntries() }
    val favoritesCount = remember(activeEntries) { activeEntries.count { it.isFavorite } }
    val recycleCount = remember(vault) { vault.recycleBinEntries().size }
    val visibleEntries = remember(vault, controller.searchQuery, controller.activeFilter, controller.selectedGroupUuid) {
        controller.filteredEntries()
    }
    val searchFocus = remember { FocusRequester() }
    LaunchedEffect(controller.searchFocusRequested) {
        if (controller.searchFocusRequested) {
            searchFocus.requestFocus()
            controller.searchFocusRequested = false
        }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(controller.searchQuery, controller.activeFilter, controller.selectedGroupUuid) {
        listState.scrollToItem(0)
    }
    val hasAnyTotp = remember(visibleEntries) { visibleEntries.any { it.hasTotp } }
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(hasAnyTotp) {
        while (hasAnyTotp) {
            delay(1000L)
            nowMillis = System.currentTimeMillis()
        }
    }
    val groups = remember(vault.groups) { vault.groups.filter { !it.isRecycleBin && it.uuid != vault.rootGroupUuid } }
    val groupNames = remember(groups) { groups.associate { it.uuid to it.name } }
    var showAddGroupDialog by remember { mutableStateOf(false) }
    var showManageGroupsDialog by remember { mutableStateOf(false) }
    var newGroupName by remember { mutableStateOf("") }
    var showSyncDiagnostics by remember { mutableStateOf(false) }
    var showConflictCenter by remember { mutableStateOf(false) }

    // F02：同步去向入口的数据源（纯只读，不会改动任何门禁状态）。
    val syncDiag = controller.diagnoseSyncStatus()
    val isLocalOnly = controller.preferences.syncConfig.mode == SyncMode.LOCAL_ONLY

    val searchFieldColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = MaterialTheme.colorScheme.surface,
        unfocusedContainerColor = MaterialTheme.colorScheme.surface,
        focusedBorderColor = MaterialTheme.colorScheme.primary,
        unfocusedBorderColor = VaultDesignTokens.cardBorderColor()
    )
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val mobile = mobileLayout
        val wide = maxWidth >= 660.dp
        val gutter = if (wide) 16.dp else 10.dp
        Column(
            modifier = Modifier.fillMaxSize().padding(start = gutter, end = if (mobile) gutter else 6.dp, top = if (mobile) 8.dp else 12.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (mobile) 4.dp else 6.dp)
        ) {
            // 搜索框 + 快捷同步按钮
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().padding(end = listGutter)
            ) {
                val changeSearch: (String) -> Unit = {
                    controller.recordUserActivity()
                    controller.searchQuery = it
                }
                val field = Modifier.weight(1f).focusRequester(searchFocus)
                MobileSearchField(
                    value = controller.searchQuery,
                    onValueChange = changeSearch,
                    hint = if (wide) "搜索账号、网站、标签或拼音" else "搜索账号或网站",
                    modifier = field
                )

                if (!isLocalOnly) {
                    Surface(
                        color = VaultDesignTokens.iconWellColor(),
                        shape = VaultDesignTokens.InputShape,
                        border = VaultDesignTokens.cardBorderStroke()
                    ) {
                        IconButton(
                            modifier = Modifier.size(if (mobile) 38.dp else 40.dp),
                            onClick = { controller.syncNow() },
                            enabled = !controller.isBusy
                        ) {
                            Icon(
                                Icons.Default.Sync,
                                contentDescription = "立即同步",
                                modifier = Modifier.size(if (mobile) 19.dp else 20.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
                Button(
                    onClick = onCreateEntry,
                    shape = VaultDesignTokens.InputShape,
                    contentPadding = PaddingValues(horizontal = if (wide) 14.dp else 0.dp),
                    modifier = if (mobile && !wide) Modifier.size(38.dp) else Modifier.height(40.dp).then(if (wide) Modifier else Modifier.width(40.dp))
                ) {
                    Icon(Icons.Default.Add, if (wide) null else "新增密码", Modifier.size(if (mobile) 20.dp else 22.dp))
                    if (wide) Text("新增密码", Modifier.padding(start = 6.dp))
                }
            }

            // Normal status already opens diagnostics from the app bar.
            if (!isLocalOnly && (syncDiag.isBlocked || syncDiag.pendingUploadCount > 0 ||
                    syncDiag.pendingConflictCount > 0 || syncDiag.awaitingRestoreApproval)) {
                SyncStatusPill(syncDiag) { showSyncDiagnostics = true }
            }

            VaultFilters(
                controller, groups, activeEntries.size, favoritesCount, recycleCount,
                visibleEntries.size, wide, { showAddGroupDialog = true }, { showManageGroupsDialog = true }
            )

            // 条目列表
            if (visibleEntries.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(end = listGutter),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        val filtered = controller.searchQuery.isNotBlank() || controller.selectedGroupUuid != null
                        val message = when {
                            filtered -> "没有符合条件的账号"
                            controller.activeFilter == VaultFilter.RECYCLE_BIN -> "回收站为空"
                            controller.activeFilter == VaultFilter.FAVORITES -> "点击账号旁的星标即可收藏"
                            else -> "点击搜索框旁的「+」添加密码"
                        }
                        Text(message, style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (filtered) TextButton(onClick = {
                            controller.searchQuery = ""
                            controller.selectedGroupUuid = null
                            controller.activeFilter = VaultFilter.ALL
                        }) { Text("清除筛选") }
                    }
                }
            } else {
                ScrollableList(
                    modifier = Modifier.fillMaxSize(),
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(if (mobile) 6.dp else 8.dp)
                ) {
                    items(visibleEntries, key = { it.uuid }) { entry ->
                        val totpSnap = entry.totpUri?.let { TotpEngine.generateFromInput(it, nowMillis) }
                        VaultEntryCard(
                            entry = entry,
                            groupName = groupNames[entry.groupUuid].orEmpty(),
                            totpSnapshot = totpSnap,
                            onClick = { onOpenEntry(entry) },
                            onToggleFavorite = { controller.toggleFavorite(entry.uuid) },
                            onCopyUsername = {
                                if (entry.username.isNotBlank()) {
                                    controller.copySecret("账号", entry.username, isSensitive = false)
                                }
                            },
                            onCopyPassword = {
                                if (entry.password.isNotBlank()) {
                                    controller.copySecret("密码", entry.password, isSensitive = true)
                                }
                            },
                            onCopyTotp = {
                                if (totpSnap != null) {
                                    controller.copySecret("2FA 验证码", totpSnap.code, isSensitive = true)
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    if (showSyncDiagnostics) {
        SyncDiagnosticsDialog(
            controller = controller,
            onOpenConflicts = {
                showSyncDiagnostics = false
                showConflictCenter = true
            },
            onDismiss = { showSyncDiagnostics = false }
        )
    }

    if (showConflictCenter) {
        ConflictResolutionDialog(
            controller = controller,
            onDismiss = { showConflictCenter = false }
        )
    }

    if (showAddGroupDialog) {
        AlertDialog(
            onDismissRequest = { showAddGroupDialog = false },
            shape = VaultDesignTokens.CardShape,
            title = { Text("新建密码分组") },
            text = {
                OutlinedTextField(
                    value = newGroupName,
                    onValueChange = { newGroupName = it },
                    label = { Text("分组名称（如：游戏 / 邮箱 / 证件）") },
                    singleLine = true,
                    shape = VaultDesignTokens.InputShape,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        controller.createGroup(newGroupName)
                        newGroupName = ""
                        showAddGroupDialog = false
                    }
                ) {
                    Text("创建")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddGroupDialog = false }) {
                    Text("取消")
                }
            }
        )
    }

    if (showManageGroupsDialog) {
        GroupManagerDialog(
            groups = groups,
            entryCountsByGroup = activeEntries.groupingBy { it.groupUuid }.eachCount(),
            onCreateGroup = { name -> controller.createGroup(name) },
            onRenameGroup = { uuid, name -> controller.renameGroup(uuid, name) },
            onMoveGroup = { uuid, up -> controller.moveGroupOrder(uuid, up) },
            onDeleteGroup = { uuid, destUuid -> controller.deleteGroup(uuid, destUuid) },
            onDismiss = { showManageGroupsDialog = false }
        )
    }
}

@Composable
private fun VaultFilters(
    controller: VaultAppController,
    groups: List<VaultGroup>,
    total: Int,
    favorites: Int,
    recycled: Int,
    results: Int,
    wide: Boolean,
    onAdd: () -> Unit,
    onManage: () -> Unit
) {
    val mobile = mobileLayout
    val colors = MaterialTheme.colorScheme
    val currentGroup = groups.firstOrNull { it.uuid == controller.selectedGroupUuid }
    var expanded by remember { mutableStateOf(false) }
    fun selectGroup(id: String?) {
        controller.recordUserActivity()
        controller.selectedGroupUuid = id
        expanded = false
    }
    Row(Modifier.fillMaxWidth().padding(end = listGutter), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.then(if (wide) Modifier else Modifier.weight(1f))
            .clip(VaultDesignTokens.InputShape).background(colors.surfaceVariant).padding(3.dp),
            verticalAlignment = Alignment.CenterVertically) {
            VaultFilter.entries.forEach { filter ->
                val selected = controller.activeFilter == filter
                val count = when (filter) {
                    VaultFilter.ALL -> total
                    VaultFilter.FAVORITES -> favorites
                    VaultFilter.RECENT -> null
                    VaultFilter.RECYCLE_BIN -> recycled
                }
                Box(
                    Modifier.then(if (wide) Modifier else Modifier.weight(if (filter == VaultFilter.RECYCLE_BIN) 1.25f else 1f))
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (selected) colors.surface else Color.Transparent)
                        .selectable(selected, role = Role.Tab) {
                            controller.recordUserActivity()
                            controller.activeFilter = filter
                            if (filter == VaultFilter.RECYCLE_BIN) controller.selectedGroupUuid = null
                        }
                        .heightIn(min = if (mobile || wide) 34.dp else 40.dp)
                        .padding(horizontal = if (wide) 16.dp else 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val label = if (count == null || (!wide && count > 99)) filter.label else "${filter.label} $count"
                    Text(label, fontSize = if (wide) 14.sp else 12.sp, maxLines = 1,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        color = if (selected) colors.primary else colors.onSurfaceVariant)
                }
            }
        }
        if (wide && (controller.searchQuery.isNotBlank() || currentGroup != null)) {
            Spacer(Modifier.weight(1f))
            Text("找到 $results 条", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
    if (controller.activeFilter == VaultFilter.RECYCLE_BIN) return

    Row(Modifier.fillMaxWidth().padding(end = listGutter), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.then(if (wide) Modifier.widthIn(max = 180.dp) else Modifier.weight(1f))) {
            Row(Modifier.clip(RoundedCornerShape(10.dp)).background(colors.primaryContainer)
                .clickable(role = Role.Button) { expanded = true }
                .heightIn(min = if (mobile) 34.dp else if (wide) 32.dp else 40.dp)
                .padding(horizontal = if (mobile) 7.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Folder, null, Modifier.size(16.dp), colors.primary)
                Text(currentGroup?.name ?: "全部分组", Modifier.weight(1f, fill = false).padding(horizontal = if (mobile) 4.dp else 6.dp),
                    fontSize = 13.sp, color = colors.onPrimaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Default.KeyboardArrowDown, "选择分组", Modifier.size(17.dp), colors.primary)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
                modifier = Modifier.widthIn(min = 180.dp, max = 300.dp).heightIn(max = 360.dp),
                shape = VaultDesignTokens.InputShape, containerColor = colors.surface) {
                (listOf(null) + groups).forEach { group ->
                    DropdownMenuItem(
                        text = { Text(group?.name ?: "全部分组", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingIcon = {
                            if (group?.uuid == controller.selectedGroupUuid) Icon(Icons.Default.Check, "已选中", tint = colors.primary)
                        },
                        onClick = { selectGroup(group?.uuid) }
                    )
                }
            }
        }
        if (wide) {
            Row(Modifier.weight(1f).padding(horizontal = 6.dp).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                groups.forEach { group ->
                    val selected = group.uuid == controller.selectedGroupUuid
                    Box(Modifier.widthIn(max = 150.dp).clip(RoundedCornerShape(9.dp))
                        .background(if (selected) colors.primaryContainer else colors.surface)
                        .selectable(selected) { selectGroup(if (selected) null else group.uuid) }
                        .height(32.dp).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Text(group.name, color = if (selected) colors.primary else colors.onSurfaceVariant,
                            fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        val actionPadding = PaddingValues(horizontal = if (mobile) 5.dp else 8.dp)
        TextButton(onClick = onAdd, contentPadding = actionPadding) {
            Icon(Icons.Default.Add, null, Modifier.size(17.dp))
            Text("新分组", Modifier.padding(start = 3.dp), fontSize = 13.sp)
        }
        TextButton(onClick = onManage, contentPadding = actionPadding) {
            Icon(Icons.Default.Tune, null, Modifier.size(17.dp))
            Text("管理分组", Modifier.padding(start = 4.dp), fontSize = 13.sp)
        }
    }
}

@Composable
private fun SyncStatusPill(diag: SyncDiagnosticReport, onClick: () -> Unit) {
    val isBlockedHere =
        (diag.isBlocked || diag.awaitingRestoreApproval || diag.pendingConflictCount > 0)

    val headline = when {
        diag.awaitingRestoreApproval -> "快照恢复待确认 · 自动同步已暂停"
        diag.pendingConflictCount > 0 -> "待处理冲突 ${diag.pendingConflictCount} 条"
        diag.pendingUploadCount > 0 -> "待上传 ${diag.pendingUploadCount} 条"
        else -> diag.primaryReason
    }
    val icon = if (isBlockedHere) Icons.Default.Warning else Icons.Default.Sync
    val containerColor = if (isBlockedHere) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer
    val accentColor = when {
        isBlockedHere -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.primary
    }

    Surface(
        onClick = onClick,
        color = containerColor,
        shape = VaultDesignTokens.PillShape,
        border = VaultDesignTokens.cardBorderStroke(),
        modifier = Modifier.fillMaxWidth().padding(end = listGutter)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(17.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = headline,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = accentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = "同步诊断",
                style = MaterialTheme.typography.labelSmall,
                color = accentColor
            )
            Icon(
                Icons.Default.ChevronRight,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun VaultEntryCard(
    entry: VaultEntry,
    groupName: String,
    totpSnapshot: TotpCodeSnapshot?,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    onCopyUsername: () -> Unit,
    onCopyPassword: () -> Unit,
    onCopyTotp: () -> Unit
) {
    val mobile = mobileLayout
    val action = if (mobile) Modifier.width(36.dp).height(40.dp) else Modifier
    val icon = Modifier.size(if (mobile) 19.dp else 24.dp)
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = VaultDesignTokens.CardShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = VaultDesignTokens.cardBorderStroke(),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .padding(if (mobile) PaddingValues(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
                    else PaddingValues(horizontal = 12.dp, vertical = 9.dp))
        ) {
            // 宽屏 / 中屏卡片自动把 2FA 动态码放到中右侧空白区；窄屏 / 手机端自动折回下方，避免挤压标题与操作按钮
            val cardWidth = maxWidth
            val placeTotpOnRight = cardWidth >= 600.dp
            val showAvatar = cardWidth >= (if (mobile) 450.dp else 370.dp)
            val inlineGroup = cardWidth >= 480.dp

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(if (mobile) 4.dp else 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (showAvatar) Surface(
                        color = VaultDesignTokens.iconWellColor(),
                        shape = VaultDesignTokens.PillShape,
                        modifier = Modifier.size(42.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = entry.title.trim().firstOrNull()?.uppercase() ?: "?",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    if (showAvatar) Spacer(Modifier.width(12.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = entry.title.ifBlank { "未命名账号" },
                                style = if (mobile) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (inlineGroup && groupName.isNotBlank()) {
                                Spacer(Modifier.width(8.dp))
                                Surface(
                                    color = VaultDesignTokens.softWellColor(),
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        text = groupName,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 110.dp).padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                        if (entry.username.isNotBlank() && entry.username != entry.title) {
                            Text(
                                text = entry.username,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (entry.tags.isNotEmpty() || (!inlineGroup && groupName.isNotBlank())) {
                            val labels = buildList {
                                if (!inlineGroup && groupName.isNotBlank()) add(groupName)
                                entry.tags.forEach { add("#$it") }
                            }
                            Text(
                                text = labels.joinToString(" · "),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.secondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    if (totpSnapshot != null && placeTotpOnRight) {
                        Spacer(Modifier.width(12.dp))
                        VaultEntryTotpBadge(
                            snapshot = totpSnapshot,
                            isDark = isDark,
                            compact = cardWidth < 640.dp,
                            onCopy = onCopyTotp
                        )
                        Spacer(Modifier.width(6.dp))
                    }

                    IconButton(onClick = onToggleFavorite, modifier = action) {
                        Icon(
                            imageVector = if (entry.isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                            modifier = icon, contentDescription = "收藏",
                            tint = if (entry.isFavorite) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (entry.username.isNotBlank()) {
                        IconButton(onClick = onCopyUsername, modifier = action) {
                            Icon(
                                imageVector = Icons.Default.Person,
                                modifier = icon, contentDescription = "复制账号",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    IconButton(onClick = onCopyPassword, modifier = action) {
                        Icon(
                            imageVector = Icons.Default.Key,
                            modifier = icon, contentDescription = "复制密码",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                if (totpSnapshot != null && !placeTotpOnRight) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = if (showAvatar) 54.dp else 0.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        VaultEntryTotpBadge(
                            snapshot = totpSnapshot,
                            isDark = isDark,
                            compact = cardWidth < 380.dp,
                            onCopy = onCopyTotp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VaultEntryTotpBadge(
    snapshot: TotpCodeSnapshot,
    isDark: Boolean,
    compact: Boolean,
    onCopy: () -> Unit
) {
    val urgent = snapshot.remainingSeconds <= 5
    val codeColor = when {
        urgent -> MaterialTheme.colorScheme.error
        isDark -> VaultDesignTokens.TotpCodeDark
        else -> VaultDesignTokens.TotpCodeLight
    }
    val containerColor = if (urgent) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f)
    } else {
        VaultDesignTokens.softWellColor()
    }
    val borderColor = if (urgent) {
        MaterialTheme.colorScheme.error.copy(alpha = 0.35f)
    } else {
        VaultDesignTokens.cardBorderColor()
    }

    Surface(
        onClick = onCopy,
        color = containerColor,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = if (compact) 10.dp else 12.dp,
                vertical = 6.dp
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!compact) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(6.dp)
                ) {
                    Text(
                        text = "2FA",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                    )
                }
            }
            Text(
                text = snapshot.formatted(),
                fontFamily = FontFamily.Monospace,
                fontSize = if (compact) 15.sp else 16.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp,
                color = codeColor,
                maxLines = 1
            )
            Surface(
                color = if (urgent) {
                    MaterialTheme.colorScheme.error.copy(alpha = 0.14f)
                } else {
                    MaterialTheme.colorScheme.surface
                },
                shape = RoundedCornerShape(50)
            ) {
                Text(
                    text = "${snapshot.remainingSeconds}s",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (urgent) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = "复制 2FA 验证码",
                tint = if (urgent) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(14.dp)
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GroupManagerDialog(
    groups: List<VaultGroup>,
    entryCountsByGroup: Map<String, Int>,
    onCreateGroup: (String) -> Unit,
    onRenameGroup: (groupUuid: String, newName: String) -> Boolean,
    onMoveGroup: (groupUuid: String, moveUp: Boolean) -> Unit,
    onDeleteGroup: (groupUuid: String, destGroupUuid: String?) -> Boolean,
    onDismiss: () -> Unit
) {
    var createInput by remember { mutableStateOf("") }
    var editingGroupUuid by remember { mutableStateOf<String?>(null) }
    var editingGroupName by remember { mutableStateOf("") }
    var pendingDeleteGroup by remember { mutableStateOf<VaultGroup?>(null) }
    var deleteMoveTargetUuid by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = VaultDesignTokens.CardShape,
        title = { Text("分组管理（新增 / 编辑 / 排序 / 删除）") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = createInput,
                        onValueChange = { createInput = it },
                        placeholder = { Text("输入新分组名称（如：游戏 / 邮箱）", style = MaterialTheme.typography.bodySmall) },
                        singleLine = true,
                        shape = VaultDesignTokens.InputShape,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        enabled = createInput.isNotBlank(),
                        onClick = {
                            onCreateGroup(createInput)
                            createInput = ""
                        },
                        shape = VaultDesignTokens.PillShape
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(3.dp))
                        Text("新增", maxLines = 1, softWrap = false)
                    }
                }

                HorizontalDivider(color = VaultDesignTokens.cardBorderColor())

                if (groups.isEmpty()) {
                    Text(
                        text = "当前暂无自定义分组，可在上方输入名称新建。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        groups.forEachIndexed { index, group ->
                            val count = entryCountsByGroup[group.uuid] ?: 0
                            val isEditing = editingGroupUuid == group.uuid
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = VaultDesignTokens.softWellColor(),
                                border = VaultDesignTokens.cardBorderStroke(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (isEditing) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        OutlinedTextField(
                                            value = editingGroupName,
                                            onValueChange = { editingGroupName = it },
                                            singleLine = true,
                                            shape = VaultDesignTokens.InputShape,
                                            modifier = Modifier.weight(1f)
                                        )
                                        IconButton(
                                            enabled = editingGroupName.isNotBlank(),
                                            onClick = {
                                                if (onRenameGroup(group.uuid, editingGroupName)) {
                                                    editingGroupUuid = null
                                                    editingGroupName = ""
                                                }
                                            }
                                        ) {
                                            Icon(
                                                Icons.Default.Check,
                                                contentDescription = "保存名称",
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                editingGroupUuid = null
                                                editingGroupName = ""
                                            }
                                        ) {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = "取消编辑",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                } else {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            Icons.Default.Folder,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = group.name,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "$count 条密码",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        IconButton(
                                            enabled = index > 0,
                                            onClick = { onMoveGroup(group.uuid, true) },
                                            modifier = Modifier.size(30.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.ArrowUpward,
                                                contentDescription = "上移",
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        IconButton(
                                            enabled = index < groups.lastIndex,
                                            onClick = { onMoveGroup(group.uuid, false) },
                                            modifier = Modifier.size(30.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.ArrowDownward,
                                                contentDescription = "下移",
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                editingGroupUuid = group.uuid
                                                editingGroupName = group.name
                                            },
                                            modifier = Modifier.size(30.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Edit,
                                                contentDescription = "重命名分组",
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                pendingDeleteGroup = group
                                                deleteMoveTargetUuid = null
                                            },
                                            modifier = Modifier.size(30.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Delete,
                                                contentDescription = "删除分组",
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } }
    )

    pendingDeleteGroup?.let { toDelete ->
        val count = entryCountsByGroup[toDelete.uuid] ?: 0
        val otherGroups = groups.filter { it.uuid != toDelete.uuid }
        AlertDialog(
            onDismissRequest = { pendingDeleteGroup = null },
            shape = VaultDesignTokens.CardShape,
            title = { Text("删除分组「${toDelete.name}」") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (count > 0) {
                            "该分组包含 $count 条密码。删除分组不会丢失任何密码，请选择这些密码的迁移去向："
                        } else {
                            "该分组当前为空，确定要删除吗？"
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (count > 0) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            FilterChip(
                                selected = deleteMoveTargetUuid == null,
                                onClick = { deleteMoveTargetUuid = null },
                                label = { Text("默认（全部分组）") }
                            )
                            otherGroups.forEach { target ->
                                FilterChip(
                                    selected = deleteMoveTargetUuid == target.uuid,
                                    onClick = { deleteMoveTargetUuid = target.uuid },
                                    label = { Text(target.name) }
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteGroup(toDelete.uuid, deleteMoveTargetUuid)
                        if (editingGroupUuid == toDelete.uuid) {
                            editingGroupUuid = null
                            editingGroupName = ""
                        }
                        pendingDeleteGroup = null
                    }
                ) {
                    Text("确认删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteGroup = null }) { Text("取消") }
            }
        )
    }
}
