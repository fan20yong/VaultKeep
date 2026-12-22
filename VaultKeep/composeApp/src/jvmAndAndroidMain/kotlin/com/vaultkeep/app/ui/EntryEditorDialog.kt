package com.vaultkeep.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.vaultkeep.app.state.SaveEntryOutcome
import com.vaultkeep.app.state.SaveEntryStatus
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.core.crypto.PasswordGenerator
import com.vaultkeep.core.crypto.TotpEngine
import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.PasswordGeneratorOptions
import com.vaultkeep.core.model.PasskeyMetadata
import com.vaultkeep.core.model.RecoveryCodeItem
import com.vaultkeep.core.model.VaultEntry
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EntryEditorDialog(
    controller: VaultAppController,
    existingEntry: VaultEntry?,
    onDismiss: () -> Unit
) {
    val vault = controller.vaultData ?: return
    val isNew = existingEntry == null
    val recycleUuids = vault.recycleBinGroupUuids()
    val availableGroups = vault.activeGroups()
    val defaultGroupUuid = existingEntry?.groupUuid
        ?: controller.selectedGroupUuid?.takeIf { it !in recycleUuids }
        ?: vault.defaultActiveGroupUuid()
    val isInRecycleBin = existingEntry != null && existingEntry.groupUuid in recycleUuids

    // F01：新建时在一次弹窗生命周期内固定 UUID，重试保存绝不重新生成，避免产生重复条目。
    val draftEntryUuid = remember(existingEntry?.uuid) {
        existingEntry?.uuid ?: UUID.randomUUID().toString()
    }
    // F01：保存前基线快照，用于控制器侧冲突检测。
    val initialSnapshot = remember(existingEntry) { existingEntry }
    val liveEntry: VaultEntry? = existingEntry?.let { base ->
        controller.vaultData?.entries?.firstOrNull { it.uuid == base.uuid } ?: base
    }
    val entrySync = liveEntry?.let { controller.getEntrySyncStatus(it) }
    val pendingRotation = liveEntry?.let { EntryExtensions.parsePendingRotation(it) }

    var title by remember { mutableStateOf(existingEntry?.title.orEmpty()) }
    var selectedGroup by remember { mutableStateOf(defaultGroupUuid) }
    var groupMenuExpanded by remember { mutableStateOf(false) }
    var username by remember { mutableStateOf(existingEntry?.username.orEmpty()) }
    var password by remember { mutableStateOf(existingEntry?.password.orEmpty()) }
    var passwordVisible by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf(existingEntry?.url.orEmpty()) }
    var androidPkg by remember { mutableStateOf(existingEntry?.customFields?.get("android_package").orEmpty()) }
    var totpInput by remember { mutableStateOf(existingEntry?.totpUri.orEmpty()) }
    var tagsText by remember { mutableStateOf(existingEntry?.tags?.joinToString(", ").orEmpty()) }
    var notes by remember { mutableStateOf(existingEntry?.notes.orEmpty()) }
    var isFavorite by remember { mutableStateOf(existingEntry?.isFavorite ?: false) }
    var showHistory by remember { mutableStateOf(false) }

    // 2.0：安全改密助手、一次性恢复码、Passkey 元数据与冲突差异展示状态
    var showRotationDialog by remember { mutableStateOf(false) }
    var showRecoveryCodes by remember { mutableStateOf(false) }
    var showPasskeys by remember { mutableStateOf(false) }
    var recoveryBulkInput by remember { mutableStateOf("") }
    var recoveryCodes by remember(existingEntry?.uuid) {
        mutableStateOf(existingEntry?.let { EntryExtensions.parseRecoveryCodes(it) }.orEmpty())
    }
    var revealedRecoveryCodes by remember { mutableStateOf<Set<String>>(emptySet()) }
    var passkeys by remember(existingEntry?.uuid) {
        mutableStateOf(existingEntry?.let { EntryExtensions.parsePasskeys(it) }.orEmpty())
    }
    var passkeyRpId by remember { mutableStateOf("") }
    var passkeyCredentialId by remember { mutableStateOf("") }
    var passkeyUserName by remember { mutableStateOf("") }
    var passkeyDisplayName by remember { mutableStateOf("") }
    var showConflictDiff by remember { mutableStateOf(true) }
    var showConflictPassword by remember { mutableStateOf(false) }

    // F01：异步保存状态与失败草稿保护。
    var isSaving by remember { mutableStateOf(false) }
    var saveFailure by remember { mutableStateOf<SaveEntryOutcome?>(null) }

    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    val liveTotp = remember(totpInput, nowMillis) { TotpEngine.generateFromInput(totpInput, nowMillis) }
    LaunchedEffect(totpInput) {
        while (totpInput.isNotBlank()) {
            delay(1000L)
            nowMillis = System.currentTimeMillis()
        }
    }

    val strength = remember(password) { PasswordGenerator.evaluateStrength(password) }
    val timeFormatter = remember {
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
    }
    val lastPasswordChangeLabel = existingEntry?.passwordChangedAtEpochMillis?.let {
        "上次确认改密时间：${timeFormatter.format(Instant.ofEpochMilli(it))}"
    } ?: "上次改密时间未知，仅记录编辑时间"

    val inputColors = OutlinedTextFieldDefaults.colors(
        focusedContainerColor = MaterialTheme.colorScheme.surface,
        unfocusedContainerColor = VaultDesignTokens.softWellColor(),
        focusedBorderColor = MaterialTheme.colorScheme.primary,
        unfocusedBorderColor = VaultDesignTokens.cardBorderColor(),
        focusedLabelColor = MaterialTheme.colorScheme.primary,
        unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant
    )

    /**
     * 依据当前表单构建待保存条目。targetUuid 由调用方决定：
     * 编辑/新建重试复用 draftEntryUuid，「另存为新副本」使用全新随机 UUID。
     */
    fun buildEntry(targetUuid: String, asCopy: Boolean): VaultEntry? {
        if (title.isBlank()) {
            controller.showMessage("请填写账号标题")
            return null
        }
        val tags = tagsText.split(",", "，", " ")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        val custom = (existingEntry?.customFields ?: emptyMap()).toMutableMap()
        if (androidPkg.isNotBlank()) {
            custom["android_package"] = androidPkg.trim()
        } else {
            custom.remove("android_package")
        }
        if (totpInput.isNotBlank()) {
            val normalizedUri = TotpEngine.normalizeToUri(
                totpInput,
                fallbackIssuer = title.trim(),
                fallbackAccount = username.trim()
            )
            if (normalizedUri == null) {
                controller.showMessage("2FA 密钥格式不正确，请检查后再保存")
                return null
            }
            custom["otp"] = normalizedUri
            custom.remove("TOTP")
        } else {
            custom.remove("otp")
            custom.remove("TOTP")
        }
        if (recoveryCodes.isNotEmpty()) {
            custom[VaultEntry.CUSTOM_FIELD_RECOVERY_CODES] = EntryExtensions.encodeRecoveryCodes(recoveryCodes)
        } else {
            custom.remove(VaultEntry.CUSTOM_FIELD_RECOVERY_CODES)
        }
        if (passkeys.isNotEmpty()) {
            custom[VaultEntry.CUSTOM_FIELD_PASSKEYS] = EntryExtensions.encodePasskeys(passkeys)
        } else {
            custom.remove(VaultEntry.CUSTOM_FIELD_PASSKEYS)
        }

        val finalTitle = if (asCopy) "${title.trim()}（编辑副本）" else title.trim()
        val base = existingEntry
        return if (base != null) {
            base.copy(
                uuid = targetUuid,
                groupUuid = selectedGroup,
                title = finalTitle,
                username = username.trim(),
                password = password,
                url = url.trim(),
                notes = notes.trim(),
                tags = tags,
                isFavorite = isFavorite,
                customFields = custom
            )
        } else {
            VaultEntry(
                uuid = targetUuid,
                groupUuid = selectedGroup,
                title = finalTitle,
                username = username.trim(),
                password = password,
                url = url.trim(),
                notes = notes.trim(),
                tags = tags,
                isFavorite = isFavorite,
                customFields = custom
            )
        }
    }

    /** 提交保存：只置为「保存中」，绝不先关闭弹窗；成功后才 onDismiss。 */
    fun submitSave(targetUuid: String, asCopy: Boolean) {
        val entry = buildEntry(targetUuid, asCopy) ?: return
        isSaving = true
        saveFailure = null
        controller.saveEntry(
            entry = entry,
            isNew = isNew || asCopy,
            baseSnapshot = if (isNew || asCopy) null else initialSnapshot
        ) { outcome ->
            isSaving = false
            when (outcome.status) {
                SaveEntryStatus.SAVED, SaveEntryStatus.NO_CHANGE -> onDismiss()
                else -> saveFailure = outcome
            }
        }
    }

    fun persistRecoveryCodes(next: List<RecoveryCodeItem>) {
        recoveryCodes = next
        val base = existingEntry ?: return
        controller.updateEntryRecoveryCodes(base.uuid, next) { outcome ->
            controller.showMessage(outcome.message)
        }
    }

    fun toggleRecoveryCodeUsed(code: String, used: Boolean) {
        val now = System.currentTimeMillis()
        recoveryCodes = recoveryCodes.map { item ->
            if (item.code == code) {
                item.copy(used = used, usedAtEpochMillis = if (used) now else null)
            } else {
                item
            }
        }
        val base = existingEntry ?: return
        controller.toggleRecoveryCodeUsed(base.uuid, code, used) { outcome ->
            controller.showMessage(outcome.message)
        }
    }

    fun persistPasskeys(next: List<PasskeyMetadata>) {
        passkeys = next
        val base = existingEntry ?: return
        controller.updateEntryPasskeys(base.uuid, next) { outcome ->
            controller.showMessage(outcome.message)
        }
    }

    Dialog(onDismissRequest = { if (!isSaving) onDismiss() }) {
        Surface(
            modifier = Modifier
                .widthIn(min = 320.dp, max = 560.dp)
                .fillMaxWidth(),
            shape = VaultDesignTokens.CardShape,
            color = MaterialTheme.colorScheme.surface,
            border = VaultDesignTokens.cardBorderStroke(),
            tonalElevation = 0.dp
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isNew) "新增密码条目" else "账号详情与编辑",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("收藏", style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.width(6.dp))
                        Switch(checked = isFavorite, onCheckedChange = { isFavorite = it })
                    }
                }

                // 单条密码的多设备同步状态卡片（仅编辑已有条目时展示）
                if (existingEntry != null && entrySync != null) {
                    Surface(
                        color = VaultDesignTokens.softWellColor(),
                        shape = VaultDesignTokens.CardShape,
                        border = VaultDesignTokens.cardBorderStroke(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "同步状态",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = entrySync.summary,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (entrySync.serverConfirmed) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.End,
                                    modifier = Modifier.weight(1f).padding(start = 8.dp)
                                )
                            }
                            Text(
                                text = if (entrySync.localSaved) "✓ 本机已保存" else "○ 本机尚未保存",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (entrySync.localSaved) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (entrySync.syncConfigured) {
                                if (entrySync.serverConfirmed) {
                                    val serverTimeText = (entrySync.entryConfirmedAtEpochMillis ?: entrySync.serverUpdatedAtEpochMillis)
                                        ?.let { timeFormatter.format(Instant.ofEpochMilli(it)) }
                                    Text(
                                        text = if (serverTimeText != null) {
                                            "✓ 私人服务器已同步（$serverTimeText）"
                                        } else {
                                            "✓ 私人服务器已同步"
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                } else {
                                    Text(
                                        text = "○ 此条最新修改尚未被服务器确认",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.tertiary
                                    )
                                }
                                if (entrySync.devices.isEmpty()) {
                                    if (!entrySync.hasDeviceReceipts) {
                                        Text(
                                            text = "暂未拉取到其他设备回执（不代表他端已同步）",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                } else {
                                    entrySync.devices.forEach { dev ->
                                        val devTimeText = dev.ackedAtEpochMillis
                                            ?.let { timeFormatter.format(Instant.ofEpochMilli(it)) }
                                        Text(
                                            text = if (dev.confirmed) {
                                                if (devTimeText != null) {
                                                    "✓ ${dev.deviceName} 已同步（$devTimeText）"
                                                } else {
                                                    "✓ ${dev.deviceName} 已同步"
                                                }
                                            } else {
                                                if (devTimeText != null) {
                                                    "○ ${dev.deviceName} 尚未同步最新修改（上次 $devTimeText）"
                                                } else {
                                                    "○ ${dev.deviceName} 尚未同步"
                                                }
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (dev.confirmed) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (!entrySync.hasDeviceReceipts) {
                                        Text(
                                            text = "暂未拉取到其他设备回执（不代表他端已同步）",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                            Text(
                                text = "最近同步：${entrySync.lastSyncEpochMillis?.let { timeFormatter.format(Instant.ofEpochMilli(it)) } ?: "暂无记录"}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = { controller.syncNow() },
                                    enabled = !controller.isBusy
                                ) {
                                    Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("立即同步")
                                }
                                TextButton(
                                    onClick = { controller.refreshVaultSyncStatus() },
                                    enabled = !controller.isBusy
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("刷新回执")
                                }
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("标题 *（如：GitHub / 阿里云 / 微信）") },
                    singleLine = true,
                    shape = VaultDesignTokens.InputShape,
                    colors = inputColors,
                    modifier = Modifier.fillMaxWidth()
                )

                // 分组选择
                if (!isInRecycleBin) {
                    Column {
                        val groupLabel = availableGroups.firstOrNull { it.uuid == selectedGroup }?.name ?: "默认分组"
                        OutlinedButton(
                            onClick = { groupMenuExpanded = true },
                            shape = VaultDesignTokens.PillShape,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("所属分组：$groupLabel")
                        }
                        DropdownMenu(
                            expanded = groupMenuExpanded,
                            onDismissRequest = { groupMenuExpanded = false }
                        ) {
                            availableGroups.forEach { g ->
                                DropdownMenuItem(
                                    text = { Text(g.name) },
                                    onClick = {
                                        selectedGroup = g.uuid
                                        groupMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("账号 / 邮箱 / 手机号") },
                    singleLine = true,
                    shape = VaultDesignTokens.InputShape,
                    colors = inputColors,
                    trailingIcon = {
                        if (username.isNotBlank()) {
                            IconButton(onClick = { controller.copySecret("账号", username, isSensitive = false) }) {
                                Icon(Icons.Default.ContentCopy, contentDescription = "复制账号")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                // 未完成改密过程提醒（旧新双版本均安全暂存于条目加密自定义字段）
                if (pendingRotation != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = VaultDesignTokens.InputShape,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showRotationDialog = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "检测到未完成的改密过程（旧新两版密码均已安全暂存）",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("密码") },
                    singleLine = true,
                    shape = VaultDesignTokens.InputShape,
                    colors = inputColors,
                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        Row {
                            IconButton(onClick = {
                                password = PasswordGenerator.generatePassword(PasswordGeneratorOptions(length = 18))
                                passwordVisible = true
                            }) {
                                Icon(Icons.Default.AutoAwesome, contentDescription = "一键生成强密码")
                            }
                            IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                Icon(
                                    if (passwordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = "切换密码可见"
                                )
                            }
                            if (password.isNotBlank()) {
                                IconButton(onClick = { controller.copySecret("密码", password, isSensitive = true) }) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = "复制密码")
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                if (existingEntry != null && liveEntry != null) {
                    TextButton(
                        onClick = { showRotationDialog = true },
                        enabled = !isSaving
                    ) {
                        Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("安全改密助手（保留旧新双版本）")
                    }
                }

                // F11 配套：改密时间透明度，避免健康体检把「未知」误读为「很久没改」。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.History,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = lastPasswordChangeLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (password.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        LinearProgressIndicator(
                            progress = { (strength.level.scoreWeight / 100f).coerceIn(0.05f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(5.dp)
                        )
                        Text(
                            text = "密码强度：${strength.level.label}（${strength.entropyBits} bits）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("网站地址（用于浏览器/自动填充匹配，如 https://github.com）") },
                    singleLine = true,
                    shape = VaultDesignTokens.InputShape,
                    colors = inputColors,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = androidPkg,
                    onValueChange = { androidPkg = it },
                    label = { Text("Android 应用包名（可选，供自动填充精确匹配）") },
                    singleLine = true,
                    shape = VaultDesignTokens.InputShape,
                    colors = inputColors,
                    modifier = Modifier.fillMaxWidth()
                )

                // TOTP 2FA 动态验证码配置与实时预览（兼容 KeePassXC otp 字段）
                OutlinedTextField(
                    value = totpInput,
                    onValueChange = { totpInput = it },
                    label = { Text("2FA 动态验证码密钥（粘贴 Base32 密钥或 otpauth://totp/...）") },
                    singleLine = true,
                    shape = VaultDesignTokens.InputShape,
                    colors = inputColors,
                    modifier = Modifier.fillMaxWidth()
                )
                if (liveTotp != null) {
                    Surface(
                        color = VaultDesignTokens.softWellColor(),
                        shape = VaultDesignTokens.PillShape,
                        border = VaultDesignTokens.cardBorderStroke(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Default.Timer,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = liveTotp.formatted(),
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 22.sp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "${liveTotp.remainingSeconds}s",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = {
                                    controller.copySecret("2FA 验证码", liveTotp.code, isSensitive = true)
                                }) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("复制")
                                }
                            }
                            LinearProgressIndicator(
                                progress = { liveTotp.progress },
                                modifier = Modifier.fillMaxWidth().height(4.dp)
                            )
                        }
                    }
                } else if (totpInput.isNotBlank()) {
                    Text(
                        text = "提示：无法解析当前 2FA 密钥，请确认是有效的 Base32 密钥或 otpauth://totp/... 链接",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                OutlinedTextField(
                    value = tagsText,
                    onValueChange = { tagsText = it },
                    label = { Text("标签（逗号分隔，如：工作, 重要）") },
                    singleLine = true,
                    shape = VaultDesignTokens.InputShape,
                    colors = inputColors,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("安全备注") },
                    minLines = 2,
                    maxLines = 5,
                    shape = VaultDesignTokens.InputShape,
                    colors = inputColors,
                    modifier = Modifier.fillMaxWidth()
                )

                // ==================== 一次性恢复码管理区（可折叠） ====================
                val unusedRecoveryCount = recoveryCodes.count { !it.used }
                val totalRecoveryCount = recoveryCodes.size
                Surface(
                    color = VaultDesignTokens.softWellColor(),
                    shape = VaultDesignTokens.CardShape,
                    border = VaultDesignTokens.cardBorderStroke(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showRecoveryCodes = !showRecoveryCodes },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "一次性恢复码（可用 $unusedRecoveryCount/$totalRecoveryCount）",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Icon(
                                imageVector = if (showRecoveryCodes) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = if (showRecoveryCodes) "收起恢复码" else "展开恢复码"
                            )
                        }
                        if (showRecoveryCodes) {
                            OutlinedTextField(
                                value = recoveryBulkInput,
                                onValueChange = { recoveryBulkInput = it },
                                label = { Text("批量粘贴多行恢复码（每行一条，也支持空格/逗号/分号分隔）") },
                                minLines = 2,
                                maxLines = 5,
                                shape = VaultDesignTokens.InputShape,
                                colors = inputColors,
                                modifier = Modifier.fillMaxWidth()
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Button(
                                    onClick = {
                                        val parsed = EntryExtensions.parseBulkRecoveryCodeLines(recoveryBulkInput)
                                        if (parsed.isEmpty()) {
                                            controller.showMessage("请粘贴至少一条恢复码")
                                            return@Button
                                        }
                                        val known = recoveryCodes.map { it.code }.toSet()
                                        val merged = recoveryCodes + parsed.filterNot { it.code in known }
                                        val addedCount = merged.size - recoveryCodes.size
                                        recoveryBulkInput = ""
                                        if (addedCount == 0) {
                                            controller.showMessage("这些恢复码已在列表中")
                                        } else {
                                            persistRecoveryCodes(merged)
                                            if (existingEntry == null) {
                                                controller.showMessage("已解析并添加 $addedCount 条恢复码（随条目保存）")
                                            }
                                        }
                                    },
                                    shape = VaultDesignTokens.PillShape,
                                    enabled = !isSaving && recoveryBulkInput.isNotBlank()
                                ) {
                                    Text("解析添加")
                                }
                                if (existingEntry != null) {
                                    OutlinedButton(
                                        onClick = { persistRecoveryCodes(recoveryCodes) },
                                        shape = VaultDesignTokens.PillShape,
                                        enabled = !isSaving
                                    ) {
                                        Text("保存恢复码清单")
                                    }
                                }
                            }
                            if (recoveryCodes.isEmpty()) {
                                Text(
                                    text = "暂未记录恢复码",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    recoveryCodes.forEach { item ->
                                        val revealed = item.code in revealedRecoveryCodes
                                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Checkbox(
                                                    checked = item.used,
                                                    onCheckedChange = { checked ->
                                                        toggleRecoveryCodeUsed(item.code, checked)
                                                    }
                                                )
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = if (revealed) item.code else maskRecoveryCode(item.code),
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontFamily = FontFamily.Monospace,
                                                        color = if (item.used) MaterialTheme.colorScheme.onSurfaceVariant
                                                        else MaterialTheme.colorScheme.onSurface
                                                    )
                                                    if (item.used) {
                                                        Text(
                                                            text = item.usedAtEpochMillis?.let {
                                                                "已使用 · ${timeFormatter.format(Instant.ofEpochMilli(it))}"
                                                            } ?: "已使用",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                                IconButton(onClick = {
                                                    revealedRecoveryCodes = if (revealed) {
                                                        revealedRecoveryCodes - item.code
                                                    } else {
                                                        revealedRecoveryCodes + item.code
                                                    }
                                                }) {
                                                    Icon(
                                                        imageVector = if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                                        contentDescription = "临时查看恢复码",
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                                IconButton(onClick = {
                                                    controller.copySecret("恢复码", item.code, isSensitive = true)
                                                }) {
                                                    Icon(
                                                        Icons.Default.ContentCopy,
                                                        contentDescription = "复制恢复码",
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                                IconButton(onClick = {
                                                    persistRecoveryCodes(recoveryCodes.filterNot { it.code == item.code })
                                                }) {
                                                    Icon(
                                                        Icons.Default.Delete,
                                                        contentDescription = "删除恢复码",
                                                        tint = MaterialTheme.colorScheme.error,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                            HorizontalDivider()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // ==================== Passkey 元数据区（可折叠） ====================
                Surface(
                    color = VaultDesignTokens.softWellColor(),
                    shape = VaultDesignTokens.CardShape,
                    border = VaultDesignTokens.cardBorderStroke(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showPasskeys = !showPasskeys },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Passkey 元数据（${passkeys.size}）",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Icon(
                                imageVector = if (showPasskeys) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = if (showPasskeys) "收起 Passkey" else "展开 Passkey"
                            )
                        }
                        if (showPasskeys) {
                            Text(
                                text = "WebAuthn 私钥由系统凭据提供者保管，此处保存关联元信息",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (passkeys.isEmpty()) {
                                Text(
                                    text = "暂未记录 Passkey 元数据",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                passkeys.forEach { pk ->
                                    Surface(
                                        color = MaterialTheme.colorScheme.surface,
                                        shape = VaultDesignTokens.InputShape,
                                        border = VaultDesignTokens.cardBorderStroke(),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = "${pk.rpId} / ${pk.userName.ifBlank { "-" }}",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                                Text(
                                                    text = "凭据 ID：${pk.credentialId.take(18)}…",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontFamily = FontFamily.Monospace,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            IconButton(onClick = {
                                                persistPasskeys(passkeys.filterNot { it.credentialId == pk.credentialId })
                                            }) {
                                                Icon(
                                                    Icons.Default.Delete,
                                                    contentDescription = "删除 Passkey 元数据",
                                                    tint = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            HorizontalDivider()
                            OutlinedTextField(
                                value = passkeyRpId,
                                onValueChange = { passkeyRpId = it },
                                label = { Text("RP ID（如 github.com）") },
                                singleLine = true,
                                shape = VaultDesignTokens.InputShape,
                                colors = inputColors,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = passkeyCredentialId,
                                onValueChange = { passkeyCredentialId = it },
                                label = { Text("凭据 ID（credentialId）") },
                                singleLine = true,
                                shape = VaultDesignTokens.InputShape,
                                colors = inputColors,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = passkeyUserName,
                                onValueChange = { passkeyUserName = it },
                                label = { Text("账号用户名（可选）") },
                                singleLine = true,
                                shape = VaultDesignTokens.InputShape,
                                colors = inputColors,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = passkeyDisplayName,
                                onValueChange = { passkeyDisplayName = it },
                                label = { Text("显示名称（可选）") },
                                singleLine = true,
                                shape = VaultDesignTokens.InputShape,
                                colors = inputColors,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = {
                                    if (passkeyRpId.isBlank() || passkeyCredentialId.isBlank()) {
                                        controller.showMessage("请填写 Passkey 的 RP ID 与凭据 ID")
                                        return@Button
                                    }
                                    val item = PasskeyMetadata(
                                        rpId = passkeyRpId.trim(),
                                        credentialId = passkeyCredentialId.trim(),
                                        userName = passkeyUserName.trim(),
                                        displayName = passkeyDisplayName.trim()
                                    )
                                    persistPasskeys(passkeys + item)
                                    passkeyRpId = ""
                                    passkeyCredentialId = ""
                                    passkeyUserName = ""
                                    passkeyDisplayName = ""
                                    if (existingEntry == null) {
                                        controller.showMessage("已添加 Passkey 元数据（随条目保存）")
                                    }
                                },
                                shape = VaultDesignTokens.PillShape,
                                enabled = !isSaving && passkeyRpId.isNotBlank() && passkeyCredentialId.isNotBlank()
                            ) {
                                Text("添加 Passkey 元数据")
                            }
                        }
                    }
                }

                // 修改历史（KDBX History，含同步冲突自动保留的旧版本）
                if (existingEntry != null && existingEntry.history.isNotEmpty()) {
                    HorizontalDivider()
                    TextButton(onClick = { showHistory = !showHistory }) {
                        Icon(Icons.Default.History, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("历史修改记录（${existingEntry.history.size} 个旧版本）")
                    }
                    if (showHistory) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            existingEntry.history.forEach { h ->
                                Surface(
                                    color = VaultDesignTokens.softWellColor(),
                                    shape = VaultDesignTokens.PillShape,
                                    border = VaultDesignTokens.cardBorderStroke(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = timeFormatter.format(Instant.ofEpochMilli(h.modifiedEpochMillis)),
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            Text(
                                                text = "账号：${h.username.ifBlank { "-" }}  密码：${h.password.take(3)}***",
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontFamily = FontFamily.Monospace
                                            )
                                        }
                                        TextButton(onClick = {
                                            controller.copySecret("历史密码", h.password, isSensitive = true)
                                        }) {
                                            Text("复制旧密")
                                        }
                                        TextButton(onClick = {
                                            password = h.password
                                            username = h.username
                                            passwordVisible = true
                                        }) {
                                            Text("填回")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // F01：保存失败提示卡（草稿完整保留，可直接重试 / 另存副本 / 放弃）
                saveFailure?.let { failure ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = VaultDesignTokens.CardShape,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "本次未能写入密码库",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                            Text(
                                text = failure.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = "当前编辑草稿已完整保留，未丢失。你可以直接重试，或另存为新副本。",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                            )
                            // F01 升级：冲突时逐项展示「库中最新 vs 当前草稿」字段差异
                            val conflictSaved = failure.savedEntry
                            if (failure.status == SaveEntryStatus.CONFLICT_NEEDS_REVIEW && conflictSaved != null) {
                                val draftTags = tagsText.split(",", "，", " ")
                                    .map { it.trim() }
                                    .filter { it.isNotBlank() }
                                    .distinct()
                                val savedGroupName = vault.groups.firstOrNull { it.uuid == conflictSaved.groupUuid }?.name
                                    ?: conflictSaved.groupUuid.take(8)
                                val draftGroupName = availableGroups.firstOrNull { it.uuid == selectedGroup }?.name
                                    ?: "默认分组"
                                val differences = buildList {
                                    if (conflictSaved.title != title.trim()) {
                                        add(Triple("标题", conflictSaved.title, title.trim()))
                                    }
                                    if (conflictSaved.username != username.trim()) {
                                        add(Triple("账号", conflictSaved.username, username.trim()))
                                    }
                                    if (conflictSaved.password != password) {
                                        add(
                                            Triple(
                                                "密码",
                                                if (showConflictPassword) conflictSaved.password else "••••••",
                                                if (showConflictPassword) password else "••••••"
                                            )
                                        )
                                    }
                                    if (conflictSaved.url != url.trim()) {
                                        add(Triple("网站地址", conflictSaved.url, url.trim()))
                                    }
                                    if (conflictSaved.notes != notes.trim()) {
                                        add(Triple("安全备注", conflictSaved.notes, notes.trim()))
                                    }
                                    if (conflictSaved.tags != draftTags) {
                                        add(Triple("标签", conflictSaved.tags.joinToString(", "), draftTags.joinToString(", ")))
                                    }
                                    if (conflictSaved.groupUuid != selectedGroup) {
                                        add(Triple("所属分组", savedGroupName, draftGroupName))
                                    }
                                    val savedTotp = conflictSaved.totpUri.orEmpty()
                                    if (savedTotp != totpInput.trim()) {
                                        add(Triple("2FA 密钥", savedTotp, totpInput.trim()))
                                    }
                                    val savedPkg = conflictSaved.customFields["android_package"].orEmpty()
                                    if (savedPkg != androidPkg.trim()) {
                                        add(Triple("Android 包名", savedPkg, androidPkg.trim()))
                                    }
                                }
                                Surface(
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.75f),
                                    shape = VaultDesignTokens.InputShape,
                                    border = VaultDesignTokens.cardBorderStroke(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "版本差异对比（库中最新 vs 当前草稿）",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onErrorContainer,
                                                modifier = Modifier.weight(1f)
                                            )
                                            TextButton(onClick = { showConflictDiff = !showConflictDiff }) {
                                                Text(if (showConflictDiff) "收起" else "展开")
                                            }
                                        }
                                        if (showConflictDiff) {
                                            if (conflictSaved.password != password) {
                                                TextButton(onClick = { showConflictPassword = !showConflictPassword }) {
                                                    Icon(
                                                        imageVector = if (showConflictPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                    Spacer(Modifier.width(4.dp))
                                                    Text(if (showConflictPassword) "隐藏密码差异" else "显示密码差异")
                                                }
                                            }
                                            if (differences.isEmpty()) {
                                                Text(
                                                    text = "未检测到字段级差异（可能为底层版本或时间戳冲突）",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onErrorContainer
                                                )
                                            } else {
                                                differences.forEach { (label, savedValue, draftValue) ->
                                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                        Text(
                                                            text = label,
                                                            style = MaterialTheme.typography.labelMedium,
                                                            fontWeight = FontWeight.SemiBold,
                                                            color = MaterialTheme.colorScheme.onErrorContainer
                                                        )
                                                        Text(
                                                            text = "库中最新：${savedValue.ifEmpty { "（空）" }}",
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.onErrorContainer
                                                        )
                                                        Text(
                                                            text = "当前草稿：${draftValue.ifEmpty { "（空）" }}",
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.error
                                                        )
                                                    }
                                                    HorizontalDivider(color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.12f))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Button(
                                    onClick = { submitSave(draftEntryUuid, asCopy = false) },
                                    enabled = !isSaving,
                                    shape = VaultDesignTokens.PillShape
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("重试保存")
                                }
                                if (!isNew && failure.status == SaveEntryStatus.CONFLICT_NEEDS_REVIEW) {
                                    OutlinedButton(
                                        onClick = {
                                            submitSave(UUID.randomUUID().toString(), asCopy = true)
                                        },
                                        enabled = !isSaving,
                                        shape = VaultDesignTokens.PillShape
                                    ) {
                                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("另存为新副本")
                                    }
                                }
                                TextButton(
                                    onClick = { if (!isSaving) onDismiss() },
                                    enabled = !isSaving
                                ) {
                                    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("放弃修改并关闭", color = MaterialTheme.colorScheme.onErrorContainer)
                                }
                            }
                        }
                    }
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (existingEntry != null) {
                        Row {
                            if (isInRecycleBin) {
                                TextButton(onClick = {
                                    controller.restoreFromRecycleBin(existingEntry.uuid)
                                    onDismiss()
                                }) {
                                    Icon(Icons.Default.Restore, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("恢复")
                                }
                                TextButton(onClick = {
                                    controller.permanentlyDeleteEntry(existingEntry.uuid)
                                    onDismiss()
                                }) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("彻底删除", color = MaterialTheme.colorScheme.error)
                                }
                            } else {
                                TextButton(onClick = {
                                    controller.moveToRecycleBin(existingEntry.uuid)
                                    onDismiss()
                                }) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("移入回收站", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    } else {
                        Spacer(Modifier.width(1.dp))
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { if (!isSaving) onDismiss() }, enabled = !isSaving) {
                            Text("取消")
                        }
                        val saveBrush: Brush = if (isSaving) {
                            Brush.horizontalGradient(
                                listOf(
                                    VaultDesignTokens.PrimaryGradientStart.copy(alpha = 0.45f),
                                    VaultDesignTokens.PrimaryGradientEnd.copy(alpha = 0.45f)
                                )
                            )
                        } else {
                            VaultDesignTokens.PrimaryGradientBrush
                        }
                        Button(
                            onClick = { submitSave(draftEntryUuid, asCopy = false) },
                            enabled = !isSaving,
                            shape = VaultDesignTokens.PillShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.Transparent,
                                contentColor = Color.White,
                                disabledContainerColor = Color.Transparent,
                                disabledContentColor = Color.White
                            ),
                            modifier = Modifier.background(saveBrush, VaultDesignTokens.PillShape)
                        ) {
                            if (isSaving) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = Color.White
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("正在加密落盘…")
                            } else {
                                Text("加密保存")
                            }
                        }
                    }
                }
            }
        }
    }

    if (showRotationDialog) {
        liveEntry?.let { entry ->
            SafePasswordRotationDialog(controller, entry) { showRotationDialog = false }
        }
    }
}

private fun maskRecoveryCode(code: String): String =
    if (code.length <= 6) "••••••" else "${code.take(3)}••••${code.takeLast(3)}"
