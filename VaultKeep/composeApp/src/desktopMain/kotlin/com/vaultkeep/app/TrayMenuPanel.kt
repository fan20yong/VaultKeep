package com.vaultkeep.app

import java.awt.*
import java.awt.event.KeyEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.*

internal enum class TrayAction(val label: String) {
    OPEN("打开主窗口"), LOCK("锁定密码库"), SYNC("立即同步"), CLEAR("清理剪贴板"), QUIT("退出密匣")
}

/** One rounded surface. Swing's native menu delegate would add its own square gutter. */
internal class TrayMenuPanel(menuFont: Font, private val execute: (TrayAction) -> Unit) : JPanel() {
    private val teal = Color(0x087C75)
    private val red = Color(0xBD414E)
    private var unlocked = false
    private val rows = TrayAction.entries.associateWith { action ->
        object : JButton(action.label) {
            init {
                font = menuFont
                isOpaque = false
                isContentAreaFilled = false
                isBorderPainted = false
                isRolloverEnabled = true
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                preferredSize = Dimension(158, 28)
                maximumSize = Dimension(Int.MAX_VALUE, 28)
                addActionListener { execute(action) }
                registerKeyboardAction({ doClick(0) }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), WHEN_FOCUSED)
                for ((key, step) in listOf(KeyEvent.VK_UP to -1, KeyEvent.VK_DOWN to 1)) {
                    registerKeyboardAction({ focusNext(action, step) }, KeyStroke.getKeyStroke(key, 0), WHEN_FOCUSED)
                }
            }

            override fun paintComponent(graphics: Graphics) {
                val g = graphics.create() as Graphics2D
                try {
                    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                    val danger = action == TrayAction.QUIT
                    val hot = isEnabled && (model.isRollover || model.isPressed || (hasFocus() &&
                        this@TrayMenuPanel.components.none { it is JButton && it.model.isRollover }))
                    if (hot) {
                        g.color = if (danger) Color(0xFFF0F1) else if (model.isPressed) Color(0xCEEDE8) else Color(0xE5F5F2)
                        g.fillRoundRect(0, 0, width, height, 14, 14)
                    }
                    val ink = when {
                        !isEnabled -> Color(0x98A5B3)
                        danger -> red
                        hot -> teal
                        else -> Color(0x20334B)
                    }
                    g.color = if (isEnabled && !danger) teal else ink
                    glyph(g, action)
                    g.color = ink
                    g.font = font
                    g.drawString(text, 34, (height - g.fontMetrics.height)/2 + g.fontMetrics.ascent)
                    if (action == TrayAction.OPEN) {
                        val status = if (unlocked) "已解锁" else "已锁定"
                        g.font = font.deriveFont(10f)
                        val w = g.fontMetrics.stringWidth(status) + 12
                        g.color = if (unlocked) Color(0xD1F3E5) else Color(0xE6EAF2)
                        g.fillRoundRect(width-w-7, 5, w, 18, 16, 16)
                        g.color = if (unlocked) Color(0x076552) else Color(0x465670)
                        g.drawString(status, width-w-1, (height-g.fontMetrics.height)/2+g.fontMetrics.ascent)
                    }
                } finally { g.dispose() }
            }
        }
    }

    init {
        isOpaque = false
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = BorderFactory.createEmptyBorder(6,6,6,6)
        rows.forEach { (action, row) ->
            if (action == TrayAction.QUIT) add(Box.createVerticalStrut(7))
            add(row)
        }
    }

    fun update(state: DesktopSystemTrayController.TrayUiState) {
        unlocked = state.unlocked
        rows.getValue(TrayAction.OPEN).text = if (state.windowVisible) "显示主窗口" else "打开主窗口"
        rows.getValue(TrayAction.LOCK).isEnabled = unlocked
        rows.getValue(TrayAction.SYNC).isEnabled = unlocked && state.syncAvailable
        repaint()
    }

    private fun focusNext(from: TrayAction, step: Int) {
        val actions = TrayAction.entries
        for (i in 1..actions.size) {
            val row = rows.getValue(actions[Math.floorMod(from.ordinal + i*step, actions.size)])
            if (row.isEnabled) { row.requestFocusInWindow(); return }
        }
    }

    override fun paintComponent(graphics: Graphics) {
        val g = graphics.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val surface = RoundRectangle2D.Double(.5,.5,width-1.0,height-1.0,24.0,24.0)
            g.color = Color.WHITE
            g.fill(surface)
            g.color = Color(0xD8E1E9)
            g.draw(surface)
            g.color = Color(0xE6EBF0)
            g.drawLine(15, height-38, width-16, height-38)
        } finally { g.dispose() }
    }

    private fun glyph(g: Graphics2D, action: TrayAction) {
        g.translate(9,6)
        g.stroke = BasicStroke(1.45f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        when (action) {
            TrayAction.OPEN -> {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
                g.drawImage(DesktopTrayIconFactory.portrait, -1,-1,18,18,null)
            }
            TrayAction.LOCK -> {
                g.drawRoundRect(3,7,10,8,3,3)
                g.drawArc(5,1,6,8,0,180)
                g.drawLine(5,5,5,7); g.drawLine(11,5,11,7); g.drawLine(8,10,8,12)
            }
            TrayAction.SYNC -> {
                g.drawArc(2,2,12,12,25,135); g.drawArc(2,2,12,12,205,135)
                g.drawPolyline(intArrayOf(10,14,14),intArrayOf(6,6,2),3)
                g.drawPolyline(intArrayOf(6,2,2),intArrayOf(10,10,14),3)
            }
            TrayAction.CLEAR -> {
                g.drawRoundRect(3,3,10,12,3,3)
                g.drawRoundRect(6,1,4,3,2,2)
                g.drawLine(6,8,10,12); g.drawLine(10,8,6,12)
            }
            TrayAction.QUIT -> {
                g.drawArc(2,2,12,12,130,280)
                g.drawLine(8,1,8,8)
            }
        }
        g.translate(-9,-6)
    }
}
