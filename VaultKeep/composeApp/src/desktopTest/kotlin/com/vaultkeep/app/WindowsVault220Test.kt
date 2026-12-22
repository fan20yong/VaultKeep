package com.vaultkeep.app

import com.vaultkeep.app.state.VaultSearch
import com.vaultkeep.core.model.VaultEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.Rectangle
import java.io.File

class WindowsVault220Test {
    @Test
    fun lockOnSessionDisconnectAndSuspendButIgnoreBatteryAndUnlockEvents() {
        listOf(2, 4, 6, 7).forEach {
            assertEquals(VaultDesktopAction.SESSION_LOCK, WindowsVaultEvents.actionFor(0x02B1, it))
        }
        listOf(4, 7, 18).forEach {
            assertEquals(VaultDesktopAction.SUSPEND, WindowsVaultEvents.actionFor(0x0218, it))
        }
        assertNull(WindowsVaultEvents.actionFor(0x02B1, 8))
        assertNull(WindowsVaultEvents.actionFor(0x0218, 10))
    }

    @Test
    fun globalShortcutsAreDistinct() {
        assertEquals(VaultDesktopAction.SHOW, WindowsVaultEvents.actionFor(0x0312, 'V'.code))
        assertEquals(VaultDesktopAction.SEARCH, WindowsVaultEvents.actionFor(0x0312, 'F'.code))
        assertEquals(VaultDesktopAction.LOCK, WindowsVaultEvents.actionFor(0x0312, 'L'.code))
        assertNull(WindowsVaultEvents.actionFor(0x0312, 'X'.code))
    }

    @Test
    fun customDesktopShortcutSpecParsesAndRejectsInvalidBindings() {
        val parsed = com.vaultkeep.app.state.DesktopShortcutSpec.parse("ctrl + shift + k")
        assertEquals("Ctrl+Shift+K", parsed?.displayText)
        assertEquals(0x0002 or 0x0004, parsed?.win32Modifiers)
        assertEquals('K'.code, parsed?.vkCode)

        val fKey = com.vaultkeep.app.state.DesktopShortcutSpec.parse("Alt+F9")
        assertEquals("Alt+F9", fKey?.displayText)
        assertEquals(0x0001, fKey?.win32Modifiers)
        assertEquals(0x78, fKey?.vkCode)

        // 单键或无主键必须拒绝
        assertNull(com.vaultkeep.app.state.DesktopShortcutSpec.parse("V"))
        assertNull(com.vaultkeep.app.state.DesktopShortcutSpec.parse("Ctrl+Alt"))
        assertNull(com.vaultkeep.app.state.DesktopShortcutSpec.parse(""))
        assertEquals("已关闭", com.vaultkeep.app.state.DesktopShortcutSpec.displayOrDisabled(""))
    }

    @Test
    fun roundTripWindowBoundsAndHandleDisplayChanges(@TempDir dir: File) {
        val store = DesktopWindowBounds(dir)
        val bounds = Rectangle(-1100, 90, 850, 680)
        val primary = Rectangle(0, 0, 1600, 900)
        val secondary = Rectangle(-1280, 0, 1280, 900)
        assertNull(store.read())
        store.save(bounds)
        assertEquals(bounds, store.read())
        assertEquals(bounds, DesktopWindowBounds.fit(store.read(), listOf(primary, secondary)))
        assertEquals(Rectangle(375, 110, 850, 680), DesktopWindowBounds.fit(store.read(), listOf(primary)))
        assertEquals(primary, DesktopWindowBounds.fit(Rectangle(50, 50, 2222, 1111), listOf(primary)))
        File(dir, "window.properties").writeText("width=broken")
        assertNull(store.read())
    }

    @Test
    fun fullPinyinAndInitialsSupportCommonPolyphonesAndMixedScripts() {
        val entry = VaultEntry(groupUuid = "group", title = "中国银行（重庆）",
            username = "张三", tags = listOf("微信支付", "网易云音乐"))
        for (query in listOf("zhongguoyinhang", "CHONGQING", "zhangsan", "weixinzhifu",
            "yinhang zhangsan", "wangyiyunyinyue", "zhong guo yin hang", "wyyYY")) {
            assertTrue(VaultSearch(query).matches(entry), query)
        }
        assertTrue(VaultSearch("qqyouxiang").matches(entry.copy(title = "QQ 邮箱")))
        assertTrue(VaultSearch("changsha").matches(entry.copy(title = "长沙政务")))
        assertTrue(VaultSearch("zhifubao").matches(entry.copy(title = "支付宝")))
    }

    @Test
    fun searchSupportsInitialsMixedTermsAndGapsWithoutSearchingSecrets() {
        val entry = VaultEntry(
            groupUuid = "group", title = "中国银行（重庆）", username = "alice",
            url = "https://example.test", notes = "office", tags = listOf("微信", "支付宝"),
            password = "hidden-secret", customFields = mapOf("otp" to "hidden-seed")
        )
        for (query in listOf("ZGYH", "zgyhcq", "中银", "微信", "wx", "zfb ALICE", "zgyh wx", "OFFICE", "example")) {
            assertTrue(VaultSearch(query).matches(entry), query)
        }
        assertTrue(VaultSearch("gthb").matches(entry.copy(title = "GitHub")))
        assertTrue(VaultSearch("blbl").matches(entry.copy(title = "哔哩哔哩")))
        assertFalse(VaultSearch("hidden-secret").matches(entry))
        assertFalse(VaultSearch("hidden-seed").matches(entry))
        assertFalse(VaultSearch("wx absent").matches(entry))
    }
}
