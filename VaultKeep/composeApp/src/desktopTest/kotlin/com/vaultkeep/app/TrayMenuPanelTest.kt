package com.vaultkeep.app

import java.awt.*
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TrayMenuPanelTest {
    @Test fun compactMenuActionsAndStatus() {
        SwingUtilities.invokeAndWait {
            val calls = mutableListOf<TrayAction>()
            val menu = TrayMenuPanel(Font("Microsoft YaHei UI", Font.PLAIN, 12)) { calls.add(it) }
            menu.size = menu.preferredSize
            menu.doLayout()
            assertTrue(menu.width in 160..180 && menu.height in 150..165, menu.size.toString())
            val buttons = menu.components.filterIsInstance<JButton>()
            assertEquals(5, buttons.size)
            menu.update(DesktopSystemTrayController.TrayUiState(false, false, true))
            buttons.forEach { it.doClick(0) }
            assertEquals(listOf(TrayAction.OPEN, TrayAction.CLEAR, TrayAction.QUIT), calls)
            menu.update(DesktopSystemTrayController.TrayUiState(true, true, false))
            assertFalse(buttons[2].isEnabled)
            menu.update(DesktopSystemTrayController.TrayUiState(true, true, true))
            calls.clear()
            buttons.forEach { it.doClick(0) }
            assertEquals(TrayAction.entries.toList(), calls)
            val img = BufferedImage(menu.width*2, menu.height*2, BufferedImage.TYPE_INT_ARGB)
            val g = img.createGraphics()
            g.scale(2.0,2.0)
            buttons.first().model.isRollover = true
            menu.paint(g)
            g.dispose()
            assertEquals(0, img.getRGB(0,0) ushr 24)
            assertEquals(255, img.getRGB(50,50) ushr 24)
            System.getenv("VAULTKEEP_TRAY_PREVIEW")?.let { ImageIO.write(img,"png",File(it)) }
        }
    }
}
