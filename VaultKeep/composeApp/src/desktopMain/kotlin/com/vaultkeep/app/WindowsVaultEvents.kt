package com.vaultkeep.app

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.LRESULT
import com.sun.jna.platform.win32.WinDef.WPARAM
import com.sun.jna.platform.win32.WinUser
import com.sun.jna.platform.win32.Wtsapi32
import java.lang.ref.Reference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

internal enum class VaultDesktopAction(val key: Char? = null) {
    SHOW('V'), SEARCH('F'), LOCK('L'), SESSION_LOCK, SUSPEND
}

/** A hidden top-level window continues receiving broadcasts when Compose is in the tray.
 * HWND_MESSAGE windows would miss the power broadcasts. All Win32 resources belong to
 * this one thread, never subclass the AWT peer or call Compose from a native callback. */
internal class WindowsVaultEvents(
    private val onAction: (VaultDesktopAction) -> Unit,
    private val onWarning: (String) -> Unit,
    private val shortcutShow: String = com.vaultkeep.app.state.DesktopShortcutSpec.DEFAULT_SHOW,
    private val shortcutSearch: String = com.vaultkeep.app.state.DesktopShortcutSpec.DEFAULT_SEARCH,
    private val shortcutLock: String = com.vaultkeep.app.state.DesktopShortcutSpec.DEFAULT_LOCK
) : AutoCloseable {
    @Volatile private var closed = false
    @Volatile private var handle: HWND? = null

    fun start() {
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return
        thread(name = "VaultKeep-Win32", isDaemon = true) {
            runCatching { listen() }.onFailure {
                warn("Windows 系统事件监听未启动，锁屏自动锁定和全局快捷键不可用")
            }
        }
    }

    private fun warn(message: String) {
        SwingUtilities.invokeLater { if (!closed) onWarning(message) }
    }

    private fun dispatch(action: VaultDesktopAction, suspending: Boolean) {
        // Windows may freeze threads as soon as the suspend callback returns. Give
        // the EDT time to invalidate the session. Also lock on resume as a fallback.
        val done = if (suspending) CountDownLatch(1) else null
        SwingUtilities.invokeLater {
            try {
                if (!closed) onAction(action)
            } finally {
                done?.countDown()
            }
        }
        done?.await(1200, TimeUnit.MILLISECONDS)
    }

    private fun listen() {
        val user = User32.INSTANCE
        val instance = Kernel32.INSTANCE.GetModuleHandle(null)
        val className = "VaultKeepEvents-${System.nanoTime()}"
        val procedure = WinUser.WindowProc { hwnd, msg, wParam, lParam ->
            val code = wParam.toInt()
            val action = actionFor(msg, code)
            when {
                action != null -> {
                    dispatch(action, msg == WinUser.WM_POWERBROADCAST && code == PBT_APMSUSPEND)
                    LRESULT(if (msg == WinUser.WM_POWERBROADCAST) 1L else 0L)
                }
                // Ignore unrelated WM_CLOSE broadcasts. Only the owner ends this loop.
                msg == WinUser.WM_CLOSE -> {
                    if (closed) user.PostQuitMessage(0)
                    LRESULT(0)
                }
                else -> user.DefWindowProc(hwnd, msg, wParam, lParam)
            }
        }
        val wc = WinUser.WNDCLASSEX().apply {
            cbSize = size()
            hInstance = instance
            lpszClassName = className
            lpfnWndProc = procedure
        }
        check(user.RegisterClassEx(wc).toInt() != 0)
        try {
            val hwnd = checkNotNull(user.CreateWindowEx(
                0, className, "", 0, 0, 0, 0, 0, null, null, instance, null
            ))
            handle = hwnd
            val registered = mutableListOf<Int>()
            var watching = false
            try {
                watching = runCatching {
                    Wtsapi32.INSTANCE.WTSRegisterSessionNotification(hwnd, Wtsapi32.NOTIFY_FOR_THIS_SESSION)
                }.getOrDefault(false)
                val warnings = mutableListOf<String>()
                if (!watching) warnings += "无法监听 Windows 锁屏，请手动锁库"
                val shortcutByAction = mapOf(
                    VaultDesktopAction.SHOW to shortcutShow,
                    VaultDesktopAction.SEARCH to shortcutSearch,
                    VaultDesktopAction.LOCK to shortcutLock
                )
                for (action in VaultDesktopAction.entries) {
                    val hotkeyId = action.key?.code ?: continue
                    val raw = shortcutByAction[action].orEmpty().trim()
                    if (raw.isEmpty()) continue
                    val parsed = com.vaultkeep.app.state.DesktopShortcutSpec.parse(raw)
                    if (parsed == null) {
                        warnings += "快捷键「$raw」格式无效，已跳过注册"
                        continue
                    }
                    val mods = parsed.win32Modifiers or MOD_NOREPEAT
                    if (user.RegisterHotKey(hwnd, hotkeyId, mods, parsed.vkCode)) registered += hotkeyId
                    else warnings += "${parsed.displayText} 注册失败，可能已被其他程序占用"
                }
                if (warnings.isNotEmpty()) warn(warnings.joinToString("，"))
                val message = WinUser.MSG()
                while (!closed) {
                    val result = user.GetMessage(message, null, 0, 0)
                    check(result >= 0)
                    if (result == 0) break
                    user.TranslateMessage(message)
                    user.DispatchMessage(message)
                }
            } finally {
                handle = null
                registered.forEach { user.UnregisterHotKey(hwnd.pointer, it) }
                if (watching) Wtsapi32.INSTANCE.WTSUnRegisterSessionNotification(hwnd)
                user.DestroyWindow(hwnd)
            }
        } finally {
            user.UnregisterClass(className, instance)
            Reference.reachabilityFence(procedure)
        }
    }

    override fun close() {
        closed = true
        handle?.let { User32.INSTANCE.PostMessage(it, WinUser.WM_CLOSE, WPARAM(0), LPARAM(0)) }
    }

    companion object {
        private const val WM_WTSSESSION_CHANGE = 0x02B1
        private const val PBT_APMSUSPEND = 4
        private const val PBT_APMRESUMESUSPEND = 7
        private const val PBT_APMRESUMEAUTOMATIC = 18
        private const val MOD_NOREPEAT = 0x4000

        internal fun actionFor(message: Int, code: Int): VaultDesktopAction? = when (message) {
            WinUser.WM_HOTKEY -> VaultDesktopAction.entries.firstOrNull { it.key?.code == code }
            WM_WTSSESSION_CHANGE -> when (code) {
                Wtsapi32.WTS_SESSION_LOCK, Wtsapi32.WTS_CONSOLE_DISCONNECT,
                Wtsapi32.WTS_REMOTE_DISCONNECT, Wtsapi32.WTS_SESSION_LOGOFF -> VaultDesktopAction.SESSION_LOCK
                else -> null
            }
            WinUser.WM_POWERBROADCAST -> when (code) {
                PBT_APMSUSPEND, PBT_APMRESUMESUSPEND, PBT_APMRESUMEAUTOMATIC -> VaultDesktopAction.SUSPEND
                else -> null
            }
            else -> null
        }
    }
}
