package com.vaultkeep.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.vaultkeep.core.crypto.MasterPasswordPolicy
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.state.VaultCategory
import com.vaultkeep.app.theme.VaultDesignTokens
import com.vaultkeep.core.crypto.QrCodeCodec
import com.vaultkeep.core.crypto.QrMatrix
import com.vaultkeep.core.crypto.TotpCodeSnapshot
import com.vaultkeep.core.crypto.TotpConfig
import com.vaultkeep.core.crypto.TotpEngine
import com.vaultkeep.core.importer.ParsedTotpToken
import com.vaultkeep.core.importer.TotpImportDisposition
import com.vaultkeep.core.importer.TotpImporter
import com.vaultkeep.core.importer.TotpParseResult
import com.vaultkeep.core.model.VaultEntry
import kotlinx.coroutines.delay

/**
 * 独立 2FA 动态密码实时查看与迁移中心：
 * - 顶部即时本地解码区：粘贴任意 Base32 密钥 / `otpauth://` / Google `otpauth-migration://`，毫秒级实时出码且零联网；
 * - 原生集成 Google Authenticator 二维码截图解码（对标 `decodeGoogleOTP`）与 Microsoft Authenticator `PhoneFactor` SQLite/JSON 导入（对标 `Microsoft-Authenticator-Export`）；
 * - 底部实时动态码看板：所有加密库中的 2FA 令牌同屏实时倒计时、下一周期预览、一键复制与离线二维码展示。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AuthenticatorScreen(
    controller: VaultAppController,
    onEditEntry: (VaultEntry) -> Unit
) {
    // 200ms 刷新一次，让进度条倒计时丝滑流畅
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(200L)
            nowMillis = System.currentTimeMillis()
        }
    }

    // 即时查看器状态
    var quickInput by remember { mutableStateOf("") }
    var quickTitle by remember { mutableStateOf("") }
    var quickAccount by remember { mutableStateOf("") }
    var showQuickQrMenu by remember { mutableStateOf(false) }

    // 列表筛选与搜索状态
    var searchText by remember { mutableStateOf("") }
    var onlyFavorites by remember { mutableStateOf(false) }
    var selectedCategory by remember(controller.activeProfile.id, controller.vaultData?.rootGroupUuid) { mutableStateOf("all") }

    // 导入 / 导出 / 迁移校验弹窗状态
    var includeMsNative8Digit by remember { mutableStateOf(true) }
    var showBatchPasteDialog by remember { mutableStateOf(false) }
    var batchPasteText by remember { mutableStateOf("") }
    var pendingImportPreview by remember { mutableStateOf<TotpParseResult?>(null) }
    var attachToMatchingOnImport by remember { mutableStateOf(true) }
    var showExportConfirmDialog by remember { mutableStateOf(false) }
    var showConsistencyDialog by remember { mutableStateOf(false) }
    var qrPreviewTarget by remember { mutableStateOf<Pair<String, TotpConfig>?>(null) }

    // 即将过期（≤5秒）自动等待下一周期后复制队列：(entryUuid, entryTitle, oldCode)
    var waitingNextPeriodCopy by remember { mutableStateOf<Triple<String, String, String>?>(null) }

    val quickParsed = remember(quickInput) {
        if (quickInput.isBlank()) null else TotpImporter.parseFlexibleInput(quickInput)
    }
    val quickSingleToken = quickParsed?.takeIf { it.tokens.size == 1 }?.tokens?.firstOrNull()
    val quickSingleSnap = quickSingleToken?.let { TotpEngine.generate(it.config, nowMillis) }

    val allSavedEntries = remember(controller.vaultData) { controller.filteredTotpEntries("", false) }
    val pinnedSavedEntries = remember(controller.vaultData) { controller.filteredTotpEntries("", true) }
    val groupNameMap = remember(controller.vaultData) {
        val v = controller.vaultData
        v?.groups
            ?.filter { !it.isRecycleBin && it.uuid != v.rootGroupUuid }
            ?.associate { it.uuid to it.name }
            .orEmpty()
    }
    val categoryOptions = remember(allSavedEntries, groupNameMap) {
        val list = mutableListOf<TotpCategoryOption>()
        list += TotpCategoryOption("all", "全部", allSavedEntries.size)
        val byGroup = allSavedEntries.groupBy { it.groupUuid }
        groupNameMap.forEach { (uuid, name) ->
            val cnt = byGroup[uuid]?.size ?: 0
            if (cnt > 0) list += TotpCategoryOption("group:$uuid", name, cnt)
        }
        val ungroupedCount = allSavedEntries.count { it.groupUuid !in groupNameMap }
        if (ungroupedCount > 0 && list.size > 1) {
            list += TotpCategoryOption("ungrouped", "未分组", ungroupedCount)
        }
        val linkedCount = allSavedEntries.count { it.password.isNotBlank() }
        val standaloneCount = allSavedEntries.size - linkedCount
        if (linkedCount > 0 && standaloneCount > 0) {
            list += TotpCategoryOption("linked", "关联账号", linkedCount)
            list += TotpCategoryOption("standalone", "独立令牌", standaloneCount)
        }
        val genericTags = setOf("2fa", "totp", "otp", "authenticator")
        val tagCounts = linkedMapOf<String, Int>()
        allSavedEntries.forEach { entry ->
            entry.tags.map { it.trim() }.filter { it.isNotBlank() && it.lowercase() !in genericTags }.distinct().forEach { tag ->
                tagCounts[tag] = (tagCounts[tag] ?: 0) + 1
            }
        }
        tagCounts.forEach { (tag, cnt) ->
            if (list.none { it.label == tag }) {
                list += TotpCategoryOption("tag:$tag", "#$tag", cnt)
            }
        }
        list
    }
    if (selectedCategory != "all" && categoryOptions.none { it.key == selectedCategory }) {
        selectedCategory = "all"
    }
    val savedEntries = remember(controller.vaultData, searchText, onlyFavorites, selectedCategory, groupNameMap) {
        val base = if (searchText.isBlank()) {
            if (onlyFavorites) pinnedSavedEntries else allSavedEntries
        } else controller.filteredTotpEntries(searchText, onlyFavorites)
        when {
            selectedCategory == "all" -> base
            selectedCategory == "ungrouped" -> base.filter { it.groupUuid !in groupNameMap }
            selectedCategory == "linked" -> base.filter { it.password.isNotBlank() }
            selectedCategory == "standalone" -> base.filter { it.password.isBlank() }
            selectedCategory.startsWith("group:") -> {
                val g = selectedCategory.removePrefix("group:")
                base.filter { it.groupUuid == g }
            }
            selectedCategory.startsWith("tag:") -> {
                val t = selectedCategory.removePrefix("tag:")
                base.filter { entry -> entry.tags.any { it.trim().equals(t, ignoreCase = true) } }
            }
            else -> base
        }
    }

    val totpCodeColor = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) {
        VaultDesignTokens.TotpCodeDark
    } else {
        VaultDesignTokens.TotpCodeLight
    }

    val saveQuickSingleToken: () -> Unit = {
        val token = quickSingleToken
        if (token != null) {
            controller.quickSaveTotpEntry(
                title = quickTitle.ifBlank { token.title },
                accountName = quickAccount.ifBlank { token.accountName },
                config = token.config,
                attachToMatchingEntries = true,
                password = token.password,
                notes = token.notes,
                sourceHint = token.sourceHint.ifBlank { "手动添加" }
            )
            quickInput = ""
            quickTitle = ""
            quickAccount = ""
        }
    }

    // 监测等待下一周期自动复制：一旦新周期码刷新即自动复制到剪贴板！
    LaunchedEffect(nowMillis, waitingNextPeriodCopy) {
        val target = waitingNextPeriodCopy ?: return@LaunchedEffect
        val (uuid, title, oldCode) = target
        val entry = controller.vaultData?.entries?.firstOrNull { it.uuid == uuid }
        val cfg = entry?.totpUri?.let { TotpEngine.parse(it, fallbackIssuer = entry.title, fallbackAccount = entry.username) }
        if (cfg == null) {
            waitingNextPeriodCopy = null
            return@LaunchedEffect
        }
        val latest = TotpEngine.generate(cfg, nowMillis)
        if (latest.code != oldCode) {
            waitingNextPeriodCopy = null
            controller.copySecret("$title 2FA 新周期验证码", latest.code, isSensitive = true)
        }
    }

    val phone = !controller.platformBridge.isDesktop
    var importExpanded by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    val scan: () -> Unit = {
        controller.scanQrForTotpFromCamera { pendingImportPreview = it }
    }
    fun pickTokens(title: String, extensions: List<String>) {
        controller.platformBridge.pickTransientImportFile(title = title, extensions = extensions) { file, cleanup ->
            if (file == null) cleanup()
            else controller.parseTotpFromPickedFile(file, includeMsNative8Digit, cleanup) { parsed, _ ->
                if (parsed != null) pendingImportPreview = parsed
            }
        }
    }
    val pickMicrosoft: () -> Unit = {
        pickTokens("选择微软验证器 PhoneFactor 数据库或 dump.py JSON", emptyList())
    }
    val pickFile: () -> Unit = {
        pickTokens("选择 2FA 导出文件（.vk2fa 加密备份 / JSON / CSV / TXT）", listOf("vk2fa", "json", "csv", "txt"))
    }
    val pickImage: () -> Unit = {
        pickTokens("选择 Google 迁移二维码或任意 2FA 二维码截图", listOf("png", "jpg", "jpeg", "bmp", "webp"))
    }

    ScrollableList(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = if (phone) 10.dp else 16.dp, end = if (phone) 10.dp else 8.dp),
        contentPadding = PaddingValues(top = if (phone) 8.dp else 10.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(if (phone) 6.dp else 10.dp)
    ) {
        // ==================== 1. 顶部 Hero 即时 2FA 查码与导入 ====================
        item {
            Card(
                shape = VaultDesignTokens.CardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = if (phone) 0.dp else 2.dp),
                border = VaultDesignTokens.cardBorderStroke(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = if (phone) 11.dp else 14.dp, vertical = if (phone) 8.dp else 14.dp),
                    verticalArrangement = Arrangement.spacedBy(if (phone) 6.dp else 10.dp)
                ) {
                    if (phone) {
                        MobileAuthenticatorHeading(
                            onCheck = { showConsistencyDialog = true },
                            onCreateVault = { controller.createVaultProfile("独立 2FA 验证器库", VaultCategory.AUTHENTICATOR_ONLY) }
                        )
                    } else FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconWell(icon = Icons.Default.VpnKey, boxSize = 42.dp, iconSize = 21.dp)
                            Spacer(Modifier.width(10.dp))
                            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text(
                                    text = "2FA 动态验证码",
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "本地生成 · 点击验证码复制",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            CompactPillButton(
                                text = "迁移核对",
                                icon = Icons.Default.VerifiedUser,
                                onClick = { showConsistencyDialog = true }
                            )
                            CompactPillButton(
                                text = "独立 2FA 库",
                                icon = Icons.Default.FolderCopy,
                                onClick = {
                                    controller.createVaultProfile("独立 2FA 验证器库", VaultCategory.AUTHENTICATOR_ONLY)
                                }
                            )
                        }
                    }

                    // 响应式双栏主体：宽屏左右并排，窄屏上下堆叠
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        val wideHero = !phone && maxWidth >= 680.dp
                        val stackMetadata = phone && maxWidth / LocalDensity.current.fontScale < 265.dp

                        val leftPane: @Composable () -> Unit = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (!phone) FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "密钥",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(top = 8.dp)
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Box {
                                            CompactPillButton(
                                                text = "扫码或导入",
                                                icon = Icons.Default.QrCodeScanner,
                                                onClick = { showQuickQrMenu = true },
                                                enabled = !controller.isBusy
                                            )
                                            DropdownMenu(
                                                expanded = showQuickQrMenu,
                                                onDismissRequest = { showQuickQrMenu = false }
                                            ) {
                                                DropdownMenuItem(
                                                    text = { Text("摄像头扫码") },
                                                    leadingIcon = {
                                                        Icon(
                                                            Icons.Default.PhotoCamera,
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary
                                                        )
                                                    },
                                                    onClick = {
                                                        showQuickQrMenu = false
                                                        scan()
                                                    }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("上传二维码截图") },
                                                    leadingIcon = {
                                                        Icon(
                                                            Icons.Default.Image,
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary
                                                        )
                                                    },
                                                    onClick = {
                                                        showQuickQrMenu = false
                                                        pickImage()
                                                    }
                                                )
                                            }
                                        }
                                        CompactPillButton(
                                            text = "保存到库",
                                            icon = Icons.Default.Add,
                                            onClick = saveQuickSingleToken,
                                            enabled = quickSingleToken != null && !controller.isBusy
                                        )
                                    }
                                }

                                // 主输入行：柔和浅灰底输入框 + 蓝青渐变主按钮
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = quickInput,
                                        onValueChange = {
                                            controller.recordUserActivity()
                                            quickInput = it
                                        },
                                        placeholder = {
                                            Text(
                                                text = if (phone) "粘贴密钥或链接" else "粘贴 Base32 密钥或链接",
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.bodyMedium
                                            )
                                        },
                                        trailingIcon = {
                                            if (quickInput.isNotEmpty()) {
                                                IconButton(onClick = {
                                                    quickInput = ""
                                                    quickTitle = ""
                                                    quickAccount = ""
                                                }) {
                                                    Icon(
                                                        Icons.Default.Close,
                                                        contentDescription = "清空",
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                        },
                                        minLines = 1,
                                        maxLines = 3,
                                        shape = VaultDesignTokens.InputShape,
                                        colors = vaultFieldColors(),
                                        modifier = Modifier.weight(1f)
                                    )

                                    if (!phone && quickSingleSnap != null) {
                                        GradientPillButton(
                                            text = "复制动态码", icon = Icons.Default.ContentCopy,
                                            onClick = { controller.copySecret("实时 2FA 验证码", quickSingleSnap.code, isSensitive = true) },
                                            height = 42.dp
                                        )
                                    }
                                }

                                if (phone && quickSingleSnap != null) {
                                    MobileCodePanel(quickSingleSnap, totpCodeColor) {
                                        controller.copySecret("实时 2FA 验证码", quickSingleSnap.code, isSensitive = true)
                                    }
                                } else if (phone && quickParsed?.tokens.isNullOrEmpty()) {
                                    MobileActionPair(
                                        "扫码添加", Icons.Default.QrCodeScanner, scan,
                                        "相册导入", Icons.Default.Image, pickImage, !controller.isBusy
                                    )
                                }

                                if (quickParsed != null) {
                                    when {
                                        quickParsed.tokens.size == 1 && quickSingleToken != null -> {
                                            val token = quickSingleToken
                                            // 可选服务名 / 账号备注
                                            FlowRow(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                maxItemsInEachRow = if (stackMetadata) 1 else 2
                                            ) {
                                                OutlinedTextField(
                                                    value = quickTitle,
                                                    onValueChange = { quickTitle = it },
                                                    label = { Text(if (phone) "服务名" else "服务名（可选）", maxLines = 1) },
                                                    placeholder = { Text(token.title.ifBlank { "如 GitHub / 微软" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                                    singleLine = true,
                                                    shape = VaultDesignTokens.InputShape,
                                                    colors = vaultFieldColors(),
                                                    modifier = Modifier.weight(1f)
                                                )
                                                OutlinedTextField(
                                                    value = quickAccount,
                                                    onValueChange = { quickAccount = it },
                                                    label = { Text(if (phone) "账号备注" else "账号备注（可选）", maxLines = 1) },
                                                    placeholder = { Text(token.accountName.ifBlank { "邮箱/用户名" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                                    singleLine = true,
                                                    shape = VaultDesignTokens.InputShape,
                                                    colors = vaultFieldColors(),
                                                    modifier = Modifier.weight(1f)
                                                )
                                            }
                                            if (token.password.isNotEmpty()) {
                                                Surface(
                                                    color = VaultDesignTokens.iconWellColor(),
                                                    shape = VaultDesignTokens.InputShape,
                                                    border = VaultDesignTokens.cardBorderStroke(),
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.SpaceBetween
                                                    ) {
                                                        Text(
                                                            text = "已识别组合行：账号「${token.accountName.ifBlank { "-" }}」+ 密码（${token.password.length}位）+ 2FA，保存时将一并加密存入",
                                                            style = MaterialTheme.typography.labelMedium,
                                                            color = MaterialTheme.colorScheme.primary,
                                                            modifier = Modifier.weight(1f)
                                                        )
                                                        TextButton(
                                                            onClick = {
                                                                controller.copySecret("识别到的密码", token.password, isSensitive = true)
                                                            }
                                                        ) {
                                                            Text("复制密码")
                                                        }
                                                    }
                                                }
                                            }
                                            val showQr: () -> Unit = {
                                                val displayTitle = quickTitle.ifBlank { token.title }
                                                qrPreviewTarget = displayTitle to token.config.copy(
                                                    issuer = displayTitle, accountName = quickAccount.ifBlank { token.accountName }
                                                )
                                            }
                                            if (phone) MobileActionPair(
                                                if (token.password.isNotEmpty()) "全部保存" else "保存到库", Icons.Default.Add, saveQuickSingleToken,
                                                "二维码", Icons.Default.QrCode2, showQr, !controller.isBusy
                                            ) else Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                GradientPillButton(
                                                    text = if (token.password.isNotEmpty()) "保存账号+密码+2FA 到密匣" else "保存到 2FA 库",
                                                    icon = Icons.Default.Add,
                                                    onClick = saveQuickSingleToken,
                                                    enabled = !controller.isBusy,
                                                    height = 40.dp,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                CompactPillButton(
                                                    text = "二维码",
                                                    icon = Icons.Default.QrCode2,
                                                    onClick = showQr,
                                                    height = 40
                                                )
                                            }
                                        }

                                        quickParsed.tokens.size > 1 -> {
                                            Surface(
                                                color = VaultDesignTokens.softWellColor(),
                                                shape = VaultDesignTokens.InputShape,
                                                border = VaultDesignTokens.cardBorderStroke(),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(12.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(
                                                            text = "识别到 ${quickParsed.tokens.size} 个令牌",
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            fontWeight = FontWeight.SemiBold,
                                                            color = MaterialTheme.colorScheme.onSurface
                                                        )
                                                        Text(
                                                            text = quickParsed.detectedFormat,
                                                            style = MaterialTheme.typography.labelMedium,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                    }
                                                    CompactPillButton(
                                                        text = "预览批量导入",
                                                        icon = Icons.Default.UploadFile,
                                                        onClick = { pendingImportPreview = quickParsed },
                                                        height = 36
                                                    )
                                                }
                                            }
                                        }

                                        else -> {
                                            Surface(
                                                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                                                shape = VaultDesignTokens.InputShape,
                                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.18f)),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Text(
                                                    text = quickParsed.warnings.firstOrNull()
                                                        ?: "无法解析当前密钥，请确认是有效的 Base32 密钥、otpauth:// 或 Google 迁移链接",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.padding(10.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        val rightPane: @Composable () -> Unit = {
                            Surface(
                                color = VaultDesignTokens.softWellColor(),
                                shape = VaultDesignTokens.CardShape,
                                border = VaultDesignTokens.cardBorderStroke(),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (quickSingleToken != null && quickSingleSnap != null) {
                                    val token = quickSingleToken
                                    val snap = quickSingleSnap
                                    val urgent = snap.remainingSeconds <= 5
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                controller.copySecret("实时 2FA 验证码", snap.code, isSensitive = true)
                                            }
                                            .padding(horizontal = 12.dp, vertical = 9.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = token.title.ifBlank { "动态码" },
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Icon(
                                                imageVector = Icons.Default.ContentCopy,
                                                contentDescription = "点击复制",
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        FlowRow(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.Center,
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                modifier = Modifier.padding(end = 10.dp)
                                            ) {
                                                Text(
                                                    text = snap.formatted(),
                                                    fontFamily = FontFamily.Monospace,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = if (wideHero) 28.sp else 25.sp,
                                                    color = if (urgent) MaterialTheme.colorScheme.error else totpCodeColor,
                                                    maxLines = 1
                                                )
                                            }
                                            SecondsPill(seconds = snap.remainingSeconds, urgent = urgent)
                                        }
                                        TotpProgressBar(
                                            progress = snap.progress,
                                            urgent = urgent,
                                            height = 4.dp,
                                            gradient = true,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "下一码 ${snap.formattedNext()}",
                                                fontFamily = FontFamily.Monospace,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Text(
                                                text = "${token.config.digits}位 · ${token.config.algorithm.uriValue}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                } else {
                                    Row(
                                        Modifier.fillMaxWidth().heightIn(min = if (wideHero) 108.dp else 64.dp)
                                            .padding(horizontal = 16.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        IconWell(icon = Icons.Default.QrCodeScanner, boxSize = 36.dp, iconSize = 19.dp)
                                        Spacer(Modifier.width(10.dp))
                                        Column {
                                            Text("动态码", style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.SemiBold)
                                            Text(if (quickParsed != null && quickParsed.tokens.size > 1) "请预览批量导入"
                                                else "输入密钥后自动生成", style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        }

                        if (phone) {
                            leftPane()
                        } else if (wideHero) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                Box(modifier = Modifier.weight(1f)) { leftPane() }
                                Box(modifier = Modifier.weight(0.85f)) { rightPane() }
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                leftPane()
                                if (quickSingleSnap != null) rightPane()
                            }
                        }
                    }
                }
            }
        }

        // 迁移与导入
        item {
            if (phone) MobileImportPanel(
                expanded = importExpanded,
                onExpand = { importExpanded = !importExpanded },
                enabled = !controller.isBusy,
                pickFile = pickFile,
                pickMicrosoft = pickMicrosoft,
                paste = { showBatchPasteDialog = true },
                includeNative = includeMsNative8Digit,
                onIncludeNative = { includeMsNative8Digit = it }
            ) else Card(
                shape = VaultDesignTokens.CardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                border = VaultDesignTokens.cardBorderStroke(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        IconWell(icon = Icons.Default.UploadFile, boxSize = 32.dp, iconSize = 16.dp)
                        Text(
                            text = "迁移与导入",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    // 自适应流式布局（FlowRow）：窗口缩窄时自动换行重排，不再裁切右侧按钮
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        GradientPillButton(
                            text = "摄像头扫码",
                            icon = Icons.Default.PhotoCamera,
                            enabled = !controller.isBusy,
                            height = 38.dp,
                            onClick = scan
                        )

                        if (controller.platformBridge.supportsScreenQrScan) {
                            OutlinePillButton(
                                text = "屏幕识码",
                                icon = Icons.Default.QrCodeScanner,
                                enabled = !controller.isBusy,
                                onClick = {
                                    controller.scanQrForTotpFromScreen { parsed ->
                                        pendingImportPreview = parsed
                                    }
                                }
                            )
                        }

                        OutlinePillButton(
                            text = "图片导入",
                            icon = Icons.Default.Image,
                            enabled = !controller.isBusy,
                            onClick = pickImage
                        )

                        OutlinePillButton(
                            text = "微软验证器",
                            icon = Icons.Default.Storage,
                            enabled = !controller.isBusy,
                            onClick = pickMicrosoft
                        )

                        OutlinePillButton(
                            text = "文件导入",
                            icon = Icons.Default.UploadFile,
                            enabled = !controller.isBusy,
                            onClick = pickFile
                        )

                        OutlinePillButton(
                            text = "批量粘贴",
                            icon = Icons.Default.Add,
                            enabled = !controller.isBusy,
                            onClick = { showBatchPasteDialog = true }
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(VaultDesignTokens.InputShape)
                            .clickable { includeMsNative8Digit = !includeMsNative8Digit }
                    ) {
                        Checkbox(
                            checked = includeMsNative8Digit,
                            onCheckedChange = { includeMsNative8Digit = it }
                        )
                        Text(
                            text = "包含微软自带账号（8 位动态码）",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // 已保存的验证码
        item {
            if (phone) MobileSavedTools(
                count = allSavedEntries.size,
                pinnedCount = pinnedSavedEntries.size,
                onlyPinned = onlyFavorites,
                onPinFilter = { onlyFavorites = !onlyFavorites },
                categories = categoryOptions,
                selectedCategory = selectedCategory,
                onSelectCategory = { selectedCategory = it },
                showSearch = showSearch,
                onToggleSearch = {
                    showSearch = !showSearch
                    if (!showSearch) searchText = ""
                },
                query = searchText,
                onQuery = { searchText = it },
                waitNext = controller.preferences.waitNextTotpPeriodWhenExpiring,
                onWaitNext = { controller.updateWaitNextTotpPeriod(it) },
                export = { showExportConfirmDialog = true }
            ) else Card(
                shape = VaultDesignTokens.CardShape,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                border = VaultDesignTokens.cardBorderStroke(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    AdaptiveSingleRow(
                        breakWidth = 500.dp,
                        leading = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                IconWell(icon = Icons.Default.VpnKey, boxSize = 32.dp, iconSize = 17.dp)
                                Text(
                                    text = "已保存 2FA 令牌",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        },
                        trailing = {
                            Surface(
                                color = VaultDesignTokens.softWellColor(),
                                shape = RoundedCornerShape(50),
                                border = VaultDesignTokens.cardBorderStroke()
                            ) {
                                Row(
                                    modifier = Modifier.padding(3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    SavedSegment(
                                        label = "已保存",
                                        count = allSavedEntries.size,
                                        selected = !onlyFavorites,
                                        onClick = { onlyFavorites = false }
                                    )
                                    SavedSegment(
                                        label = "仅置顶",
                                        count = pinnedSavedEntries.size,
                                        selected = onlyFavorites,
                                        onClick = { onlyFavorites = true }
                                    )
                                }
                            }
                        }
                    )

                    if (categoryOptions.size > 1) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            categoryOptions.forEach { cat ->
                                CompactPillToggle(
                                    label = "${cat.label} (${cat.count})",
                                    selected = selectedCategory == cat.key,
                                    onClick = { selectedCategory = cat.key }
                                )
                            }
                        }
                    }

                    // 第二行：紧凑搜索框 + 操作芯片（宽屏一行、窄屏自动折行）
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        val wideTools = maxWidth >= 520.dp

                        val searchField: @Composable (Modifier) -> Unit = { fieldModifier ->
                            MobileSearchField(
                                value = searchText,
                                onValueChange = { searchText = it },
                                hint = "搜索账号或服务名…",
                                modifier = fieldModifier
                            )
                        }

                        val actionChips: @Composable () -> Unit = {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                val waitNext = controller.preferences.waitNextTotpPeriodWhenExpiring
                                Surface(
                                    onClick = { controller.updateWaitNextTotpPeriod(!waitNext) },
                                    shape = RoundedCornerShape(50),
                                    color = if (waitNext) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    },
                                    border = BorderStroke(
                                        1.dp,
                                        if (waitNext) {
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                                        } else {
                                            VaultDesignTokens.cardBorderColor()
                                        }
                                    )
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Timer,
                                            contentDescription = null,
                                            tint = if (waitNext) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Text(
                                            text = "剩 ≤5s 等下一码",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (waitNext) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = if (waitNext) "开" else "关",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (waitNext) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                CompactPillButton(
                                    text = "加密/明文导出",
                                    icon = Icons.Default.Download,
                                    onClick = { showExportConfirmDialog = true },
                                    enabled = allSavedEntries.isNotEmpty(),
                                    height = 38
                                )
                            }
                        }

                        if (wideTools) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                searchField(Modifier.weight(1f))
                                actionChips()
                            }
                        } else {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                searchField(Modifier.fillMaxWidth())
                                actionChips()
                            }
                        }
                    }
                }
            }
        }

        // ==================== 4. 实时 2FA 令牌卡片列表 ====================
        if (savedEntries.isEmpty()) {
            item {
                if (phone) MobileEmptyTokens(
                    searching = searchText.isNotBlank(),
                    onlyPinned = onlyFavorites,
                    hasCategoryFilter = selectedCategory != "all",
                    clear = {
                        searchText = ""
                        onlyFavorites = false
                        selectedCategory = "all"
                        showSearch = false
                    }
                ) else Card(
                    shape = VaultDesignTokens.CardShape,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    border = VaultDesignTokens.cardBorderStroke(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        IconWell(icon = Icons.Default.QrCode2, boxSize = 48.dp, iconSize = 24.dp)
                        Text(
                            text = when {
                                searchText.isNotBlank() -> "未找到匹配的 2FA 令牌"
                                selectedCategory != "all" || onlyFavorites -> "当前筛选下暂无 2FA 令牌"
                                else -> "加密库中还没有保存 2FA 令牌"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (searchText.isNotBlank() || selectedCategory != "all" || onlyFavorites) {
                            TextButton(onClick = {
                                searchText = ""
                                selectedCategory = "all"
                                onlyFavorites = false
                            }) { Text("重置筛选查看全部") }
                        } else {
                            Text(
                                text = "可以在上方直接粘贴 2FA 密钥实时看码并保存，或导入 Google / 微软验证器的导出截图与文件。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        } else {
            items(savedEntries, key = { it.uuid }) { entry ->
                val cfg = remember(entry.totpUri, entry.title, entry.username) {
                    entry.totpUri?.let {
                        TotpEngine.parse(it, fallbackIssuer = entry.title, fallbackAccount = entry.username)
                    }
                }
                if (cfg != null) {
                    val snap = TotpEngine.generate(cfg, nowMillis)
                    val isPinned = controller.isTotpPinned(entry)
                    val isWaitingNext = waitingNextPeriodCopy?.first == entry.uuid
                    val categoryLabel = groupNameMap[entry.groupUuid]
                        ?: entry.tags.firstOrNull { it.trim().lowercase() !in setOf("", "2fa", "totp", "otp", "authenticator") }?.trim()
                    LiveTotpTokenCard(
                        mobile = phone,
                        entry = entry,
                        config = cfg,
                        snapshot = snap,
                        categoryLabel = categoryLabel,
                        isPinned = isPinned,
                        isWaitingNext = isWaitingNext,
                        onTogglePin = { controller.toggleTotpPinned(entry.uuid) },
                        onCopyCode = {
                            if (controller.preferences.waitNextTotpPeriodWhenExpiring && snap.remainingSeconds <= 5) {
                                waitingNextPeriodCopy = Triple(entry.uuid, entry.title, snap.code)
                                controller.showMessage("「${entry.title}」剩余 ${snap.remainingSeconds} 秒，将在新周期到达后自动复制最新验证码")
                            } else {
                                waitingNextPeriodCopy = null
                                controller.copySecret("${entry.title} 2FA 验证码", snap.code, isSensitive = true)
                            }
                        },
                        onShowQr = {
                            qrPreviewTarget = entry.title to cfg
                        },
                        onEdit = { onEditEntry(entry) }
                    )
                }
            }
        }
    }

    // 批量粘贴导入对话框
    if (showBatchPasteDialog) {
        AlertDialog(
            onDismissRequest = { showBatchPasteDialog = false },
            shape = VaultDesignTokens.CardShape,
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("批量粘贴 2FA 密钥或迁移链接") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "每行一条，支持：\n• 账号----密码----2FA密钥（支持 --- / ---- / | 分隔，自动一并保存密码）\n• otpauth://totp/...\n• otpauth-migration://offline?data=...\n• 服务名:Base32密钥（或直接贴纯 Base32 密钥）\n• decodeGoogleOTP 导出的 JSON / CSV / TXT 文本",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = batchPasteText,
                        onValueChange = { batchPasteText = it },
                        label = { Text("粘贴全部内容") },
                        minLines = 5,
                        maxLines = 10,
                        shape = VaultDesignTokens.InputShape,
                        colors = vaultFieldColors(),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val parsed = TotpImporter.parseFlexibleInput(batchPasteText)
                        if (parsed.tokens.isEmpty()) {
                            controller.showMessage(parsed.warnings.firstOrNull() ?: "未识别到有效的 2FA 密钥")
                        } else {
                            showBatchPasteDialog = false
                            batchPasteText = ""
                            pendingImportPreview = parsed
                        }
                    },
                    enabled = batchPasteText.isNotBlank()
                ) {
                    Text("解析预览")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchPasteDialog = false }) { Text("取消") }
            }
        )
    }

    // 导入实时预览确认弹窗（支持逐条勾选 + 精确显示挂接去向与实时出码核对）
    pendingImportPreview?.let { preview ->
        val planItems = remember(preview, controller.vaultData, attachToMatchingOnImport) {
            val v = controller.vaultData
            if (v != null) TotpImporter.planImportPreview(preview.tokens, v, attachToMatchingOnImport)
            else emptyList()
        }
        TotpImportPreviewDialog(
            parseResult = preview,
            planItems = planItems,
            nowMillis = nowMillis,
            attachToMatching = attachToMatchingOnImport,
            onAttachToMatchingChange = { attachToMatchingOnImport = it },
            onDismiss = { pendingImportPreview = null },
            onConfirmImport = { selectedTokens ->
                controller.commitImportedTotpTokens(
                    tokens = selectedTokens,
                    attachToMatchingEntries = attachToMatchingOnImport
                ) {
                    pendingImportPreview = null
                    quickInput = ""
                }
            }
        )
    }

    // 加密 .vk2fa 备份包输入解密密码弹窗
    if (controller.pendingEncryptedTotpText != null) {
        var decPass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { controller.clearPendingEncryptedTotpText() },
            shape = VaultDesignTokens.CardShape,
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("解密 VaultKeep 加密 2FA 备份 (.vk2fa)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("请输入导出此加密 2FA 备份包时设置的保护密码：", style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(
                        value = decPass,
                        onValueChange = { decPass = it },
                        label = { Text("导出保护密码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        shape = VaultDesignTokens.InputShape,
                        colors = vaultFieldColors(),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        controller.decryptPendingEncryptedTotp(decPass) { parsed ->
                            pendingImportPreview = parsed
                        }
                    },
                    enabled = decPass.length >= 6 && !controller.isBusy
                ) {
                    Text("解密并预览")
                }
            },
            dismissButton = {
                TextButton(onClick = { controller.clearPendingEncryptedTotpText() }) { Text("取消") }
            }
        )
    }

    // 新设备迁移一致性核对弹窗
    if (showConsistencyDialog) {
        var observedInput by remember { mutableStateOf("") }
        val matches = remember(observedInput, nowMillis, controller.vaultData) {
            controller.verifyTotpMigrationCode(observedInput)
        }
        AlertDialog(
            onDismissRequest = { showConsistencyDialog = false },
            shape = VaultDesignTokens.CardShape,
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("迁移验证码一致性检查") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "输入旧手机验证器上此刻显示的 6 位或 8 位动态码，自动核对本库密钥与时间同步是否一致：",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = observedInput,
                        onValueChange = { observedInput = it.filter { ch -> ch.isDigit() || ch == ' ' }.take(10) },
                        label = { Text("输入旧验证器当前动态码") },
                        singleLine = true,
                        shape = VaultDesignTokens.InputShape,
                        colors = vaultFieldColors(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (observedInput.filter { it.isDigit() }.length >= 6) {
                        if (matches.isEmpty()) {
                            Text(
                                text = "未匹配到对应令牌（请检查密钥是否已导入，或核对手机与电脑系统时间是否偏差超过 30 秒）",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall
                            )
                        } else {
                            matches.forEach { m ->
                                val offsetText = when (m.offsetPeriods) {
                                    0 -> "✅ 当前周期完全一致"
                                    -1 -> "🟡 与上一周期一致（设备时钟相差约 30 秒以内）"
                                    else -> "🟡 与下一周期一致（设备时钟相差约 30 秒以内）"
                                }
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                                    shape = VaultDesignTokens.InputShape,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Text("${m.title}${if (m.accountName.isNotBlank()) "（${m.accountName}）" else ""}", fontWeight = FontWeight.Bold)
                                        Text(offsetText, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                        Text("本机当前码：${m.expectedCurrentCode}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = { showConsistencyDialog = false }) { Text("完成") }
            }
        )
    }

    // 单条 2FA 离线二维码查看弹窗
    qrPreviewTarget?.let { (title, cfg) ->
        TotpQrCodeDialog(
            title = title,
            config = cfg,
            nowMillis = nowMillis,
            onCopyUri = { controller.copySecret("$title otpauth URI", cfg.toOtpAuthUri(), isSensitive = true) },
            onCopySecret = { controller.copySecret("$title Base32 密钥", cfg.secretBase32, isSensitive = true) },
            onDismiss = { qrPreviewTarget = null }
        )
    }

    // 导出弹窗：默认推荐 AES-256-GCM 加密导出 (.vk2fa)，明文导出放在次级选项并保留安全提示
    if (showExportConfirmDialog) {
        var encPass by remember { mutableStateOf("") }
        var showPlainOptions by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showExportConfirmDialog = false },
            shape = VaultDesignTokens.CardShape,
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text("导出全部 2FA 令牌（默认加密保护）") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "推荐使用 AES-256-GCM 加密导出为 .vk2fa 文件，可直接在其他 VaultKeep 设备安全解密导入。",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = encPass,
                        onValueChange = { encPass = it },
                        label = { Text("设置加密导出密码（至少 ${MasterPasswordPolicy.BACKUP_MIN_LENGTH} 个字符）") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        shape = VaultDesignTokens.InputShape,
                        colors = vaultFieldColors(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(onClick = { showPlainOptions = !showPlainOptions }) {
                        Text(if (showPlainOptions) "收起明文迁移选项" else "高级：导出明文给第三方验证器（含风险提示）")
                    }
                    if (showPlainOptions) {
                        Text(
                            "警告：明文 TXT / JSON 包含未加密密钥，导入第三方验证器后请立即彻底删除。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(onClick = {
                                showExportConfirmDialog = false
                                controller.exportAllTotpToFile(asJson = false)
                            }) { Text("导出明文 otpauth TXT") }
                            OutlinedButton(onClick = {
                                showExportConfirmDialog = false
                                controller.exportAllTotpToFile(asJson = true)
                            }) { Text("导出明文 JSON") }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showExportConfirmDialog = false
                        controller.exportAllTotpEncrypted(encPass)
                    },
                    enabled = encPass.length >= 12
                ) {
                    Text("加密导出 (.vk2fa)")
                }
            },
            dismissButton = {
                TextButton(onClick = { showExportConfirmDialog = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun LiveTotpTokenCard(
    mobile: Boolean,
    entry: VaultEntry,
    config: TotpConfig,
    snapshot: TotpCodeSnapshot,
    categoryLabel: String?,
    isPinned: Boolean,
    isWaitingNext: Boolean,
    onTogglePin: () -> Unit,
    onCopyCode: () -> Unit,
    onShowQr: () -> Unit,
    onEdit: () -> Unit
) {
    val urgent = snapshot.remainingSeconds <= 5
    val codeColor = if (urgent) {
        MaterialTheme.colorScheme.error
    } else if (MaterialTheme.colorScheme.background.luminance() < 0.5f) {
        VaultDesignTokens.TotpCodeDark
    } else {
        VaultDesignTokens.TotpCodeLight
    }

    Card(
        shape = VaultDesignTokens.CardShape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        border = if (isPinned) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.32f))
        } else {
            VaultDesignTokens.cardBorderStroke()
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onCopyCode)
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val wideCard = maxWidth >= 600.dp

            if (mobile && !wideCard) {
                MobileToken(
                    entry, config, snapshot, categoryLabel, isPinned, isWaitingNext, codeColor,
                    onTogglePin, onCopyCode, onShowQr, onEdit
                )
            } else if (wideCard) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    IconWell(icon = Icons.Default.VpnKey, boxSize = 38.dp, iconSize = 19.dp)
                    TokenTitleBlock(
                        entry = entry,
                        config = config,
                        categoryLabel = categoryLabel,
                        isPinned = isPinned,
                        modifier = Modifier.weight(1f)
                    )
                    TokenCodeBlock(
                        snapshot = snapshot,
                        urgent = urgent,
                        codeColor = codeColor,
                        isWaitingNext = isWaitingNext,
                        codeSize = 20.sp,
                        alignment = Alignment.End,
                        modifier = Modifier.width(172.dp)
                    )
                    TokenCopyButton(onCopyCode = onCopyCode)
                    TokenActionButtons(
                        isPinned = isPinned,
                        onTogglePin = onTogglePin,
                        onShowQr = onShowQr,
                        onEdit = onEdit
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        IconWell(icon = Icons.Default.VpnKey, boxSize = 36.dp, iconSize = 18.dp)
                        TokenTitleBlock(
                            entry = entry,
                            config = config,
                            categoryLabel = categoryLabel,
                            isPinned = isPinned,
                            modifier = Modifier.weight(1f)
                        )
                        TokenActionButtons(
                            isPinned = isPinned,
                            onTogglePin = onTogglePin,
                            onShowQr = onShowQr,
                            onEdit = onEdit
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        TokenCodeBlock(
                            snapshot = snapshot,
                            urgent = urgent,
                            codeColor = codeColor,
                            isWaitingNext = isWaitingNext,
                            codeSize = 21.sp,
                            alignment = Alignment.Start,
                            modifier = Modifier.weight(1f)
                        )
                        TokenCopyButton(onCopyCode = onCopyCode)
                    }
                }
            }
        }
    }
}

@Composable
private fun TokenTitleBlock(
    entry: VaultEntry,
    config: TotpConfig,
    categoryLabel: String?,
    isPinned: Boolean,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = entry.title.ifBlank { config.issuer.ifBlank { "2FA 令牌" } },
                style = MaterialTheme.typography.titleMedium,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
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
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                    )
                }
            }
            if (isPinned) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(50)
                ) {
                    Text(
                        text = "置顶",
                        style = MaterialTheme.typography.labelMedium,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                    )
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                color = VaultDesignTokens.softWellColor(),
                shape = RoundedCornerShape(50),
                border = VaultDesignTokens.cardBorderStroke()
            ) {
                Text(
                    text = "${config.digits}位 · ${config.periodSeconds}s",
                    style = MaterialTheme.typography.labelMedium,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                )
            }
            val accountLabel = entry.username.ifBlank { config.accountName }
            if (accountLabel.isNotBlank()) {
                Text(
                    text = accountLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun TokenCodeBlock(
    snapshot: TotpCodeSnapshot,
    urgent: Boolean,
    codeColor: Color,
    isWaitingNext: Boolean,
    codeSize: TextUnit,
    alignment: Alignment.Horizontal,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = alignment,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = snapshot.formatted(),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = codeSize,
                color = codeColor,
                maxLines = 1
            )
            SecondsPill(seconds = snapshot.remainingSeconds, urgent = urgent)
        }
        TotpProgressBar(
            progress = snapshot.progress,
            urgent = urgent,
            height = 4.dp,
            modifier = Modifier.fillMaxWidth()
        )
        Text(
            text = "下一码 ${snapshot.formattedNext()}",
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
        if (isWaitingNext) {
            Text(
                text = "⏳ 正在等待新周期（${snapshot.remainingSeconds}s 后自动复制下一码）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun TokenCopyButton(onCopyCode: () -> Unit) {
    Surface(
        onClick = onCopyCode,
        shape = RoundedCornerShape(50),
        color = VaultDesignTokens.iconWellColor(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
        modifier = Modifier.size(36.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = "复制验证码",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(17.dp)
            )
        }
    }
}

@Composable
private fun TokenActionButtons(
    isPinned: Boolean,
    onTogglePin: () -> Unit,
    onShowQr: () -> Unit,
    onEdit: () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        MiniIconButton(
            icon = Icons.Default.PushPin,
            contentDescription = if (isPinned) "取消置顶" else "置顶常用码",
            tint = if (isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = onTogglePin
        )
        MiniIconButton(
            icon = Icons.Default.QrCode2,
            contentDescription = "显示二维码",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = onShowQr
        )
        MiniIconButton(
            icon = Icons.Default.Edit,
            contentDescription = "编辑",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = onEdit
        )
    }
}

@Composable
private fun MiniIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun SavedSegment(
    label: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
        border = if (selected) VaultDesignTokens.cardBorderStroke() else null,
        shadowElevation = if (selected) 1.dp else 0.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(
                text = "★",
                fontSize = 11.sp,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
            Surface(
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(50)
            ) {
                Text(
                    text = count.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                )
            }
        }
    }
}

@Composable
internal fun IconWell(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    boxSize: Dp = 40.dp,
    iconSize: Dp = 20.dp
) {
    Box(
        modifier = modifier
            .size(boxSize)
            .clip(VaultDesignTokens.PillShape)
            .background(VaultDesignTokens.iconWellColor()),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(iconSize)
        )
    }
}

@Composable
internal fun SecondsPill(seconds: Int, urgent: Boolean) {
    Surface(
        color = if (urgent) MaterialTheme.colorScheme.errorContainer else VaultDesignTokens.iconWellColor(),
        shape = RoundedCornerShape(50),
        border = BorderStroke(
            1.dp,
            if (urgent) {
                MaterialTheme.colorScheme.error.copy(alpha = 0.25f)
            } else {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
            }
        )
    ) {
        Text(
            text = "${seconds}s",
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            color = if (urgent) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

@Composable
internal fun TotpProgressBar(
    progress: Float,
    urgent: Boolean,
    modifier: Modifier = Modifier,
    height: Dp = 5.dp,
    gradient: Boolean = false
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(progress.coerceIn(0f, 1f))
                .clip(RoundedCornerShape(50))
                .then(
                    when {
                        urgent -> Modifier.background(MaterialTheme.colorScheme.error)
                        gradient -> Modifier.background(VaultDesignTokens.PrimaryGradientBrush)
                        else -> Modifier.background(MaterialTheme.colorScheme.primary)
                    }
                )
        )
    }
}

@Composable
private fun CompactPillButton(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Int = 34
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surface,
        border = VaultDesignTokens.cardBorderStroke(),
        modifier = modifier.height(height.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                },
                modifier = Modifier.size(15.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                },
                maxLines = 1
            )
        }
    }
}

@Composable
private fun GradientPillButton(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 44.dp
) {
    Box(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(50))
            .background(VaultDesignTokens.PrimaryGradientBrush)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .alpha(if (enabled) 1f else 0.45f)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(17.dp)
            )
            Text(
                text = text,
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun OutlinePillButton(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Dp = 38.dp
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        border = BorderStroke(1.dp, VaultDesignTokens.cardBorderColor()),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = MaterialTheme.colorScheme.primary,
            containerColor = MaterialTheme.colorScheme.surface,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
        modifier = modifier.height(height)
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
internal fun vaultFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedContainerColor = VaultDesignTokens.softWellColor(),
    unfocusedContainerColor = VaultDesignTokens.softWellColor(),
    disabledContainerColor = VaultDesignTokens.softWellColor(),
    focusedBorderColor = MaterialTheme.colorScheme.primary,
    unfocusedBorderColor = VaultDesignTokens.cardBorderColor(),
    disabledBorderColor = VaultDesignTokens.cardBorderColor(),
    cursorColor = MaterialTheme.colorScheme.primary,
    focusedLabelColor = MaterialTheme.colorScheme.primary,
    unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    focusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant,
    unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant
)

@Composable
private fun TotpImportPreviewDialog(
    parseResult: TotpParseResult,
    planItems: List<com.vaultkeep.core.importer.TotpImportPlanItem>,
    nowMillis: Long,
    attachToMatching: Boolean,
    onAttachToMatchingChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onConfirmImport: (List<ParsedTotpToken>) -> Unit
) {
    var selectedIndices by remember(parseResult) {
        mutableStateOf(
            parseResult.tokens.indices.filter { idx ->
                planItems.getOrNull(idx)?.disposition != TotpImportDisposition.DUPLICATE_SKIP
            }.toSet()
        )
    }

    val previewCodeColor = if (MaterialTheme.colorScheme.background.luminance() < 0.5f) {
        VaultDesignTokens.TotpCodeDark
    } else {
        VaultDesignTokens.TotpCodeLight
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .widthIn(min = 320.dp, max = 580.dp)
                .fillMaxWidth(),
            shape = VaultDesignTokens.CardShape,
            color = MaterialTheme.colorScheme.surface,
            border = VaultDesignTokens.cardBorderStroke(),
            tonalElevation = 2.dp
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("确认导入 ${selectedIndices.size} / ${parseResult.tokens.size} 条 2FA 密钥", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "识别来源：${parseResult.detectedFormat}（可逐条勾选并核对实时动态码与去向）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )

                if (parseResult.warnings.isNotEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                        shape = VaultDesignTokens.InputShape,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.18f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = parseResult.warnings.take(3).joinToString("\n"),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "自动挂接到精确同名同账号密码条目下",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(checked = attachToMatching, onCheckedChange = onAttachToMatchingChange)
                }

                HorizontalDivider(color = VaultDesignTokens.cardBorderColor())

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    parseResult.tokens.forEachIndexed { idx, token ->
                        val plan = planItems.getOrNull(idx)
                        val checked = idx in selectedIndices
                        val snap = TotpEngine.generate(token.config, nowMillis)
                        val planLabel = when (plan?.disposition) {
                            TotpImportDisposition.DUPLICATE_SKIP -> "⚪ 库中已有相同密钥（将跳过）"
                            TotpImportDisposition.ATTACH_TO_EXISTING -> "🔗 挂接到已有账号：${plan.matchedEntryLabel}"
                            else -> if (token.password.isNotEmpty()) "➕ 新建账号（含密码 + 2FA）" else "➕ 新建独立 2FA 条目"
                        }
                        Surface(
                            color = VaultDesignTokens.softWellColor(),
                            shape = VaultDesignTokens.InputShape,
                            border = VaultDesignTokens.cardBorderStroke(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedIndices = if (checked) selectedIndices - idx else selectedIndices + idx
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { want ->
                                        selectedIndices = if (want) selectedIndices + idx else selectedIndices - idx
                                    }
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(token.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (token.accountName.isNotBlank()) {
                                        Text(
                                            token.accountName,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Text(
                                        text = "$planLabel · ${token.config.digits}位",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = snap.formatted(),
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 18.sp,
                                        color = previewCodeColor
                                    )
                                    Text(
                                        text = "${snap.remainingSeconds}s",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = VaultDesignTokens.cardBorderColor())

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismiss) { Text("取消") }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = {
                            val chosen = parseResult.tokens.filterIndexed { i, _ -> i in selectedIndices }
                            onConfirmImport(chosen)
                        },
                        enabled = selectedIndices.isNotEmpty()
                    ) {
                        Text("确认加密导入 (${selectedIndices.size})")
                    }
                }
            }
        }
    }
}

@Composable
private fun TotpQrCodeDialog(
    title: String,
    config: TotpConfig,
    nowMillis: Long,
    onCopyUri: () -> Unit,
    onCopySecret: () -> Unit,
    onDismiss: () -> Unit
) {
    val uri = remember(config) { config.toOtpAuthUri() }
    val qrMatrix = remember(uri) { runCatching { QrCodeCodec.encodeQrMatrix(uri, size = 240) }.getOrNull() }
    val snap = TotpEngine.generate(config, nowMillis)
    val urgent = snap.remainingSeconds <= 5
    val codeColor = if (urgent) {
        MaterialTheme.colorScheme.error
    } else if (MaterialTheme.colorScheme.background.luminance() < 0.5f) {
        VaultDesignTokens.TotpCodeDark
    } else {
        VaultDesignTokens.TotpCodeLight
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .widthIn(min = 300.dp, max = 420.dp)
                .fillMaxWidth(),
            shape = VaultDesignTokens.CardShape,
            color = MaterialTheme.colorScheme.surface,
            border = VaultDesignTokens.cardBorderStroke(),
            tonalElevation = 2.dp
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(title.ifBlank { "2FA 迁移二维码" }, style = MaterialTheme.typography.titleLarge)
                if (config.accountName.isNotBlank()) {
                    Text(config.accountName, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                if (qrMatrix != null) {
                    Box(
                        modifier = Modifier
                            .size(220.dp)
                            .clip(VaultDesignTokens.InputShape)
                            .background(Color.White)
                            .padding(10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        QrMatrixCanvas(matrix = qrMatrix, modifier = Modifier.fillMaxSize())
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = snap.formatted(),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 22.sp,
                        color = codeColor
                    )
                    SecondsPill(seconds = snap.remainingSeconds, urgent = urgent)
                }

                Text(
                    text = "Base32 密钥：${config.secretBase32}",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onCopySecret,
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(1.dp, VaultDesignTokens.cardBorderColor())
                    ) { Text("复制密钥") }
                    OutlinedButton(
                        onClick = onCopyUri,
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(1.dp, VaultDesignTokens.cardBorderColor())
                    ) { Text("复制 URI") }
                    Button(onClick = onDismiss, shape = RoundedCornerShape(50)) { Text("关闭") }
                }
            }
        }
    }
}

@Composable
internal fun QrMatrixCanvas(matrix: QrMatrix, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val cellW = size.width / matrix.width.toFloat()
        val cellH = size.height / matrix.height.toFloat()
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix[x, y]) {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(x * cellW, y * cellH),
                        size = Size(cellW + 0.5f, cellH + 0.5f)
                    )
                }
            }
        }
    }
}
