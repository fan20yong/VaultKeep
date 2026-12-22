package com.vaultkeep.app

import java.awt.Color
import java.awt.Font
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Dimension
import java.awt.Rectangle
import java.awt.Insets
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.Window
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.awt.event.KeyEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.KeyStroke
import javax.swing.SwingUtilities

class DesktopSystemTrayController(
    private val onRestoreWindow: () -> Unit,
    private val onLockVault: () -> Unit,
    private val onSyncNow: () -> Unit,
    private val onClearClipboard: () -> Unit,
    private val onQuitApp: () -> Unit
) {
    data class TrayUiState(
        val unlocked: Boolean,
        val windowVisible: Boolean,
        val syncAvailable: Boolean
    )

    private var trayIcon: TrayIcon? = null
    private var ownerDialog: JDialog? = null
    private var panel: TrayMenuPanel? = null

    private val unlockedImage = DesktopTrayIconFactory.createVaultBufferedImage(unlocked = true, size = 32)
    private val lockedImage = DesktopTrayIconFactory.createVaultBufferedImage(unlocked = false, size = 32)
    private val cjkMenuFont = resolveCjkMenuFont(12)

    @Volatile
    private var currentState = TrayUiState(unlocked = false, windowVisible = true, syncAvailable = false)

    val isInstalled: Boolean
        get() = trayIcon != null

    fun install(initialState: TrayUiState): Boolean {
        if (!SystemTray.isSupported()) return false
        currentState = initialState
        var installed = false
        val initTask = Runnable {
            runCatching {
                val dialog = JDialog(null as Frame?, false).apply {
                    isUndecorated = true
                    type = Window.Type.UTILITY
                    isAlwaysOnTop = true
                    addWindowFocusListener(object : WindowFocusListener {
                        override fun windowGainedFocus(e: WindowEvent?) = Unit
                        override fun windowLostFocus(e: WindowEvent?) { isVisible = false }
                    })
                    rootPane.registerKeyboardAction({ isVisible = false },
                        KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
                }
                ownerDialog = dialog
                val menu = TrayMenuPanel(cjkMenuFont) { action ->
                    dialog.isVisible = false
                    when (action) {
                        TrayAction.OPEN -> onRestoreWindow()
                        TrayAction.LOCK -> onLockVault()
                        TrayAction.SYNC -> onSyncNow()
                        TrayAction.CLEAR -> onClearClipboard()
                        TrayAction.QUIT -> onQuitApp()
                    }
                }
                panel = menu
                dialog.contentPane = menu
                dialog.pack()
                // Per-pixel transparency gives smooth corners on Windows. Fall back to a shaped window.
                runCatching { dialog.background = Color(0, 0, 0, 0) }.onFailure {
                    runCatching { dialog.shape = RoundRectangle2D.Double(0.0, 0.0,
                        dialog.width.toDouble(), dialog.height.toDouble(), 24.0, 24.0) }
                }

                val icon = TrayIcon(
                    if (initialState.unlocked) unlockedImage else lockedImage,
                    tooltipFor(initialState.unlocked)
                ).apply {
                    isImageAutoSize = true
                    addActionListener { onRestoreWindow() }
                    addMouseListener(object : MouseAdapter() {
                        override fun mouseClicked(e: MouseEvent) {
                            if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 1) {
                                onRestoreWindow()
                            }
                        }

                        override fun mousePressed(e: MouseEvent) {
                            // 仅 macOS/Linux 在 mousePressed 触发 popupTrigger；Windows 在 mouseReleased 触发，避免按下打开松开即关
                            if (e.isPopupTrigger) {
                                showContextMenu(e)
                            }
                        }

                        override fun mouseReleased(e: MouseEvent) {
                            if (e.isPopupTrigger || SwingUtilities.isRightMouseButton(e)) {
                                showContextMenu(e)
                            }
                        }
                    })
                }

                SystemTray.getSystemTray().add(icon)
                trayIcon = icon
                applyStateOnEdt(initialState)
                installed = true
            }
        }
        if (SwingUtilities.isEventDispatchThread()) {
            initTask.run()
        } else {
            runCatching { SwingUtilities.invokeAndWait(initTask) }
        }
        return installed
    }

    fun updateState(state: TrayUiState) {
        currentState = state
        SwingUtilities.invokeLater { applyStateOnEdt(state) }
    }

    fun showNotification(title: String, message: String) {
        SwingUtilities.invokeLater {
            runCatching {
                trayIcon?.displayMessage(title, message, TrayIcon.MessageType.INFO)
            }
        }
    }

    fun dispose() {
        val cleanup = Runnable {
            runCatching {
                ownerDialog?.isVisible = false
                trayIcon?.let { SystemTray.getSystemTray().remove(it) }
                trayIcon = null
                ownerDialog?.dispose()
                ownerDialog = null
                panel = null
            }
        }
        if (SwingUtilities.isEventDispatchThread()) {
            cleanup.run()
        } else {
            SwingUtilities.invokeLater(cleanup)
        }
    }

    private fun applyStateOnEdt(state: TrayUiState) {
        trayIcon?.let { icon ->
            icon.image = if (state.unlocked) unlockedImage else lockedImage
            icon.toolTip = tooltipFor(state.unlocked)
        }
        panel?.update(state)
    }

    private fun showContextMenu(e: MouseEvent) {
        val owner = ownerDialog ?: return
        applyStateOnEdt(currentState)
        // AWT tray events can supply physical pixels on Windows. MouseInfo and
        // Window.setLocation both use the display's logical coordinates.
        val pointer = runCatching { MouseInfo.getPointerInfo() }.getOrNull()
        val clickPoint = pointer?.location ?: e.locationOnScreen
        val ge = GraphicsEnvironment.getLocalGraphicsEnvironment()
        val device = pointer?.device ?: ge.screenDevices.firstOrNull {
            it.defaultConfiguration.bounds.contains(clickPoint)
        } ?: ge.defaultScreenDevice
        val gc = device.defaultConfiguration
        owner.location = trayMenuLocation(clickPoint, owner.size, gc.bounds, Toolkit.getDefaultToolkit().getScreenInsets(gc))
        owner.isVisible = true
        owner.toFront()
        owner.requestFocus()
        panel?.getComponent(0)?.requestFocusInWindow()
    }

    private fun tooltipFor(unlocked: Boolean): String = if (unlocked) {
        "VaultKeep 密匣（已解锁 · 点击打开主窗口）"
    } else {
        "VaultKeep 密匣（已锁定 · 点击打开解锁）"
    }

    private fun resolveCjkMenuFont(sizePx: Int): Font {
        val preferredFamilies = listOf(
            "Microsoft YaHei UI",
            "Microsoft YaHei",
            "PingFang SC",
            "Noto Sans CJK SC",
            "Source Han Sans CN",
            "SimHei",
            "SimSun",
            Font.SANS_SERIF
        )
        val available = runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
        }.getOrDefault(emptySet())

        for (family in preferredFamilies) {
            if (family == Font.SANS_SERIF || family in available) {
                val candidate = Font(family, Font.PLAIN, sizePx)
                if (candidate.canDisplay('密') && candidate.canDisplay('锁') && candidate.canDisplay('退')) {
                    return candidate
                }
            }
        }
        return Font(Font.SANS_SERIF, Font.PLAIN, sizePx)
    }
}

internal fun trayMenuLocation(at: Point, size: Dimension, bounds: Rectangle, insets: Insets): Point {
    val left = bounds.x + insets.left + 4
    val top = bounds.y + insets.top + 4
    val right = (bounds.x + bounds.width - insets.right - size.width - 4).coerceAtLeast(left)
    val bottom = (bounds.y + bounds.height - insets.bottom - size.height - 4).coerceAtLeast(top)
    val x = if (at.x + 5 <= right) at.x + 5 else at.x - size.width - 5
    val y = if (at.y - size.height - 5 >= top) at.y - size.height - 5 else at.y + 5
    return Point(x.coerceIn(left, right), y.coerceIn(top, bottom))
}
