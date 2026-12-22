package com.vaultkeep.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.core.crypto.TotpCodeSnapshot
import com.vaultkeep.core.crypto.TotpConfig
import com.vaultkeep.core.model.VaultEntry

@Composable
private fun MoreActions(description: String, content: @Composable ColumnScope.(() -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Default.MoreVert, description, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false },
            shape = VaultDesignTokens.InputShape, containerColor = MaterialTheme.colorScheme.surface) {
            content { open = false }
        }
    }
}

@Composable
internal fun MobileAuthenticatorHeading(onCheck: () -> Unit, onCreateVault: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconWell(Icons.Default.VpnKey, boxSize = 32.dp, iconSize = 18.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("2FA 动态验证码", fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text("本地自动生成", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        MoreActions("迁移核对与建库") { close ->
            DropdownMenuItem(text = { Text("迁移核对") }, leadingIcon = { Icon(Icons.Default.VerifiedUser, null) },
                onClick = { close(); onCheck() })
            DropdownMenuItem(text = { Text("新建独立 2FA 库") }, leadingIcon = { Icon(Icons.Default.FolderCopy, null) },
                onClick = { close(); onCreateVault() })
        }
    }
}

@Composable
internal fun MobileActionPair(
    primaryLabel: String, primaryIcon: ImageVector, primary: () -> Unit,
    otherLabel: String, otherIcon: ImageVector, other: () -> Unit, enabled: Boolean
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth / LocalDensity.current.fontScale < 208.dp
        val inset = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
        val actions: @Composable (Modifier) -> Unit = { size ->
            Button(onClick = primary, enabled = enabled, shape = VaultDesignTokens.InputShape,
                contentPadding = inset, modifier = size.heightIn(min = 38.dp)) {
                Icon(primaryIcon, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(primaryLabel, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            FilledTonalButton(onClick = other, enabled = enabled, shape = VaultDesignTokens.InputShape,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                ),
                contentPadding = inset, modifier = size.heightIn(min = 38.dp)) {
                Icon(otherIcon, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(otherLabel, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (stacked) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { actions(Modifier.fillMaxWidth()) }
        else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { actions(Modifier.weight(1f)) }
    }
}

@Composable
internal fun MobileImportPanel(
    expanded: Boolean, onExpand: () -> Unit, enabled: Boolean,
    pickFile: () -> Unit, pickMicrosoft: () -> Unit, paste: () -> Unit,
    includeNative: Boolean, onIncludeNative: (Boolean) -> Unit
) {
    Surface(shape = VaultDesignTokens.CardShape, border = VaultDesignTokens.cardBorderStroke()) {
        Column {
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onExpand)
                .padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                IconWell(Icons.Default.UploadFile, boxSize = 32.dp, iconSize = 18.dp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("迁移与导入", style = MaterialTheme.typography.titleSmall)
                    Text("备份、文件或批量密钥", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                    if (expanded) "收起" else "展开", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (expanded) {
                HorizontalDivider(color = VaultDesignTokens.cardBorderColor())
                DropdownMenuItem(text = { Text("批量粘贴密钥或链接") }, enabled = enabled,
                    leadingIcon = { Icon(Icons.Default.ContentPaste, null) }, onClick = paste)
                DropdownMenuItem(text = { Text("导入文件") }, enabled = enabled,
                    leadingIcon = { Icon(Icons.Default.Folder, null) }, onClick = pickFile)
                DropdownMenuItem(text = { Text("微软验证器备份") }, enabled = enabled,
                    leadingIcon = { Icon(Icons.Default.Storage, null) }, onClick = pickMicrosoft)
                Row(Modifier.fillMaxWidth().toggleable(includeNative, role = Role.Checkbox, onValueChange = onIncludeNative)
                    .heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(includeNative, onCheckedChange = null)
                    Text("包含微软自带账号（8 位动态码）", Modifier.padding(start = 10.dp),
                        style = MaterialTheme.typography.bodyMedium)
                }
                Text("支持 .vk2fa、JSON、CSV、TXT 和 PhoneFactor。",
                    Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

internal data class TotpCategoryOption(
    val key: String,
    val label: String,
    val count: Int
)

@Composable
internal fun MobileSavedTools(
    count: Int,
    pinnedCount: Int,
    onlyPinned: Boolean,
    onPinFilter: () -> Unit,
    categories: List<TotpCategoryOption>,
    selectedCategory: String,
    onSelectCategory: (String) -> Unit,
    showSearch: Boolean,
    onToggleSearch: () -> Unit,
    query: String,
    onQuery: (String) -> Unit,
    waitNext: Boolean,
    onWaitNext: (Boolean) -> Unit,
    export: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (onlyPinned) "置顶与收藏" else "已保存", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text((if (onlyPinned) pinnedCount else count).toString(), Modifier.weight(1f).padding(start = 6.dp),
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1)
            if (count > 0 || onlyPinned || showSearch) {
                IconButton(onClick = onToggleSearch, modifier = Modifier.size(34.dp)) {
                    Icon(if (showSearch) Icons.Default.Close else Icons.Default.Search,
                        if (showSearch) "关闭搜索" else "搜索验证码", Modifier.size(20.dp), colors.onSurfaceVariant)
                }
                IconToggleButton(modifier = Modifier.size(34.dp), checked = onlyPinned, onCheckedChange = { onPinFilter() }) {
                    Icon(Icons.Default.PushPin, "只看置顶和收藏", Modifier.size(19.dp),
                        if (onlyPinned) colors.primary else colors.onSurfaceVariant)
                }
            }
            MoreActions("复制设置与导出") { close ->
                DropdownMenuItem(text = { Text("剩余 5 秒内等下一码") },
                    leadingIcon = { Checkbox(waitNext, onCheckedChange = null) },
                    onClick = { onWaitNext(!waitNext); close() })
                DropdownMenuItem(text = { Text("导出验证码") }, enabled = count > 0,
                    leadingIcon = { Icon(Icons.Default.Download, null) }, onClick = { close(); export() })
            }
        }
        if (categories.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                categories.forEach { cat ->
                    CompactPillToggle(
                        label = "${cat.label} (${cat.count})",
                        selected = selectedCategory == cat.key,
                        onClick = { onSelectCategory(cat.key) }
                    )
                }
            }
        }
        if (showSearch) {
            MobileSearchField(query, onQuery, "搜索账号或服务名", Modifier.fillMaxWidth())
        }
    }
}

@Composable
internal fun MobileEmptyTokens(searching: Boolean, onlyPinned: Boolean, hasCategoryFilter: Boolean = false, clear: () -> Unit) {
    Surface(shape = VaultDesignTokens.CardShape, border = VaultDesignTokens.cardBorderStroke()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Default.QrCode2, null, Modifier.size(32.dp), MaterialTheme.colorScheme.primary)
            Text(when {
                searching -> "没有匹配的验证码"
                onlyPinned -> "暂无置顶或收藏"
                hasCategoryFilter -> "当前分类暂无验证码"
                else -> "暂无已保存的验证码"
            }, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            if (searching || onlyPinned || hasCategoryFilter) TextButton(onClick = clear) { Text("查看全部") }
            else Text("添加后可点按复制", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun MobileToken(
    entry: VaultEntry,
    config: TotpConfig,
    snapshot: TotpCodeSnapshot,
    categoryLabel: String?,
    pinned: Boolean,
    waiting: Boolean,
    color: Color,
    togglePin: () -> Unit,
    copy: () -> Unit,
    qr: () -> Unit,
    edit: () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 7.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = entry.title.ifBlank { config.issuer.ifBlank { "2FA 令牌" } },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (!categoryLabel.isNullOrBlank()) {
                        Surface(
                            color = VaultDesignTokens.iconWellColor(),
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = categoryLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                val account = entry.username.ifBlank { config.accountName }
                if (account.isNotBlank() && account != entry.title) Text(
                    text = account,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconToggleButton(modifier = Modifier.size(34.dp), checked = pinned, onCheckedChange = { togglePin() }) {
                Icon(Icons.Default.PushPin, if (pinned) "取消置顶" else "置顶", Modifier.size(17.dp),
                    if (pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            MoreActions("验证码操作") { close ->
                DropdownMenuItem(text = { Text("显示二维码") }, onClick = { close(); qr() })
                DropdownMenuItem(text = { Text("编辑") }, onClick = { close(); edit() })
            }
        }
        Spacer(Modifier.height(2.dp))
        MobileCodePanel(snapshot, color, saved = true, copy = copy)
        if (waiting) Text("正在等待下一码，刷新后自动复制", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.tertiary)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MobileCodePanel(snapshot: TotpCodeSnapshot, color: Color, saved: Boolean = false, copy: () -> Unit) {
    val urgent = snapshot.remainingSeconds <= 5
    Column(Modifier.fillMaxWidth().clickable(onClickLabel = "复制验证码", onClick = copy)
        .padding(end = if (saved) 6.dp else 0.dp)) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = snapshot.formatted(),
                modifier = Modifier.align(Alignment.CenterVertically).padding(end = 8.dp),
                fontFamily = FontFamily.Monospace,
                fontSize = if (saved) 19.sp else 22.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.6.sp,
                color = if (urgent) MaterialTheme.colorScheme.error else color
            )
            Row(Modifier.heightIn(min = if (saved) 30.dp else 36.dp).align(Alignment.CenterVertically),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondsPill(snapshot.remainingSeconds, urgent)
                Icon(Icons.Default.ContentCopy, "复制验证码", Modifier.size(18.dp), MaterialTheme.colorScheme.primary)
            }
        }
        TotpProgressBar(snapshot.progress, urgent, height = 3.dp, gradient = true)
        Text("下一码 ${snapshot.formattedNext()}", Modifier.padding(top = 2.dp),
            fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
