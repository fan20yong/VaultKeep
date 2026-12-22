package com.vaultkeep.app

import java.awt.Frame
import java.awt.GraphicsConfiguration
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.io.File
import java.util.Properties
import javax.swing.Timer

/** Store only the floating window's logical bounds, never tray/minimized coordinates. */
internal class DesktopWindowBounds(directory: File) {
    private val file = File(directory, "window.properties")

    fun load(): Rectangle {
        val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
        val displays = (listOf(env.defaultScreenDevice) + env.screenDevices).distinct().map { display ->
            workArea(display.defaultConfiguration)
        }
        return fit(read(), displays)
    }

    internal fun read(): Rectangle? = runCatching {
        val p = Properties()
        file.inputStream().use { p.load(it) }
        Rectangle(p.getProperty("x").toInt(), p.getProperty("y").toInt(),
            p.getProperty("width").toInt(), p.getProperty("height").toInt())
    }.getOrNull()

    internal fun save(bounds: Rectangle) {
        runCatching {
            val p = Properties().apply {
                setProperty("x", bounds.x.toString())
                setProperty("y", bounds.y.toString())
                setProperty("width", bounds.width.toString())
                setProperty("height", bounds.height.toString())
            }
            file.outputStream().use { p.store(it, "VaultKeep") }
        }
    }

    fun observe(window: Frame): AutoCloseable {
        var pending: Rectangle? = null
        fun flush() {
            pending?.let(::save)
            pending = null
        }
        val timer = Timer(350) { flush() }.apply { isRepeats = false }
        val listener = object : ComponentAdapter() {
            override fun componentMoved(e: ComponentEvent) = remember()
            override fun componentResized(e: ComponentEvent) = remember()
            private fun remember() {
                if (!window.isShowing || window.extendedState != Frame.NORMAL) return
                val bounds = window.bounds
                if (bounds.width < MIN_WIDTH || bounds.height < MIN_HEIGHT) return
                pending = bounds
                timer.restart()
            }
        }
        window.addComponentListener(listener)
        return AutoCloseable {
            window.removeComponentListener(listener)
            timer.stop()
            flush()
        }
    }

    companion object {
        const val MIN_WIDTH = 460
        const val MIN_HEIGHT = 500

        fun workArea(config: GraphicsConfiguration): Rectangle {
            val insets = Toolkit.getDefaultToolkit().getScreenInsets(config)
            val b = config.bounds
            return Rectangle(b.x + insets.left, b.y + insets.top,
                b.width - insets.left - insets.right, b.height - insets.top - insets.bottom)
        }

        /** Preserve negative coordinates on secondary displays. Recenter on the primary
         * monitor after a display is disconnected and clamp against the taskbar. */
        internal fun fit(saved: Rectangle?, displays: List<Rectangle>): Rectangle {
            val valid = saved?.takeIf { it.width > 0 && it.height > 0 }
            val monitor = valid?.let { b ->
                displays.filter { it.intersects(b) }.maxByOrNull {
                    val overlap = it.intersection(b)
                    overlap.width.toLong() * overlap.height
                }
            }
            val area = monitor ?: displays.first()
            val w = (valid?.width ?: 1080).coerceAtLeast(MIN_WIDTH).coerceAtMost(area.width)
            val h = (valid?.height ?: 740).coerceAtLeast(MIN_HEIGHT).coerceAtMost(area.height)
            if (monitor == null) {
                return Rectangle(area.x + (area.width - w) / 2, area.y + (area.height - h) / 2, w, h)
            }
            return Rectangle(valid.x.coerceIn(area.x, area.x + area.width - w),
                valid.y.coerceIn(area.y, area.y + area.height - h), w, h)
        }
    }
}
