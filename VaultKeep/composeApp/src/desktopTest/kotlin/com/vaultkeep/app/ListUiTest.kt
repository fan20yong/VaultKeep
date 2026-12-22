package com.vaultkeep.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.app.theme.ThemePreference
import com.vaultkeep.app.theme.VaultKeepTheme
import com.vaultkeep.app.ui.ScrollableList
import com.vaultkeep.app.ui.TitleRow
import com.vaultkeep.app.ui.VaultKeepApp
import com.vaultkeep.core.model.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Path

@OptIn(ExperimentalComposeUiApi::class)
class ListUiTest {
    @Test fun dragAndShrink() {
        lateinit var state: LazyListState
        val count = androidx.compose.runtime.mutableStateOf(60)
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            VaultKeepTheme(ThemePreference.LIGHT) {
                state = rememberLazyListState()
                ScrollableList(Modifier.fillMaxSize(), Arrangement.spacedBy(8.dp), state = state) {
                    items(count.value) { Spacer(Modifier.height(if (it % 2 == 0) 80.dp else 60.dp)) }
                }
            }
        }
        fun render() = repeat(3) { scene.render().close() }
        fun sample() = scene.render().use { image ->
            image.encodeToData()!!.use { data ->
                javax.imageio.ImageIO.read(data.bytes.inputStream()).getRGB(396, 14) ushr 24
            }
        }
        try {
            render()
            assertTrue(state.canScrollForward)
            assertTrue(sample() > 0)
            fun send(type: PointerEventType, y: Float) {
                scene.sendPointerEvent(type, Offset(396f, y))
                render()
            }
            send(PointerEventType.Press, 14f)
            send(PointerEventType.Move, 95f)
            send(PointerEventType.Move, 242f)
            send(PointerEventType.Release, 242f)
            assertTrue(state.firstVisibleItemIndex > 5, "Thumb drag should move the list")
            count.value = 2
            render()
            assertFalse(state.canScrollBackward || state.canScrollForward)
            assertEquals(0, sample(), "No track or thumb for a short list")
        } finally { scene.close() }
    }

    @Test fun desktopPreview(@TempDir dir: Path) = preview(dir, 1080, 720, ThemePreference.LIGHT, "")
    @Test fun compactPreview(@TempDir dir: Path) = preview(dir, 460, 560, ThemePreference.DARK, "-compact")

    private fun preview(dir: Path, width: Int, height: Int, theme: ThemePreference, suffix: String) {
        val platform = Proxy.newProxyInstance(PlatformBridge::class.java.classLoader, arrayOf(PlatformBridge::class.java)) { _, method, args ->
            when (method.name) {
                "defaultAppDataDir" -> dir.toFile()
                "isDesktop" -> true
                "getPlatformName" -> "preview"
                "protectLocalSecret", "unprotectLocalSecret" -> args!![0]
                "getSupportsBiometric", "hasSavedBiometricUnlock" -> false
                "clearClipboardNow" -> null
                else -> error(method.name)
            }
        } as PlatformBridge
        val model = VaultAppController(platform)
        val groups = listOf("工作与开发", "社交与日常", "云服务", "电子邮箱", "个人收藏").map { VaultGroup(name = it) }
        val names = listOf("Design Studio", "旅行手记", "云端控制台", "工作邮箱", "阅读清单", "代码仓库", "音乐电台")
        val entries = List(32) { i ->
            VaultEntry(groupUuid = groups[i % groups.size].uuid, title = names.getOrNull(i) ?: "示例账号 $i",
                username = "member$i@example.test", isFavorite = i == 0,
                tags = if (i % 3 == 0) listOf("常用") else emptyList(), lastModifiedEpochMillis = 1000L - i)
        }
        fun set(name: String, type: Class<*>, value: Any) {
            model.javaClass.getDeclaredMethod(name, type).apply { isAccessible = true }.invoke(model, value)
        }
        set("setThemePreference", ThemePreference::class.java, theme)
        set("setVaultData", VaultData::class.java, VaultData(VaultMetadata("我的私人密码库"), "root", groups, entries))
        set("setUnlocked", Boolean::class.javaPrimitiveType!!, true)
        val scene = ImageComposeScene(width, height, Density(1f)) {
            VaultKeepApp(platform, model) { info -> TitleRow(info, false, {}, {}, {}) }
        }
        try {
            repeat(4) { scene.render().close() }
            assertEquals(32, model.filteredEntries().size)
            System.getenv("VAULTKEEP_LIST_PREVIEW")?.let { path ->
                val file = File(path)
                scene.render().use { image ->
                    image.encodeToData()!!.use { data ->
                        File(file.parentFile, file.nameWithoutExtension + suffix + ".png").writeBytes(data.bytes)
                    }
                }
            }
            model.searchQuery = "member3@"
            repeat(3) { scene.render().close() }
            assertEquals(1, model.filteredEntries().size)
            model.searchQuery = "unmatched search"
            repeat(3) { scene.render().close() }
            assertTrue(model.filteredEntries().isEmpty())
        } finally { scene.close() }
    }
}
