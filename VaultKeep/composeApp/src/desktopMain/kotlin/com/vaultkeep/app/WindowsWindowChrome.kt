package com.vaultkeep.app

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.Frame
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.SwingUtilities

/**
 * 为 Windows 无边框桌面窗口启用原生 DWM 圆角（Windows 11 抗锯齿圆角 + 阴影）；
 * 最大化时自动切换为直角以严丝合缝贴合屏幕边缘；Windows 10 等旧版自动降级为 AWT 圆角裁剪。
 */
internal object WindowsWindowChrome {
    private const val DWMWA_WINDOW_CORNER_PREFERENCE = 33
    private const val DWMWCP_DONOTROUND = 1
    private const val DWMWCP_ROUND = 2
    private const val FALLBACK_CORNER_ARC = 20.0

    private interface DwmApi : StdCallLibrary {
        fun DwmSetWindowAttribute(
            hwnd: HWND,
            dwAttribute: Int,
            pvAttribute: Pointer,
            cbAttribute: Int
        ): Int

        companion object {
            val INSTANCE: DwmApi? = runCatching {
                Native.load("dwmapi", DwmApi::class.java)
            }.getOrNull()
        }
    }

    fun applyRoundedCorners(window: Window, maximized: Boolean) {
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return
        val runApply = {
            if (window.isDisplayable) {
                val hwndPtr = runCatching { Native.getComponentPointer(window) }.getOrNull()
                var dwmApplied = false
                if (hwndPtr != null && DwmApi.INSTANCE != null) {
                    val pref = IntByReference(if (maximized) DWMWCP_DONOTROUND else DWMWCP_ROUND)
                    val hr = runCatching {
                        DwmApi.INSTANCE.DwmSetWindowAttribute(
                            HWND(hwndPtr),
                            DWMWA_WINDOW_CORNER_PREFERENCE,
                            pref.pointer,
                            4
                        )
                    }.getOrDefault(-1)
                    dwmApplied = (hr == 0)
                }
                if (!dwmApplied) {
                    runCatching {
                        window.shape = if (maximized || window.width <= 0 || window.height <= 0) {
                            null
                        } else {
                            RoundRectangle2D.Double(
                                0.0,
                                0.0,
                                window.width.toDouble(),
                                window.height.toDouble(),
                                FALLBACK_CORNER_ARC,
                                FALLBACK_CORNER_ARC
                            )
                        }
                    }
                }
            }
        }
        if (SwingUtilities.isEventDispatchThread()) runApply() else SwingUtilities.invokeLater(runApply)
    }

    fun attach(window: Window, isMaximized: () -> Boolean): AutoCloseable {
        val compListener = object : ComponentAdapter() {
            override fun componentShown(e: ComponentEvent?) = applyRoundedCorners(window, isMaximized())
            override fun componentResized(e: ComponentEvent?) = applyRoundedCorners(window, isMaximized())
        }
        val stateListener = object : WindowAdapter() {
            override fun windowOpened(e: WindowEvent?) = applyRoundedCorners(window, isMaximized())
            override fun windowStateChanged(e: WindowEvent?) {
                val frameMax = (window as? Frame)?.let { (it.extendedState and Frame.MAXIMIZED_BOTH) == Frame.MAXIMIZED_BOTH } ?: false
                applyRoundedCorners(window, frameMax || isMaximized())
            }
        }
        window.addComponentListener(compListener)
        window.addWindowListener(stateListener)
        window.addWindowStateListener(stateListener)
        applyRoundedCorners(window, isMaximized())
        return AutoCloseable {
            window.removeComponentListener(compListener)
            window.removeWindowListener(stateListener)
            window.removeWindowStateListener(stateListener)
        }
    }
}
