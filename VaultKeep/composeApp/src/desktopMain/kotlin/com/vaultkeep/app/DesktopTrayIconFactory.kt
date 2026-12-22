package com.vaultkeep.app

import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

object DesktopTrayIconFactory {
    internal val portrait: BufferedImage by lazy {
        ImageIO.read(requireNotNull(javaClass.getResource("/vaultkeep-alice.png")))
    }

    fun createVaultIconPainter(unlocked: Boolean, size: Int = 64): Painter =
        BitmapPainter(createVaultBufferedImage(unlocked, size).toComposeImageBitmap())

    fun createVaultBufferedImage(unlocked: Boolean, size: Int = 64): BufferedImage {
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.drawImage(portrait.getScaledInstance(size, size, java.awt.Image.SCALE_AREA_AVERAGING), 0, 0, null)
            // Keep the eyes and the golden key visible even in the 16px system tray.
            val diameter = size * 3 / 8
            val edge = (size / 20).coerceAtLeast(1)
            g.color = Color.WHITE
            g.fillOval(size-diameter, size-diameter, diameter, diameter)
            g.color = if (unlocked) Color(0x00876F) else Color(0x344365)
            g.fillOval(size-diameter+edge, size-diameter+edge, diameter-2*edge, diameter-2*edge)
        } finally {
            g.dispose()
        }
        return image
    }
}
