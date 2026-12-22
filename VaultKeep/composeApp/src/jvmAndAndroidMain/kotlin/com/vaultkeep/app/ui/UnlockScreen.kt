package com.vaultkeep.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.core.VaultVersion
import com.vaultkeep.core.crypto.MasterPasswordPolicy
import com.vaultkeep.core.crypto.PasswordGenerator
import org.jetbrains.compose.resources.painterResource
import vaultkeep.composeapp.generated.resources.Res
import vaultkeep.composeapp.generated.resources.vault_alice

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UnlockScreen(controller: VaultAppController) {
    var modeIndex by remember(controller.vaultFileExists) {
        mutableStateOf(if (controller.vaultFileExists) 0 else 1)
    } // 0 = 解锁已有库, 1 = 创建新库, 2 = 加入方案B私人同步库
    val createMode = modeIndex == 1
    val joinMode = modeIndex == 2
    var vaultName by remember { mutableStateOf("我的私人密码库") }
    var masterPassword by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var joinPairingBundle by remember { mutableStateOf("") }
    var showMultiVaultDialog by remember { mutableStateOf(false) }
    var joinDeviceName by remember {
        mutableStateOf(if (controller.platformBridge.isDesktop) "我的电脑" else "我的安卓手机")
    }

    val strength = remember(masterPassword) { PasswordGenerator.evaluateStrength(masterPassword) }
    val hasBiometric = remember(controller.currentVaultFile, controller.isUnlocked) {
        controller.platformBridge.supportsBiometric && controller.hasBiometricEnrolled()
    }
    val strengthColor = when {
        strength.level.scoreWeight <= 35 -> MaterialTheme.colorScheme.error
        strength.level.scoreWeight <= 60 -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.secondary
    }
    val colors = MaterialTheme.colorScheme
    val isDark = colors.background.luminance() < 0.5f

    val submitUnlockOrCreate: () -> Unit = {
        if (!controller.isBusy) {
            if (createMode) {
                if (masterPassword != confirmPassword) {
                    controller.showMessage("两次输入的主密码不一致")
                } else {
                    controller.createNewVault(vaultName, masterPassword)
                }
            } else {
                controller.unlockVault(masterPassword)
            }
        }
    }

    val backdropBrush = Brush.linearGradient(
        colors = if (isDark) {
            listOf(Color(0xFF0C1630), Color(0xFF0B1120), Color(0xFF0A1D28))
        } else {
            listOf(Color(0xFFEAF0FF), Color(0xFFF3F6FB), Color(0xFFE6F6F5))
        }
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(backdropBrush)
            .padding(horizontal = 16.dp, vertical = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .widthIn(max = 468.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = colors.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = if (isDark) 4.dp else 6.dp),
            border = BorderStroke(
                1.dp,
                if (isDark) colors.outline.copy(alpha = 0.65f) else colors.primary.copy(alpha = 0.12f)
            )
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 22.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 顶部品牌头（图标光环 + 标题 + 版本徽章）
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Surface(
                        color = VaultDesignTokens.iconWellColor(),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.5.dp, VaultDesignTokens.PrimaryGradientBrush),
                        modifier = Modifier.size(48.dp)
                    ) {
                        Image(painterResource(Res.drawable.vault_alice), null, Modifier.fillMaxSize())
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Text(
                                text = "VaultKeep 密匣",
                                style = MaterialTheme.typography.titleLarge,
                                fontSize = 21.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.onSurface
                            )
                            Surface(
                                color = colors.primaryContainer,
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = "v${VaultVersion.NAME}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                        Text(
                            text = "本地零知识加密 · KDBX 4.1 · ${controller.platformBridge.platformName}",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // 3.0 精致模式分段切换
                Surface(
                    color = VaultDesignTokens.softWellColor(),
                    shape = VaultDesignTokens.InputShape,
                    border = VaultDesignTokens.cardBorderStroke(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        listOf("打开已有库", "新建密码库", "扫码配对加入").forEachIndexed { index, label ->
                            val selected = modeIndex == index
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(VaultDesignTokens.CompactChipShape)
                                    .background(if (selected) colors.primary else Color.Transparent)
                                    .clickable {
                                        modeIndex = index
                                        controller.clearUnlockError()
                                    }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontSize = 12.5.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (selected) colors.onPrimary else colors.onSurfaceVariant,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                // 统一密码库档案 + 文件位置卡（消除同名重复，一行集成多库切换与文件更换）
                val profileName = controller.activeProfile.name
                val catName = controller.activeProfile.category.displayName
                val profileTitle = if (profileName == catName) profileName else "$profileName · $catName"
                Surface(
                    color = VaultDesignTokens.softWellColor(),
                    shape = VaultDesignTokens.InputShape,
                    border = VaultDesignTokens.cardBorderStroke(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(colors.secondary)
                            )
                            Text(
                                text = profileTitle,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Surface(
                                onClick = { showMultiVaultDialog = true },
                                shape = VaultDesignTokens.CompactChipShape,
                                color = colors.surface,
                                border = VaultDesignTokens.cardBorderStroke()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        Icons.Default.FolderCopy,
                                        contentDescription = null,
                                        modifier = Modifier.size(13.dp),
                                        tint = colors.primary
                                    )
                                    Text(
                                        text = "多库(${controller.vaultProfiles.size})",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSurface
                                    )
                                }
                            }
                            if (!joinMode) {
                                Surface(
                                    onClick = {
                                        if (createMode) {
                                            controller.platformBridge.pickSaveFile(
                                                title = "选择新 KDBX 密码库保存路径",
                                                defaultFileName = "personal.kdbx"
                                            ) { file -> if (file != null) controller.selectVaultFile(file) }
                                        } else {
                                            controller.platformBridge.pickOpenFile(
                                                title = "选择已有 KDBX 密码库",
                                                extensions = listOf("kdbx")
                                            ) { file -> if (file != null) controller.selectVaultFile(file) }
                                        }
                                    },
                                    shape = VaultDesignTokens.CompactChipShape,
                                    color = colors.surface,
                                    border = VaultDesignTokens.cardBorderStroke()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.FolderOpen,
                                            contentDescription = null,
                                            modifier = Modifier.size(13.dp),
                                            tint = colors.primary
                                        )
                                        Text(
                                            text = "更换",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.primary
                                        )
                                    }
                                }
                            }
                        }
                        if (!joinMode) {
                            Text(
                                text = controller.currentVaultFile.absolutePath,
                                style = MaterialTheme.typography.labelSmall,
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                if (joinMode) {
                    Text(
                        text = "粘贴服务器（vkadmin invite）或管理员设备生成的「一次性配对码」，即可自动完成本机独立授权并拉取加密密码库。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                    CompactInputField(
                        value = joinDeviceName,
                        onValueChange = { joinDeviceName = it },
                        label = "本机设备名称",
                        placeholder = "如：办公电脑 / 安卓手机",
                        modifier = Modifier.fillMaxWidth()
                    )
                    CompactInputField(
                        value = joinPairingBundle,
                        onValueChange = {
                            joinPairingBundle = it
                            controller.clearUnlockError()
                        },
                        label = "一次性配对码（vaultkeep-pair://v1/...）",
                        placeholder = "粘贴或下方扫码填入",
                        singleLine = false,
                        minHeight = 56.dp,
                        modifier = Modifier.fillMaxWidth()
                    )
                    PageAction(
                        onClick = {
                            controller.scanQrForPairingBundle { scanned ->
                                joinPairingBundle = scanned
                                controller.clearUnlockError()
                            }
                        },
                        enabled = !controller.isBusy,
                        modifier = Modifier.fillMaxWidth().height(38.dp)
                    ) {
                        Icon(
                            Icons.Default.PhotoCamera,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                            tint = colors.secondary
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("使用摄像头扫描配对二维码")
                    }
                    UnlockErrorBanner(controller.unlockError)
                    if (controller.isBusy) {
                        UnlockBusyRow(controller.busyMessage)
                    } else {
                        GradientPrimaryButton(
                            text = "授权配对并拉取加密密码库",
                            icon = Icons.Default.Shield,
                            onClick = {
                                controller.redeemPrivatePairingBundle(
                                    bundleText = joinPairingBundle,
                                    deviceName = joinDeviceName,
                                    downloadToLocal = true
                                ) { ok, _ ->
                                    if (ok) {
                                        joinPairingBundle = ""
                                        modeIndex = 0
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                } else {
                    if (createMode) {
                        CompactInputField(
                            value = vaultName,
                            onValueChange = { vaultName = it },
                            label = "密码库名称",
                            placeholder = "如：个人密码库 / 工作密码库",
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    // 主密码输入（支持桌面端回车直接解锁）
                    CompactInputField(
                        value = masterPassword,
                        onValueChange = {
                            masterPassword = it
                            controller.clearUnlockError()
                        },
                        placeholder = if (createMode) "设置主密码（至少 ${MasterPasswordPolicy.MIN_LENGTH} 个字符）" else "输入主密码（按 Enter 解锁）",
                        minHeight = 44.dp,
                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        leadingIcon = {
                            Icon(
                                Icons.Default.Lock,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = colors.primary.copy(alpha = 0.85f)
                            )
                        },
                        trailingIcon = {
                            IconButton(onClick = { passwordVisible = !passwordVisible }, modifier = Modifier.size(34.dp)) {
                                Icon(
                                    imageVector = if (passwordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = "显示或隐藏主密码",
                                    modifier = Modifier.size(19.dp),
                                    tint = colors.onSurfaceVariant
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .onPreviewKeyEvent { ev ->
                                if (!createMode && ev.type == KeyEventType.KeyDown &&
                                    (ev.key == Key.Enter || ev.key == Key.NumPadEnter) &&
                                    masterPassword.isNotEmpty()
                                ) {
                                    submitUnlockOrCreate()
                                    true
                                } else false
                            }
                    )

                    if (createMode) {
                        if (masterPassword.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                LinearProgressIndicator(
                                    progress = { (strength.level.scoreWeight / 100f).coerceIn(0.05f, 1f) },
                                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(50)),
                                    color = strengthColor,
                                    trackColor = colors.surfaceVariant
                                )
                                Text(
                                    text = "主密码强度：${strength.level.label}（${strength.entropyBits} bits）",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                        }

                        CompactInputField(
                            value = confirmPassword,
                            onValueChange = {
                                confirmPassword = it
                                controller.clearUnlockError()
                            },
                            placeholder = "再次确认主密码",
                            minHeight = 44.dp,
                            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Lock,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = colors.onSurfaceVariant
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .onPreviewKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyDown &&
                                        (ev.key == Key.Enter || ev.key == Key.NumPadEnter) &&
                                        confirmPassword.isNotEmpty()
                                    ) {
                                        submitUnlockOrCreate()
                                        true
                                    } else false
                                }
                        )
                    }

                    // 紧凑单行自适应密钥文件 (.keyx) 双因素条
                    val keyMissing = controller.isSelectedKeyFileMissing
                    Surface(
                        color = if (keyMissing) colors.errorContainer.copy(alpha = 0.45f)
                        else VaultDesignTokens.softWellColor(),
                        shape = VaultDesignTokens.InputShape,
                        border = BorderStroke(
                            1.dp,
                            if (keyMissing) colors.error.copy(alpha = 0.4f) else VaultDesignTokens.cardBorderColor()
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        AdaptiveSingleRow(
                            breakWidth = 360.dp,
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                            horizontalSpacing = 8.dp,
                            verticalSpacing = 5.dp,
                            leading = {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Surface(
                                        color = if (keyMissing) colors.errorContainer else colors.secondaryContainer,
                                        shape = RoundedCornerShape(7.dp),
                                        modifier = Modifier.size(28.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                Icons.Default.Key,
                                                contentDescription = null,
                                                tint = if (keyMissing) colors.error else colors.secondary,
                                                modifier = Modifier.size(15.dp)
                                            )
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        Text(
                                            text = "密钥文件 (.keyx) 双因素",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.onSurface
                                        )
                                        Text(
                                            text = when {
                                                keyMissing -> "文件缺失：${controller.selectedKeyFile?.name}，请重选或解绑"
                                                controller.selectedKeyFile != null -> "已加载：${controller.selectedKeyFile?.name}（离线保管）"
                                                else -> "未启用（可选，建议本地离线保管）"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            fontSize = 11.sp,
                                            color = if (keyMissing) colors.error else colors.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            },
                            trailing = {
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                        modifier = Modifier.height(28.dp),
                                        onClick = {
                                            controller.platformBridge.pickOpenFile(
                                                title = "选择密钥文件 (.keyx / .key)",
                                                extensions = listOf("keyx", "key", "xml")
                                            ) { file -> if (file != null) controller.selectKeyFile(file) }
                                        }
                                    ) {
                                        Text(if (keyMissing) "重选" else "选择", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    if (createMode) {
                                        TextButton(
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                            modifier = Modifier.height(28.dp),
                                            onClick = { controller.generateUniqueKeyFile("vaultkeep_key") }
                                        ) {
                                            Text("生成", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                    if (controller.selectedKeyFile != null) {
                                        TextButton(
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            modifier = Modifier.height(28.dp),
                                            onClick = { controller.selectKeyFile(null) }
                                        ) {
                                            Text(
                                                text = if (keyMissing) "解绑" else "清除",
                                                fontSize = 12.sp,
                                                color = if (keyMissing) colors.error else colors.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        )
                    }

                    UnlockErrorBanner(controller.unlockError)

                    if (controller.isBusy) {
                        UnlockBusyRow(controller.busyMessage)
                    } else {
                        GradientPrimaryButton(
                            text = if (createMode) "创建并加密密码库" else "解密并进入密码库",
                            icon = Icons.Default.Lock,
                            onClick = submitUnlockOrCreate,
                            modifier = Modifier.fillMaxWidth()
                        )

                        if (!createMode && hasBiometric) {
                            OutlinedButton(
                                onClick = { controller.unlockWithBiometric() },
                                modifier = Modifier.fillMaxWidth().height(42.dp),
                                shape = VaultDesignTokens.InputShape,
                                border = VaultDesignTokens.cardBorderStroke()
                            ) {
                                Icon(
                                    Icons.Default.Fingerprint,
                                    contentDescription = null,
                                    tint = colors.primary,
                                    modifier = Modifier.size(19.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "指纹 / 生物识别快速解锁",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colors.onSurface,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = VaultDesignTokens.cardBorderColor().copy(alpha = 0.65f))
                    Text(
                        text = if (createMode) {
                            "安全声明：主密码永不离开本机，也无法找回，请牢记并做好离线备份。"
                        } else {
                            "Argon2id 硬件级抗暴力破解 · 主密码与密钥文件永不上传"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                }
            }
        }
    }

    if (showMultiVaultDialog) {
        MultiVaultManagerDialog(
            controller = controller,
            onDismiss = { showMultiVaultDialog = false }
        )
    }
}

@Composable
private fun UnlockErrorBanner(error: String?) {
    if (error.isNullOrBlank()) return
    Surface(
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
        shape = VaultDesignTokens.InputShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = error,
            color = MaterialTheme.colorScheme.onErrorContainer,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp)
        )
    }
}

@Composable
private fun UnlockBusyRow(message: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.2.dp)
        Spacer(Modifier.width(10.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun GradientPrimaryButton(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .height(46.dp)
            .clip(VaultDesignTokens.InputShape)
            .background(VaultDesignTokens.PrimaryGradientBrush)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = text,
                color = Color.White,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
