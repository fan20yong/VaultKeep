package com.vaultkeep.app.platform

import com.github.eduramiba.webcamcapture.drivers.NativeDriver
import com.github.sarxos.webcam.Webcam
import com.vaultkeep.core.crypto.QrCodeCodec
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Robot
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Windows 桌面端原生摄像头实时扫码 + 内存级屏幕一键识码弹窗：
 * - 基于 Microsoft Media Foundation（`webcam-capture-driver-native`，无 BridJ、适配 JDK 21）；
 * - 实时视频预览 + 绿色对准框 + 多摄像头切换 + ZXing 毫秒级实时识码；
 * - 同时提供「扫当前屏幕二维码」按钮（纯内存抓取全屏，不写任何临时明文图片文件）。
 */
object DesktopQrScannerDialog {

    private val driverRegistered = AtomicBoolean(false)

    private fun ensureDriver() {
        if (driverRegistered.compareAndSet(false, true)) {
            runCatching {
                Webcam.setDriver(NativeDriver())
            }
        }
    }

    fun scanScreenInMemory(onResult: (String?, String?) -> Unit) {
        Thread({
            val res = runCatching {
                val robot = Robot()
                val screens = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
                for (device in screens) {
                    val bounds: Rectangle = device.defaultConfiguration.bounds
                    val shot = robot.createScreenCapture(bounds)
                    val qr = decodeBufferedImage(shot)
                    if (!qr.isNullOrBlank()) return@runCatching qr
                }
                null
            }
            SwingUtilities.invokeLater {
                res.onSuccess { text ->
                    if (text != null) {
                        onResult(text, null)
                    } else {
                        onResult(null, "未在当前屏幕画面中识别到清晰二维码，请确保二维码完全可见且无遮挡")
                    }
                }.onFailure { err ->
                    onResult(null, "屏幕识码失败：${err.message}")
                }
            }
        }, "VaultKeep-ScreenQrScan").start()
    }

    fun openCameraScanner(prompt: String, onResult: (String?, String?) -> Unit) {
        Thread({
            ensureDriver()
            val webcams = runCatching { Webcam.getWebcams(5_000L) }.getOrElse { err ->
                SwingUtilities.invokeLater {
                    onResult(null, "初始化摄像头驱动失败（${err.message}），可使用「屏幕一键识码」或「二维码截图导入」")
                }
                return@Thread
            }
            if (webcams.isEmpty()) {
                SwingUtilities.invokeLater {
                    onResult(null, "未检测到可用摄像头，请连接摄像头或改用「屏幕一键识码」/「二维码截图导入」")
                }
                return@Thread
            }

            SwingUtilities.invokeLater {
                showDialog(prompt, webcams, onResult)
            }
        }, "VaultKeep-WebcamInit").start()
    }

    private fun showDialog(
        prompt: String,
        webcams: List<Webcam>,
        onResult: (String?, String?) -> Unit
    ) {
        val delivered = AtomicBoolean(false)
        val worker = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "VaultKeep-WebcamPreview").apply { isDaemon = true }
        }
        var activeWebcam: Webcam? = null
        var activeTask: ScheduledFuture<*>? = null
        val latestFrame = AtomicReference<BufferedImage?>(null)

        val dialog = JDialog(null as java.awt.Frame?, "VaultKeep 摄像头实时扫码", false).apply {
            defaultCloseOperation = JDialog.DISPOSE_ON_CLOSE
            layout = BorderLayout(8, 8)
            size = Dimension(640, 540)
            minimumSize = Dimension(500, 420)
            isAlwaysOnTop = true
            setLocationRelativeTo(null)
        }

        val statusLabel = JLabel(prompt).apply {
            border = BorderFactory.createEmptyBorder(8, 12, 4, 12)
        }

        val previewPanel = object : JPanel() {
            override fun paintComponent(g: Graphics) {
                super.paintComponent(g)
                val g2 = g as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g2.color = Color(18, 22, 24)
                g2.fillRect(0, 0, width, height)

                val frame = latestFrame.get()
                if (frame != null) {
                    val scale = minOf(width.toDouble() / frame.width, height.toDouble() / frame.height)
                    val drawW = (frame.width * scale).toInt()
                    val drawH = (frame.height * scale).toInt()
                    val dx = (width - drawW) / 2
                    val dy = (height - drawH) / 2
                    g2.drawImage(frame, dx, dy, drawW, drawH, null)
                } else {
                    g2.color = Color.LIGHT_GRAY
                    g2.drawString("正在打开摄像头画面...", width / 2 - 65, height / 2)
                }

                // 绿色对准取景框
                val boxSize = (minOf(width, height) * 0.62).toInt().coerceAtLeast(140)
                val bx = (width - boxSize) / 2
                val by = (height - boxSize) / 2
                g2.color = Color(46, 229, 157, 220)
                g2.stroke = BasicStroke(3f)
                g2.drawRoundRect(bx, by, boxSize, boxSize, 20, 20)
            }
        }

        fun shutdownCameraAndClose(resultText: String?, errorMsg: String?) {
            activeTask?.cancel(true)
            activeTask = null
            val camToClose = activeWebcam
            activeWebcam = null
            worker.execute {
                runCatching { camToClose?.close() }
                worker.shutdownNow()
            }
            dialog.dispose()
            if (delivered.compareAndSet(false, true)) {
                SwingUtilities.invokeLater { onResult(resultText, errorMsg) }
            }
        }

        fun startSelectedWebcam(cam: Webcam) {
            activeTask?.cancel(false)
            val prev = activeWebcam
            activeWebcam = cam
            worker.execute {
                runCatching {
                    if (prev != null && prev !== cam && prev.isOpen) prev.close()
                    if (!cam.isOpen) {
                        val preferred = cam.viewSizes.firstOrNull { it.width >= 640 && it.width <= 1280 }
                            ?: cam.viewSizes.lastOrNull()
                        if (preferred != null) cam.viewSize = preferred
                        cam.open(true)
                    }
                }.onFailure { err ->
                    SwingUtilities.invokeLater {
                        statusLabel.text = "打开摄像头失败：${err.message}"
                    }
                    return@execute
                }

                var frameCount = 0
                activeTask = worker.scheduleAtFixedRate({
                    if (delivered.get() || !cam.isOpen) return@scheduleAtFixedRate
                    val img = runCatching { cam.image }.getOrNull() ?: return@scheduleAtFixedRate
                    latestFrame.set(img)
                    SwingUtilities.invokeLater { previewPanel.repaint() }

                    // 每 2 帧解码一次（约 7~8 次/秒），兼顾极速识别与低 CPU 占用
                    frameCount++
                    if (frameCount % 2 == 0) {
                        val decoded = decodeBufferedImage(img)
                        if (!decoded.isNullOrBlank()) {
                            SwingUtilities.invokeLater {
                                shutdownCameraAndClose(decoded, null)
                            }
                        }
                    }
                }, 0L, 70L, TimeUnit.MILLISECONDS)
            }
        }

        val topPanel = JPanel(BorderLayout(8, 0)).apply {
            add(statusLabel, BorderLayout.CENTER)
            if (webcams.size > 1) {
                val names = webcams.map { it.name }.toTypedArray()
                val combo = JComboBox(names).apply {
                    addActionListener {
                        val idx = selectedIndex
                        if (idx in webcams.indices) startSelectedWebcam(webcams[idx])
                    }
                }
                add(combo, BorderLayout.EAST)
            }
        }

        val screenBtn = JButton("扫当前屏幕二维码").apply {
            addActionListener {
                dialog.isVisible = false
                Thread({
                    Thread.sleep(220L)
                    scanScreenInMemory { text, err ->
                        if (!text.isNullOrBlank()) {
                            shutdownCameraAndClose(text, null)
                        } else {
                            dialog.isVisible = true
                            statusLabel.text = err ?: "屏幕未发现二维码，请继续使用摄像头对准"
                        }
                    }
                }, "VaultKeep-HideAndScanScreen").start()
            }
        }
        val cancelBtn = JButton("取消").apply {
            addActionListener { shutdownCameraAndClose(null, null) }
        }
        val bottomPanel = JPanel(FlowLayout(FlowLayout.RIGHT, 10, 8)).apply {
            add(screenBtn)
            add(cancelBtn)
        }

        dialog.add(topPanel, BorderLayout.NORTH)
        dialog.add(previewPanel, BorderLayout.CENTER)
        dialog.add(bottomPanel, BorderLayout.SOUTH)
        dialog.addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) {
                shutdownCameraAndClose(null, null)
            }
        })

        dialog.isVisible = true
        startSelectedWebcam(webcams.first())
    }

    private fun decodeBufferedImage(img: BufferedImage): String? {
        val w = img.width
        val h = img.height
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        img.getRGB(0, 0, w, h, pixels, 0, w)
        return QrCodeCodec.decodeQrFromArgbPixels(w, h, pixels)
    }
}
