package com.vaultkeep.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultkeep.app.state.DesktopShortcutSpec
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.theme.VaultDesignTokens

@Composable
internal fun PreferenceRecoveryScreen(controller: VaultAppController) {
    var confirm by remember { mutableStateOf(false) }
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.padding(20.dp), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("恢复本机设置", style = MaterialTheme.typography.headlineSmall)
                Text(controller.preferenceProblem.orEmpty(), color = MaterialTheme.colorScheme.error)
                Text("已暂停写入。恢复配置只影响本机设置和档案列表，密码库与密钥文件会保留。")
                val count = controller.preferenceBackupCount
                Button(onClick = { controller.recoverPreferences(false) }, enabled = count > 0) {
                    Text(if (count > 0) "从 $count 份备份中恢复最近可用的配置" else "暂无配置备份")
                }
                OutlinedButton(onClick = { controller.recoverPreferences() }) { Text("重新读取原配置") }
                TextButton(onClick = { confirm = true }) { Text("保留原件并重新设置") }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("重新初始化本机设置？") },
        text = { Text("原配置会保存在 preferences-history 文件夹中。需要重新选择已有密码库和密钥文件，并配置同步及浏览器配对。") },
        confirmButton = { Button(onClick = { confirm = false; controller.recoverPreferences(true) }) { Text("保留原件并重建") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } }
    )
}

@Composable
internal fun DesktopUpdatePanel(controller: VaultAppController) {
    var showUpdateDialog by remember { mutableStateOf(false) }
    var showShortcutDialog by remember { mutableStateOf(false) }
    var hash by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    val showText = DesktopShortcutSpec.displayOrDisabled(controller.preferences.shortcutShowWindow)
    val searchText = DesktopShortcutSpec.displayOrDisabled(controller.preferences.shortcutQuickSearch)
    val lockText = DesktopShortcutSpec.displayOrDisabled(controller.preferences.shortcutLockVault)

    AdaptiveSingleRow(
        breakWidth = 520.dp,
        leading = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "全局快捷键：$showText 唤起 · $searchText 搜索 · $lockText 锁库",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "Windows 锁屏或休眠时自动锁库。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        trailing = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PageAction(onClick = { showShortcutDialog = true }) {
                    Icon(Icons.Default.Keyboard, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("自定义快捷键")
                }
                PageAction(onClick = { showUpdateDialog = true; message = ""; hash = "" }) {
                    Icon(Icons.Default.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("导入离线更新")
                }
            }
        }
    )

    if (showShortcutDialog) {
        DesktopShortcutsDialog(
            initialShow = controller.preferences.shortcutShowWindow,
            initialSearch = controller.preferences.shortcutQuickSearch,
            initialLock = controller.preferences.shortcutLockVault,
            onSave = { s, f, l ->
                if (controller.updateDesktopShortcuts(s, f, l)) {
                    showShortcutDialog = false
                }
            },
            onDismiss = { showShortcutDialog = false }
        )
    }

    if (showUpdateDialog) AlertDialog(
        onDismissRequest = { if (!progress) showUpdateDialog = false },
        shape = VaultDesignTokens.CardShape,
        title = { Text("导入 Windows 新版本") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("请从可信渠道独立核实新版 ZIP 的 SHA-256。校验通过后将解压到独立文件夹，保留当前版本。")
                CompactInputField(
                    value = hash,
                    onValueChange = { hash = it.trim() },
                    enabled = !progress,
                    label = "64 位 SHA-256",
                    placeholder = "粘贴官方发布包 SHA-256 摘要",
                    singleLine = false,
                    minHeight = 52.dp
                )
                if (progress) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            PageAction(
                primary = true,
                enabled = !progress && hash.matches(Regex("[a-fA-F0-9]{64}")),
                onClick = {
                    progress = true
                    message = ""
                    controller.platformBridge.importOfflineUpdate(hash) { message = it; progress = false }
                }
            ) { Text("选择 ZIP 和目标目录") }
        },
        dismissButton = { TextButton(enabled = !progress, onClick = { showUpdateDialog = false }) { Text("关闭") } }
    )
}

@Composable
private fun DesktopShortcutsDialog(
    initialShow: String,
    initialSearch: String,
    initialLock: String,
    onSave: (show: String, search: String, lock: String) -> Unit,
    onDismiss: () -> Unit
) {
    var showVal by remember { mutableStateOf(initialShow) }
    var searchVal by remember { mutableStateOf(initialSearch) }
    var lockVal by remember { mutableStateOf(initialLock) }
    // 0 = show, 1 = search, 2 = lock, null = none
    var recordingIndex by remember { mutableStateOf<Int?>(null) }
    val captureFocus = remember { FocusRequester() }

    LaunchedEffect(recordingIndex) {
        if (recordingIndex != null) {
            runCatching { captureFocus.requestFocus() }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = VaultDesignTokens.CardShape,
        title = { Text("自定义 Windows 全局快捷键") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(captureFocus)
                    .focusable()
                    .onPreviewKeyEvent { ev ->
                        val slot = recordingIndex ?: return@onPreviewKeyEvent false
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        if (ev.key == Key.Escape) {
                            recordingIndex = null
                            return@onPreviewKeyEvent true
                        }
                        val captured = captureShortcutFromKeyEvent(ev)
                        if (captured != null) {
                            when (slot) {
                                0 -> showVal = captured
                                1 -> searchVal = captured
                                2 -> lockVal = captured
                            }
                            recordingIndex = null
                            true
                        } else false
                    },
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "点击任意项右侧「按键录入」后直接按下组合键（需含 Ctrl / Alt / Shift 等修饰键 + 字母/数字/F1~F12），或手动输入；清空即为关闭该快捷键，保存后立即生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                ShortcutEditorRow(
                    title = "唤起主窗口",
                    value = showVal,
                    recording = recordingIndex == 0,
                    onValueChange = { showVal = it },
                    onStartRecord = { recordingIndex = if (recordingIndex == 0) null else 0 },
                    onClear = { showVal = ""; if (recordingIndex == 0) recordingIndex = null }
                )
                ShortcutEditorRow(
                    title = "快速搜索密码",
                    value = searchVal,
                    recording = recordingIndex == 1,
                    onValueChange = { searchVal = it },
                    onStartRecord = { recordingIndex = if (recordingIndex == 1) null else 1 },
                    onClear = { searchVal = ""; if (recordingIndex == 1) recordingIndex = null }
                )
                ShortcutEditorRow(
                    title = "一键锁定密码库",
                    value = lockVal,
                    recording = recordingIndex == 2,
                    onValueChange = { lockVal = it },
                    onStartRecord = { recordingIndex = if (recordingIndex == 2) null else 2 },
                    onClear = { lockVal = ""; if (recordingIndex == 2) recordingIndex = null }
                )

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                    TextButton(
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        onClick = {
                            recordingIndex = null
                            showVal = DesktopShortcutSpec.DEFAULT_SHOW
                            searchVal = DesktopShortcutSpec.DEFAULT_SEARCH
                            lockVal = DesktopShortcutSpec.DEFAULT_LOCK
                        }
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("恢复默认 (Ctrl+Alt+V / F / L)", fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            PageAction(primary = true, onClick = { onSave(showVal, searchVal, lockVal) }) {
                Text("保存并生效")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun ShortcutEditorRow(
    title: String,
    value: String,
    recording: Boolean,
    onValueChange: (String) -> Unit,
    onStartRecord: () -> Unit,
    onClear: () -> Unit
) {
    Surface(
        color = if (recording) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        else VaultDesignTokens.softWellColor(),
        shape = VaultDesignTokens.InputShape,
        border = if (recording) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        else VaultDesignTokens.cardBorderStroke(),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (recording) {
                    Text(
                        "请按下组合键（Esc 取消）...",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CompactInputField(
                    value = value,
                    onValueChange = onValueChange,
                    placeholder = "已关闭（如 Ctrl+Alt+V）",
                    minHeight = 34.dp,
                    modifier = Modifier.weight(1f),
                    trailingIcon = if (value.isNotEmpty()) {
                        {
                            IconButton(onClick = onClear, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.Close, contentDescription = "关闭此快捷键", modifier = Modifier.size(15.dp))
                            }
                        }
                    } else null
                )
                PageAction(
                    primary = recording,
                    onClick = onStartRecord,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(34.dp)
                ) {
                    Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (recording) "取消录入" else "按键录入", fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

private fun captureShortcutFromKeyEvent(ev: KeyEvent): String? {
    val keyName = keyLabelFor(ev.key) ?: return null
    val parts = buildList {
        if (ev.isCtrlPressed) add("Ctrl")
        if (ev.isAltPressed) add("Alt")
        if (ev.isShiftPressed) add("Shift")
        if (ev.isMetaPressed) add("Win")
    }
    if (parts.isEmpty()) return null
    val raw = (parts + keyName).joinToString("+")
    return DesktopShortcutSpec.parse(raw)?.displayText
}

private fun keyLabelFor(key: Key): String? = when (key) {
    Key.A -> "A"; Key.B -> "B"; Key.C -> "C"; Key.D -> "D"; Key.E -> "E"; Key.F -> "F"
    Key.G -> "G"; Key.H -> "H"; Key.I -> "I"; Key.J -> "J"; Key.K -> "K"; Key.L -> "L"
    Key.M -> "M"; Key.N -> "N"; Key.O -> "O"; Key.P -> "P"; Key.Q -> "Q"; Key.R -> "R"
    Key.S -> "S"; Key.T -> "T"; Key.U -> "U"; Key.V -> "V"; Key.W -> "W"; Key.X -> "X"
    Key.Y -> "Y"; Key.Z -> "Z"
    Key.Zero -> "0"; Key.One -> "1"; Key.Two -> "2"; Key.Three -> "3"; Key.Four -> "4"
    Key.Five -> "5"; Key.Six -> "6"; Key.Seven -> "7"; Key.Eight -> "8"; Key.Nine -> "9"
    Key.F1 -> "F1"; Key.F2 -> "F2"; Key.F3 -> "F3"; Key.F4 -> "F4"; Key.F5 -> "F5"; Key.F6 -> "F6"
    Key.F7 -> "F7"; Key.F8 -> "F8"; Key.F9 -> "F9"; Key.F10 -> "F10"; Key.F11 -> "F11"; Key.F12 -> "F12"
    Key.Spacebar -> "SPACE"
    else -> null
}
