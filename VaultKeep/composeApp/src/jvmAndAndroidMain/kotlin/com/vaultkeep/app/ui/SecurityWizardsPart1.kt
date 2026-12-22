package com.vaultkeep.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.vaultkeep.core.crypto.MasterPasswordPolicy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.vaultkeep.app.state.SaveEntryStatus
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.crypto.PasswordGenerator
import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.PasswordGeneratorOptions
import com.vaultkeep.core.model.VaultEntry
import java.io.File

private const val MASKED_PASSWORD = "••••••••"

@Composable
private fun WizardDialog(title: String, icon: ImageVector, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            Modifier.widthIn(min = 320.dp, max = 620.dp).fillMaxWidth(),
            shape = VaultDesignTokens.CardShape, color = MaterialTheme.colorScheme.surface, border = VaultDesignTokens.cardBorderStroke()
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                }
                content()
            }
        }
    }
}

@Composable
private fun GradientButton(text: String, icon: ImageVector, enabled: Boolean = true, onClick: () -> Unit) {
    val brush = if (enabled) VaultDesignTokens.PrimaryGradientBrush
        else Brush.horizontalGradient(listOf(VaultDesignTokens.PrimaryGradientStart.copy(alpha = 0.45f), VaultDesignTokens.PrimaryGradientEnd.copy(alpha = 0.45f)))
    Button(
        onClick, enabled = enabled, shape = VaultDesignTokens.PillShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.Transparent, contentColor = Color.White,
            disabledContainerColor = Color.Transparent, disabledContentColor = Color.White
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        modifier = Modifier.heightIn(min = 46.dp).background(brush, VaultDesignTokens.PillShape)
    ) {
        Icon(icon, null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun StrengthBar(password: String, label: String) {
    if (password.isEmpty()) return
    val strength = remember(password) { PasswordGenerator.evaluateStrength(password) }
    val tint = if (strength.level.scoreWeight <= 35) MaterialTheme.colorScheme.error
        else if (strength.level.scoreWeight <= 60) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        LinearProgressIndicator(
            progress = { (strength.level.scoreWeight / 100f).coerceIn(0.05f, 1f) },
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(VaultDesignTokens.PillShape),
            color = tint, trackColor = MaterialTheme.colorScheme.surfaceVariant
        )
        Text("$label：${strength.level.label}（${strength.entropyBits} bits）", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun wizardFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = MaterialTheme.colorScheme.onSurface, unfocusedTextColor = MaterialTheme.colorScheme.onSurface,
    focusedContainerColor = VaultDesignTokens.softWellColor(), unfocusedContainerColor = VaultDesignTokens.softWellColor(),
    disabledContainerColor = VaultDesignTokens.softWellColor(), cursorColor = MaterialTheme.colorScheme.primary,
    focusedBorderColor = MaterialTheme.colorScheme.primary, unfocusedBorderColor = VaultDesignTokens.cardBorderColor(),
    focusedLabelColor = MaterialTheme.colorScheme.primary, unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    focusedTrailingIconColor = MaterialTheme.colorScheme.primary, unfocusedTrailingIconColor = MaterialTheme.colorScheme.onSurfaceVariant
)

/** 安全改密助手：先暂存旧新两版密码，待目标网站改密完成后再确认提交。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SafePasswordRotationDialog(
    controller: VaultAppController,
    entry: VaultEntry,
    onDismiss: () -> Unit
) {
    val liveEntry = controller.vaultData?.entries?.firstOrNull { it.uuid == entry.uuid } ?: entry
    val pending = EntryExtensions.parsePendingRotation(liveEntry)
    var newPassword by remember(liveEntry.uuid) { mutableStateOf(PasswordGenerator.generatePassword(PasswordGeneratorOptions(length = 18))) }
    var visible by remember { mutableStateOf(false) }
    var revealPending by remember(pending?.oldPassword, pending?.newPassword) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val steps = listOf("① 生成新密码", "② 安全暂存旧新两版", "③ 网站完成改密", "④ 确认更新并同步")
    val activeStep = if (pending == null) 0 else 2

    WizardDialog("安全改密助手", Icons.Default.Key, onDismiss) {
        Text("改密账号：${liveEntry.title.ifBlank { "未命名账号" }} · ${liveEntry.username.ifBlank { "未填写用户名" }}",
            style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            steps.forEachIndexed { index, label ->
                val done = index < activeStep
                val current = index >= activeStep
                Surface(
                    color = if (current) colors.primary else if (done) colors.primaryContainer else VaultDesignTokens.softWellColor(),
                    shape = VaultDesignTokens.PillShape, border = if (current) null else VaultDesignTokens.cardBorderStroke()
                ) {
                    Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = if (current || done) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (current) colors.onPrimary else if (done) colors.onPrimaryContainer else colors.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
        }
        Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (pending == null) {
                Text("先暂存旧新两版密码，再前往目标网站完成改密。即使中途崩溃或断电，两版密码均已加密保存，不会丢失。",
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                OutlinedTextField(
                    value = newPassword, onValueChange = { newPassword = it },
                    label = { Text("新密码（默认 18 位强密码，可直接编辑）") },
                    singleLine = true, shape = VaultDesignTokens.InputShape, colors = wizardFieldColors(),
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        Row {
                            IconButton({ newPassword = PasswordGenerator.generatePassword(PasswordGeneratorOptions(length = 18)) }) {
                                Icon(Icons.Default.Refresh, "重新生成 18 位强密码")
                            }
                            IconButton({ visible = !visible }) {
                                Icon(if (visible) Icons.Default.VisibilityOff else Icons.Default.Visibility, if (visible) "隐藏新密码" else "显示新密码")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                StrengthBar(newPassword, "新密码强度")
            } else {
                val targetUrl = pending.targetUrl.ifBlank { liveEntry.url }
                Surface(color = colors.primaryContainer.copy(alpha = 0.6f), shape = VaultDesignTokens.CardShape,
                    border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.35f)), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("旧新两版密码已安全暂存", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = colors.onPrimaryContainer, modifier = Modifier.weight(1f))
                            TextButton({ revealPending = !revealPending }) {
                                Icon(if (revealPending) Icons.Default.VisibilityOff else Icons.Default.Visibility, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(if (revealPending) "隐藏密码" else "显示密码")
                            }
                        }
                        SecretRow("旧密码（网站当前仍有效）", pending.oldPassword, revealPending, "复制旧密码") { controller.copySecret("旧密码", pending.oldPassword) }
                        SecretRow("新密码（待确认后生效）", pending.newPassword, revealPending, "复制新密码") { controller.copySecret("新密码", pending.newPassword) }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("目标网址", style = MaterialTheme.typography.labelSmall, color = colors.onPrimaryContainer.copy(alpha = 0.8f))
                            Text(targetUrl.ifBlank { "（未填写目标网址）" }, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = colors.onPrimaryContainer, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Text("请先在目标网站完成改密：成功后点击「正式更新并同步」；若失败请放弃新密码并保留旧密码。", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        if (pending == null) {
            GradientButton("暂存旧新两版密码（崩溃不丢失）", Icons.Default.Lock, enabled = newPassword.isNotEmpty() && !controller.isBusy) {
                controller.startPasswordRotation(liveEntry.uuid, newPassword) { outcome -> controller.showMessage(outcome.message) }
            }
        } else {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                GradientButton("网站已改密成功 → 正式更新并同步", Icons.Default.Sync, enabled = !controller.isBusy) {
                    controller.commitPasswordRotation(liveEntry.uuid) { outcome ->
                        controller.showMessage(outcome.message)
                        if (outcome.status == SaveEntryStatus.SAVED) onDismiss()
                    }
                }
                OutlinedButton(
                    onClick = { controller.cancelPasswordRotation(liveEntry.uuid) { outcome -> controller.showMessage(outcome.message) } },
                    enabled = !controller.isBusy, shape = VaultDesignTokens.PillShape,
                    border = BorderStroke(1.dp, colors.error.copy(alpha = 0.65f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error)
                ) { Text("改密失败 → 放弃新密码保留旧密码", fontWeight = FontWeight.SemiBold) }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDismiss, enabled = !controller.isBusy) { Text("关闭") }
        }
    }
}

@Composable
private fun SecretRow(label: String, secret: String, revealed: Boolean, copyLabel: String, onCopy: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = VaultDesignTokens.InputShape, border = VaultDesignTokens.cardBorderStroke(), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val shown = if (secret.isEmpty()) "（空）" else if (revealed) secret else MASKED_PASSWORD
                Text(shown, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onCopy, enabled = secret.isNotEmpty(), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                    Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(copyLabel, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

private enum class CredentialAction(val title: String) {
    CHANGE("更换"), REPAIR("修复换密同步"), FOLLOW("跟随其他设备")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MasterCredentialsChangeDialog(
    controller: VaultAppController,
    onDismiss: () -> Unit
) {
    val cfg = controller.preferences.syncConfig
    val paired = cfg.mode != com.vaultkeep.core.model.SyncMode.LOCAL_ONLY
    val online = paired && cfg.syncEnabled
    var action by remember(online) { mutableStateOf(CredentialAction.CHANGE) }
    val repair = action == CredentialAction.REPAIR
    val follow = action == CredentialAction.FOLLOW
    var currentPassword by remember(action) { mutableStateOf("") }
    var newPassword by remember(action) { mutableStateOf("") }
    var confirmPassword by remember(action) { mutableStateOf("") }
    var previousPassword by remember(action) { mutableStateOf("") }
    var keyPolicy by remember(action) { mutableStateOf(if (follow && controller.selectedKeyFile == null) 1 else 0) }
    var newKeyFile by remember(action) { mutableStateOf<File?>(null) }
    var keyFileError by remember(action) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var resultMsg by remember(action) { mutableStateOf<String?>(null) }
    val colors = MaterialTheme.colorScheme
    val mismatch = confirmPassword.isNotEmpty() && newPassword != confirmPassword
    val keyReady = keyPolicy != 1 || newKeyFile != null
    val formValid = currentPassword.isNotEmpty() && if (repair) previousPassword.isNotEmpty()
        else MasterPasswordPolicy.error(newPassword) == null && newPassword == confirmPassword && keyReady
    val hint = when {
        repair -> "本机已换密，远端仍是旧版。仅当两端数据相同，才会用本机加密库更新远端。"
        follow -> "先用新凭据验证远端，再更换本机凭据。只读远端，请选择另一台设备使用的同一份密钥。"
        online -> "先核对两端数据并备份。确认后将同时更新本机与远端，即使已关闭自动上传。"
        paired -> "同步总开关已关闭，仅更换本机凭据。要跟随或修复，请先在设置中打开同步。"
        else -> "更换前会自动创建快照。请分开保管密码库和密钥文件。"
    }
    val button = when {
        repair -> "验证并修复同步"
        follow -> "验证并更新本机"
        online -> "确认换密并同步"
        else -> "确认更换本机凭据"
    }
    WizardDialog("密码与密钥", Icons.Default.Security, { if (!busy) onDismiss() }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (online) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    CredentialAction.entries.forEach { option ->
                        androidx.compose.material3.FilterChip(
                            selected = action == option, enabled = !busy,
                            onClick = { action = option }, label = { Text(option.title) }
                        )
                    }
                }
            }
            Text(hint, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            val fieldModifier = Modifier.fillMaxWidth()
            OutlinedTextField(currentPassword, { currentPassword = it; resultMsg = null },
                label = { Text(if (repair) "本机当前主密码（新）" else "本机当前主密码") },
                singleLine = true, shape = VaultDesignTokens.InputShape, colors = wizardFieldColors(),
                visualTransformation = PasswordVisualTransformation(), modifier = fieldModifier)
            if (repair) {
                val active = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
                var cleanOldKey by remember { mutableStateOf<() -> Unit>({}) }
                androidx.compose.runtime.DisposableEffect(Unit) {
                    onDispose { active.set(false); cleanOldKey() }
                }
                OutlinedTextField(previousPassword, { previousPassword = it; resultMsg = null },
                    label = { Text("换密前的主密码（旧）") }, singleLine = true, shape = VaultDesignTokens.InputShape,
                    colors = wizardFieldColors(), visualTransformation = PasswordVisualTransformation(), modifier = fieldModifier)
                Text("本机密钥：${controller.selectedKeyFile?.name ?: "无"}", style = MaterialTheme.typography.bodySmall)
                Text("原来只用密码的，请留空下方旧密钥。旧凭据仅在本机用于本次验证。", style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(enabled = !busy, onClick = {
                        controller.platformBridge.pickTransientImportFile("选择原密钥文件", listOf("keyx", "key", "xml")) { file, cleanup ->
                            if (!active.get() || file == null) cleanup() else {
                                cleanOldKey()
                                cleanOldKey = cleanup
                                newKeyFile = file
                            }
                        }
                    }, modifier = Modifier.weight(1f)) {
                        Text(newKeyFile?.name ?: "选择旧密钥（可选）", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (newKeyFile != null) TextButton(enabled = !busy, onClick = {
                        cleanOldKey()
                        cleanOldKey = {}
                        newKeyFile = null
                    }) { Text("清除") }
                }
            } else {
                OutlinedTextField(newPassword, { newPassword = it; resultMsg = null }, label = { Text("新主密码（至少 ${MasterPasswordPolicy.MIN_LENGTH} 个字符）") },
                    singleLine = true, shape = VaultDesignTokens.InputShape, colors = wizardFieldColors(),
                    visualTransformation = PasswordVisualTransformation(), modifier = fieldModifier)
                if (newPassword.isNotEmpty()) MasterPasswordPolicy.error(newPassword)?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = colors.error) }
                StrengthBar(newPassword, "新主密码强度")
                OutlinedTextField(confirmPassword, { confirmPassword = it; resultMsg = null }, label = { Text("确认新主密码") },
                    singleLine = true, shape = VaultDesignTokens.InputShape, colors = wizardFieldColors(),
                    visualTransformation = PasswordVisualTransformation(), modifier = fieldModifier)
                if (mismatch) Text("两次输入的新主密码不一致", style = MaterialTheme.typography.labelMedium, color = colors.error)
                Surface(color = VaultDesignTokens.softWellColor(), shape = VaultDesignTokens.CardShape, border = VaultDesignTokens.cardBorderStroke(), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("密钥文件（.keyx）策略", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        val currentKey = controller.selectedKeyFile
                        val options = listOf(
                            Triple(0, "保持当前密钥文件设置", currentKey?.let { "当前：${it.name}" } ?: "当前未启用密钥文件（仅主密码）"),
                            Triple(1, "更换/绑定新 .keyx", "重加密后改用新密钥文件，旧 .keyx 不再能解锁"),
                            Triple(2, "移除密钥文件（仅主密码）", "仅使用新主密码加密，安全性低于「主密码 + .keyx」双因素")
                        )
                        options.forEach { (policy, title, subtitle) ->
                            Surface(
                                color = if (keyPolicy == policy) colors.primaryContainer.copy(alpha = 0.55f) else colors.surface,
                                shape = VaultDesignTokens.InputShape, border = VaultDesignTokens.cardBorderStroke(),
                                modifier = Modifier.fillMaxWidth().clickable { keyPolicy = policy }
                            ) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(keyPolicy == policy, onClick = { keyPolicy = policy })
                                    Column(Modifier.weight(1f)) {
                                        Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                        Text(subtitle, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                        if (keyPolicy == 1) {
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(
                                    onClick = { controller.platformBridge.pickOpenFile("选择新的 .keyx 密钥文件", listOf("keyx", "key", "xml")) { f -> if (f != null) { newKeyFile = f; keyFileError = null } } },
                                    shape = VaultDesignTokens.PillShape
                                ) { Text("选择 .keyx") }
                                if (!follow) OutlinedButton(
                                    onClick = {
                                        controller.generateKeyForBinding("vaultkeep_master") { file, message ->
                                            newKeyFile = file
                                            keyFileError = if (file == null) message else null
                                        }
                                    },
                                    shape = VaultDesignTokens.PillShape
                                ) { Text(if (controller.platformBridge.isDesktop) "生成新 .keyx" else "生成并单独备份 .keyx") }
                            }
                            val pickedKey = newKeyFile
                            if (pickedKey == null) {
                                Text("请选择配套的密钥文件。", style = MaterialTheme.typography.labelMedium, color = colors.error)
                            } else {
                                Text("已选用新密钥文件：${pickedKey.name}\n${pickedKey.absolutePath}\n请立即离线备份该文件，切勿上传同步服务器。",
                                    style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace, color = colors.primary)
                            }
                            keyFileError?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = colors.error) }
                        }
                        if (keyPolicy == 2) Text("注意：移除 .keyx 后仅凭主密码即可解锁；若同步到远端服务器，建议保留密钥文件双因素。", style = MaterialTheme.typography.labelMedium, color = colors.error)
                    }
                }
            }
            resultMsg?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall) }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                GradientButton(if (busy) "正在核对…" else button, Icons.Default.Security,
                    enabled = formValid && !busy && !controller.isBusy) {
                    busy = true
                    resultMsg = null
                    val done: (Boolean, String) -> Unit = { ok, msg ->
                        busy = false
                        resultMsg = msg
                        if (ok) onDismiss()
                    }
                    if (repair) controller.repairCredentialSync(currentPassword, previousPassword, newKeyFile, done)
                    else controller.changeMasterCredentials(currentPassword, newPassword,
                        newKeyFile.takeIf { keyPolicy == 1 }, keyPolicy == 0, follow, done)
                }
                TextButton({ onDismiss() }, enabled = !busy) { Text("取消") }
            }
        }
    }
}

/** 设备丢失应急处置：吊销设备 → 高危账号优先改密 → 切断桥接令牌并更换主凭据。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DeviceLostEmergencyDialog(
    controller: VaultAppController,
    onOpenRotation: (VaultEntry) -> Unit,
    onOpenMasterChange: () -> Unit,
    onDismiss: () -> Unit
) {
    val activeDevices = controller.authorizedDevices.filter { !it.isRevoked }
    val criticalEntries = remember(controller.vaultData) { controller.listEmergencyCriticalEntries() }
    var handledUuids by remember { mutableStateOf(emptySet<String>()) }
    val handledCount = criticalEntries.count { it.uuid in handledUuids }
    val colors = MaterialTheme.colorScheme

    WizardDialog("设备丢失应急处置", Icons.Default.Warning, onDismiss) {
        Text("请按顺序完成以下 3 步，尽快切断丢失设备的访问，并优先更换高危账号密码。", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        Column(Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            EmergencyStepCard(1, "立即吊销丢失设备", Icons.Default.Lock) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("未吊销设备（${activeDevices.size} 台）", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
                    OutlinedButton({ controller.refreshAuthorizedDevices() }, enabled = !controller.isBusy, shape = VaultDesignTokens.PillShape,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp), modifier = Modifier.height(34.dp)) {
                        Text("刷新设备列表", style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (controller.currentDeviceCanManage == false) {
                    Text(
                        "当前为普通同步设备，无权在此吊销其他设备。请使用管理员设备（或服务器 vkadmin revoke-device）执行吊销。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error
                    )
                }
                if (activeDevices.isEmpty()) Text("暂无已授权设备记录，可点击「刷新设备列表」重新拉取。", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) else {
                    activeDevices.forEach { dev ->
                        Surface(color = colors.surface, shape = VaultDesignTokens.InputShape, border = VaultDesignTokens.cardBorderStroke(), modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("${dev.name.ifBlank { "未命名设备" }}${if (dev.isCurrent) "（本机）" else ""}${if (dev.hasRoleInfo && dev.canManage) " · 管理员" else ""}", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${dev.platform.ifBlank { "未知平台" }} · ${dev.deviceId}", style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (dev.isCurrent) {
                                    Text("本机", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = colors.primary, modifier = Modifier.padding(start = 8.dp))
                                } else {
                                    OutlinedButton(
                                        onClick = { controller.revokeAuthorizedDevice(dev.deviceId) }, enabled = !controller.isBusy && controller.currentDeviceCanManage != false,
                                        shape = VaultDesignTokens.PillShape, border = BorderStroke(1.dp, colors.error.copy(alpha = 0.65f)),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp), modifier = Modifier.height(34.dp)
                                    ) { Text("吊销", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold) }
                                }
                            }
                        }
                    }
                }
            }
            EmergencyStepCard(2, "高危关键账号优先改密清单", Icons.Default.Key) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("本会话改密进度", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Text("已处理 $handledCount / ${criticalEntries.size}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = colors.primary)
                }
                LinearProgressIndicator(
                    progress = { if (criticalEntries.isEmpty()) 0f else handledCount.toFloat() / criticalEntries.size },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(VaultDesignTokens.PillShape),
                    color = colors.secondary, trackColor = colors.surfaceVariant
                )
                if (criticalEntries.isEmpty()) Text("当前密码库暂无活跃账号可列入应急清单。", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) else {
                    criticalEntries.forEach { e ->
                        val isHandled = e.uuid in handledUuids
                        val isCritical = isEmergencyCritical(e)
                        Surface(color = colors.surface, shape = VaultDesignTokens.InputShape, border = VaultDesignTokens.cardBorderStroke(), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(isHandled, onCheckedChange = { checked -> handledUuids = if (checked) handledUuids + e.uuid else handledUuids - e.uuid })
                                    Column(Modifier.weight(1f)) {
                                        Text(e.title.ifBlank { "未命名账号" } + (if (isCritical) " · 关键" else ""), style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold, color = if (isCritical) colors.tertiary else colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(listOf(e.username, e.url).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "未填写账号 / 网址" },
                                            style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Button({ onOpenRotation(e) }, shape = VaultDesignTokens.PillShape, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp), modifier = Modifier.height(34.dp)) {
                                        Text("安全改密", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                    }
                                    TextButton({ controller.markEntryEmergencyCritical(e.uuid, !isCritical) }, enabled = !controller.isBusy,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp), modifier = Modifier.height(34.dp)) {
                                        Text(if (isCritical) "取消关键标记" else "关键标记", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            EmergencyStepCard(3, "切断桥接令牌与更换主密码", Icons.Default.Security) {
                Text("重置后旧浏览器扩展令牌立即失效；更换主密码与 .keyx 后，其他同步设备必须使用新凭据。", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton({ controller.regenerateBrowserBridgeToken() }, shape = VaultDesignTokens.PillShape) { Text("重置浏览器桥接令牌") }
                    GradientButton("前往更换主密码 / 密钥文件", Icons.Default.Key, onClick = onOpenMasterChange)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    }
}

@Composable
private fun EmergencyStepCard(number: Int, title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    Surface(color = VaultDesignTokens.softWellColor(), shape = VaultDesignTokens.CardShape, border = VaultDesignTokens.cardBorderStroke(), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("步骤 $number：$title", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            }
            content()
        }
    }
}

private fun isEmergencyCritical(entry: VaultEntry) =
    entry.customFields[VaultEntry.CUSTOM_FIELD_EMERGENCY_CRITICAL]?.trim()?.lowercase().let { it == "1" || it == "true" }
