package com.vaultkeep.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.vaultkeep.app.platform.DesktopPlatformBridge
import com.vaultkeep.app.state.MainTab
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.state.VaultFilter
import com.vaultkeep.app.ui.DesktopTitleBar
import com.vaultkeep.app.ui.VaultWindowHeader
import com.vaultkeep.app.ui.VaultKeepApp
import com.vaultkeep.core.model.SyncMode
import kotlinx.coroutines.delay
import java.awt.Dimension
import java.awt.Frame
import java.awt.SystemTray
import java.awt.Window as AwtWindow
import javax.swing.SwingUtilities
import javax.swing.UIManager

fun main() {
    runCatching {
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
    }
    application {
        val bridge = remember { DesktopPlatformBridge() }
        val controller = remember(bridge) { VaultAppController(bridge) }
        val geometry = remember(bridge) { DesktopWindowBounds(bridge.defaultAppDataDir()) }
        val initial = remember(geometry) { geometry.load() }
        val windowState = rememberWindowState(
            size = DpSize(initial.width.dp, initial.height.dp),
            position = WindowPosition(initial.x.dp, initial.y.dp)
        )
        val traySupported = remember { SystemTray.isSupported() }
        val unlockedIcon = remember { DesktopTrayIconFactory.createVaultIconPainter(unlocked = true) }
        val lockedIcon = remember { DesktopTrayIconFactory.createVaultIconPainter(unlocked = false) }
        val currentIcon = if (controller.isUnlocked) unlockedIcon else lockedIcon

        var isWindowVisible by remember { mutableStateOf(true) }
        var awtWindowRef by remember { mutableStateOf<AwtWindow?>(null) }
        var lockEpoch by remember { mutableStateOf(0L) }

        // 在应用根协程持续巡检空闲自动锁定，确保窗口隐藏到系统托盘期间依然按策略自动上锁
        LaunchedEffect(controller.isUnlocked, controller.preferences.autoLockSeconds) {
            while (controller.isUnlocked && controller.preferences.autoLockSeconds > 0) {
                delay(5_000L)
                controller.checkAutoLockTimeout()
            }
        }

        fun restoreMainWindow() {
            // 先检查单调时钟自动锁定超时，避免从托盘恢复瞬间闪现已过期的明文界面
            controller.checkAutoLockTimeout()
            isWindowVisible = true
            windowState.isMinimized = false
            awtWindowRef?.let { w ->
                SwingUtilities.invokeLater {
                    w.isVisible = true
                    if (w is Frame) {
                        w.extendedState = w.extendedState and Frame.ICONIFIED.inv()
                    }
                    w.toFront()
                    w.requestFocus()
                }
            }
        }

        fun quitApplicationCleanly(trayCtrl: DesktopSystemTrayController?) {
            trayCtrl?.dispose()
            if (controller.isUnlocked) {
                controller.lockVault()
            }
            bridge.clearClipboardNow()
            exitApplication()
        }

        val syncAvailable = controller.preferences.syncConfig.syncEnabled &&
            controller.preferences.syncConfig.mode != SyncMode.LOCAL_ONLY

        val trayController = remember(traySupported) {
            if (!traySupported) {
                null
            } else {
                var holder: DesktopSystemTrayController? = null
                holder = DesktopSystemTrayController(
                    onRestoreWindow = {
                        SwingUtilities.invokeLater { restoreMainWindow() }
                    },
                    onLockVault = {
                        SwingUtilities.invokeLater {
                            if (controller.isUnlocked) {
                                controller.lockVault("已通过系统托盘一键锁定")
                                holder?.showNotification(
                                    title = "VaultKeep 密匣已安全锁定",
                                    message = "内存密钥、浏览器桥接与剪贴板密码均已清空。"
                                )
                            }
                        }
                    },
                    onSyncNow = {
                        SwingUtilities.invokeLater {
                            if (controller.isUnlocked) {
                                controller.syncNow()
                            }
                        }
                    },
                    onClearClipboard = {
                        bridge.clearClipboardNow()
                    },
                    onQuitApp = {
                        SwingUtilities.invokeLater { quitApplicationCleanly(holder) }
                    }
                )
                holder
            }
        }

        val shortcutShow = controller.preferences.shortcutShowWindow
        val shortcutSearch = controller.preferences.shortcutQuickSearch
        val shortcutLock = controller.preferences.shortcutLockVault

        DisposableEffect(controller, shortcutShow, shortcutSearch, shortcutLock) {
            val events = WindowsVaultEvents(
                onAction = { action ->
                    when (action) {
                        VaultDesktopAction.SHOW -> restoreMainWindow()
                        VaultDesktopAction.SEARCH -> {
                            restoreMainWindow()
                            if (controller.isUnlocked) {
                                controller.recordUserActivity()
                                controller.activeTab = MainTab.VAULT
                                controller.activeFilter = VaultFilter.ALL
                                controller.selectedGroupUuid = null
                                controller.searchQuery = ""
                                controller.searchFocusRequested = true
                            }
                        }
                        else -> {
                            // Even during decryption, invalidate in-flight callbacks and
                            // dispose remembered form state, including the unlock password.
                            val reason = when (action) {
                                VaultDesktopAction.LOCK -> "已通过快捷键锁定密码库"
                                VaultDesktopAction.SESSION_LOCK -> "Windows 会话已锁定或断开，密码库已锁定"
                                else -> "Windows 进入睡眠或恢复，密码库已锁定"
                            }
                            controller.lockVault(reason)
                            lockEpoch++
                        }
                    }
                },
                onWarning = controller::showMessage,
                shortcutShow = shortcutShow,
                shortcutSearch = shortcutSearch,
                shortcutLock = shortcutLock
            )
            events.start()
            onDispose { events.close() }
        }

        DisposableEffect(trayController) {
            trayController?.install(
                DesktopSystemTrayController.TrayUiState(
                    unlocked = controller.isUnlocked,
                    windowVisible = isWindowVisible,
                    syncAvailable = syncAvailable
                )
            )
            onDispose {
                trayController?.dispose()
            }
        }

        LaunchedEffect(controller.isUnlocked, isWindowVisible, syncAvailable) {
            trayController?.updateState(
                DesktopSystemTrayController.TrayUiState(
                    unlocked = controller.isUnlocked,
                    windowVisible = isWindowVisible,
                    syncAvailable = syncAvailable
                )
            )
        }

        val integratedHeader = remember { System.getProperty("os.name").startsWith("Windows", true) }
        val requestClose: () -> Unit = {
            if (controller.preferences.minimizeToTrayOnClose && trayController?.isInstalled == true) {
                isWindowVisible = false
            } else {
                quitApplicationCleanly(trayController)
            }
        }
        Window(
            visible = isWindowVisible,
            icon = currentIcon,
            undecorated = integratedHeader,
            onCloseRequest = requestClose,
            state = windowState,
            title = "VaultKeep 密匣"
        ) {
            SideEffect {
                awtWindowRef = window
            }
            DisposableEffect(window) {
                window.minimumSize = Dimension(DesktopWindowBounds.MIN_WIDTH, DesktopWindowBounds.MIN_HEIGHT)
                val boundsListener = geometry.observe(window)
                val chromeListener = if (integratedHeader) {
                    WindowsWindowChrome.attach(window) {
                        windowState.placement == androidx.compose.ui.window.WindowPlacement.Maximized
                    }
                } else null
                onDispose {
                    chromeListener?.close()
                    boundsListener.close()
                }
            }
            LaunchedEffect(window, windowState.placement, isWindowVisible) {
                if (integratedHeader && isWindowVisible) {
                    WindowsWindowChrome.applyRoundedCorners(
                        window,
                        windowState.placement == androidx.compose.ui.window.WindowPlacement.Maximized
                    )
                }
            }
            val header: (@Composable (VaultWindowHeader?) -> Unit)? = if (integratedHeader) {
                { info -> DesktopTitleBar(info, windowState, requestClose) }
            } else null
            key(lockEpoch) {
                VaultKeepApp(
                    platformBridge = bridge,
                    externalController = controller,
                    desktopHeader = header
                )
            }
        }
    }
}
