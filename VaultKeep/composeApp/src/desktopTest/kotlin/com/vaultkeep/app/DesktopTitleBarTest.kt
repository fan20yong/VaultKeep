package com.vaultkeep.app

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import com.vaultkeep.app.theme.ThemePreference
import com.vaultkeep.app.theme.VaultKeepTheme
import com.vaultkeep.app.ui.TitleRow
import com.vaultkeep.app.ui.VaultWindowHeader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

@OptIn(ExperimentalComposeUiApi::class)
class DesktopTitleBarTest {
    @Test fun wideHeader() = exercise(1064, 1.25f, false, ThemePreference.LIGHT)
    @Test fun narrowHeader() = exercise(460, 1.5f, false, ThemePreference.DARK)
    @Test fun lockedHeader() = exercise(460, 1f, true, ThemePreference.LIGHT)

    private fun exercise(width: Int, scale: Float, locked: Boolean, theme: ThemePreference) {
        val compact = width < 700
        val events = mutableListOf<String>()
        val height = if (locked) 36 else 50
        val info = if (locked) null else VaultWindowHeader(
            if (compact) "用于窄窗口布局测试的超长密码库名称" else "我的私人密码库",
            "个人生活密码库", "实时同步中", Color(0xFF0EA5A4), 2, if (compact) 3 else 0,
            { events.add("status") }, { events.add("vaults") }, { events.add("conflicts") }, { events.add("lock") }
        )
        val scene = ImageComposeScene((width * scale).toInt(), (height * scale + 0.5f).toInt(), Density(scale)) {
            VaultKeepTheme(theme) {
                TitleRow(info, compact, { events.add("min") }, { events.add("max") }, { events.add("close") })
            }
        }
        try {
            scene.render().use { image ->
                System.getenv("VAULTKEEP_HEADER_PREVIEW")?.let { path ->
                    val file = File(path)
                    val suffix = when {
                        locked -> "-locked"
                        compact -> "-narrow"
                        else -> ""
                    }
                    image.encodeToData()!!.use { data ->
                        File(file.parentFile, file.nameWithoutExtension + suffix + ".png").writeBytes(data.bytes)
                    }
                }
            }
            fun click(x: Int) {
                val point = Offset(x * scale, height * scale / 2)
                scene.sendPointerEvent(PointerEventType.Press, point)
                scene.sendPointerEvent(PointerEventType.Release, point)
                scene.render().close()
            }
            val buttonWidth = if (compact) 38 else 46
            val start = width - 3 * buttonWidth
            for (i in 0..2) click(start + i * buttonWidth + buttonWidth / 2)
            assertEquals(listOf("min", "max", "close"), events)
            events.clear()
            if (!locked) {
                click(start - 28)
                click(start - 65)
                if (compact) click(start - 99)
                click(if (compact) start - 170 else 255)
                assertEquals(if (compact) listOf("lock", "vaults", "conflicts", "status")
                    else listOf("lock", "vaults", "status"), events)
            } else {
                click(start - 28)
                assertEquals(emptyList<String>(), events)
            }
        } finally {
            scene.close()
        }
    }
}
