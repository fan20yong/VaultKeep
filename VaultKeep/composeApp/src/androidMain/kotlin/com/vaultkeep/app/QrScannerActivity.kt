package com.vaultkeep.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android CameraX + ZXing 原生实时摄像头扫码页：
 * - 支持 Google Authenticator `otpauth-migration://`、标准 `otpauth://` 与方案 B `vaultkeep-pair://v1/...`；
 * - 直接解析相机 YUV 亮度平面，零磁盘落地、毫秒级实时识别，附带手电筒开关与 FLAG_SECURE 防录屏保护。
 */
class QrScannerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PROMPT = "prompt"
        const val EXTRA_QR_TEXT = "qr_text"
        const val EXTRA_ERROR = "error"
    }

    private lateinit var previewView: PreviewView
    private lateinit var statusText: TextView
    private lateinit var torchButton: Button

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val alreadyDelivered = AtomicBoolean(false)
    private var boundCamera: Camera? = null
    private var torchOn = false

    private val requestCameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startCamera()
            } else {
                setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_ERROR, "未授予相机权限，无法开启实时扫码"))
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )

        val prompt = intent.getStringExtra(EXTRA_PROMPT) ?: "将摄像头对准 2FA 或配对二维码"
        setContentView(buildScannerUi(prompt))

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun buildScannerUi(prompt: String): View {
        val density = resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        previewView = PreviewView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
        root.addView(previewView)

        // 中央绿色取景框
        val reticle = View(this).apply {
            val sizePx = dp(260)
            layoutParams = FrameLayout.LayoutParams(sizePx, sizePx, Gravity.CENTER)
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(3), Color.parseColor("#2EE59D"))
                cornerRadius = dp(18).toFloat()
            }
        }
        root.addView(reticle)

        // 顶部提示条
        statusText = TextView(this).apply {
            text = prompt
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(Color.parseColor("#99000000"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                topMargin = dp(36)
            }
        }
        root.addView(statusText)

        // 底部操作按钮（手电筒 + 返回）
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(16), dp(20), dp(36))
            setBackgroundColor(Color.parseColor("#99000000"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        torchButton = Button(this).apply {
            text = "打开手电筒"
            setOnClickListener {
                val cam = boundCamera ?: return@setOnClickListener
                if (cam.cameraInfo.hasFlashUnit()) {
                    torchOn = !torchOn
                    cam.cameraControl.enableTorch(torchOn)
                    text = if (torchOn) "关闭手电筒" else "打开手电筒"
                }
            }
        }
        val cancelButton = Button(this).apply {
            text = "取消"
            setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }
        bottomBar.addView(torchButton)
        bottomBar.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(16), 1) })
        bottomBar.addView(cancelButton)
        root.addView(bottomBar)

        return root
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            runCatching {
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }

                val reader = MultiFormatReader().apply {
                    setHints(
                        mapOf(
                            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                            DecodeHintType.TRY_HARDER to true,
                            DecodeHintType.CHARACTER_SET to "UTF-8",
                            DecodeHintType.ALSO_INVERTED to true
                        )
                    )
                }

                @Suppress("DEPRECATION")
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(1280, 720))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                    .also {
                        it.setAnalyzer(cameraExecutor) { proxy ->
                            analyzeFrame(proxy, reader)
                        }
                    }

                provider.unbindAll()
                val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }
                boundCamera = provider.bindToLifecycle(this, selector, preview, analysis)
            }.onFailure { err ->
                setResult(RESULT_CANCELED, Intent().putExtra(EXTRA_ERROR, "启动摄像头失败：${err.message}"))
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeFrame(image: ImageProxy, reader: MultiFormatReader) {
        try {
            if (alreadyDelivered.get()) return
            val yPlane = image.planes.firstOrNull() ?: return
            val width = image.width
            val height = image.height
            val rowStride = yPlane.rowStride
            val buffer = yPlane.buffer
            val yBytes = ByteArray(buffer.remaining())
            buffer.get(yBytes)

            val tightY = if (rowStride == width) {
                yBytes
            } else {
                ByteArray(width * height).also { out ->
                    for (row in 0 until height) {
                        val srcPos = row * rowStride
                        if (srcPos + width <= yBytes.size) {
                            System.arraycopy(yBytes, srcPos, out, row * width, width)
                        }
                    }
                }
            }

            val source = PlanarYUVLuminanceSource(tightY, width, height, 0, 0, width, height, false)
            val decoded = runCatching {
                reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
            }.getOrNull() ?: run {
                reader.reset()
                runCatching {
                    reader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(source))).text
                }.getOrNull()
            }
            reader.reset()

            if (!decoded.isNullOrBlank() && alreadyDelivered.compareAndSet(false, true)) {
                runOnUiThread {
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_QR_TEXT, decoded))
                    finish()
                }
            }
        } finally {
            image.close()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdownNow()
    }
}
