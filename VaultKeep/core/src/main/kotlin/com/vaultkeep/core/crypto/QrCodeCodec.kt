package com.vaultkeep.core.crypto

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * 平台无关的二维布尔矩阵，可在 Windows 桌面端与 Android Compose Canvas 上直接无损绘制。
 */
data class QrMatrix(
    val width: Int,
    val height: Int,
    val bits: BooleanArray
) {
    operator fun get(x: Int, y: Int): Boolean = bits[y * width + x]

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QrMatrix) return false
        return width == other.width && height == other.height && bits.contentEquals(other.bits)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + bits.contentHashCode()
        return result
    }
}

/**
 * 基于 ZXing Core 的纯本地离线二维码编解码器：
 * - 生成：为任意 `otpauth://` 或 `otpauth-migration://` 生成高清晰度 QR 矩阵；
 * - 识别：直接从手机截图 / 照片 ARGB 像素数组中解码二维码（支持暗色模式反色重试、超清截图缩放重试）。
 */
object QrCodeCodec {

    fun encodeQrMatrix(content: String, size: Int = 256): QrMatrix {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 2
        )
        val bitMatrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        val w = bitMatrix.width
        val h = bitMatrix.height
        val bits = BooleanArray(w * h)
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                bits[rowOffset + x] = bitMatrix.get(x, y)
            }
        }
        return QrMatrix(w, h, bits)
    }

    /**
     * 将 ARGB 像素数组解码为二维码文本（自动尝试多种二值化策略、反色与缩放以兼容手机截图）。
     */
    fun decodeQrFromArgbPixels(width: Int, height: Int, argbPixels: IntArray): String? {
        if (width <= 0 || height <= 0 || argbPixels.size < width * height) return null

        val primarySource = RGBLuminanceSource(width, height, argbPixels)
        tryDecodeSource(primarySource)?.let { return it }

        // 若截图分辨率很高（如 1080x2400 手机截屏），按 2x 下采样再尝试一次以提升密集 Google 迁移码识别率
        if (width > 1100 || height > 1100) {
            val scale = (maxOf(width, height) / 900).coerceAtLeast(2)
            val nw = (width / scale).coerceAtLeast(1)
            val nh = (height / scale).coerceAtLeast(1)
            val scaled = IntArray(nw * nh)
            for (y in 0 until nh) {
                val sy = (y * scale).coerceAtMost(height - 1)
                for (x in 0 until nw) {
                    val sx = (x * scale).coerceAtMost(width - 1)
                    scaled[y * nw + x] = argbPixels[sy * width + sx]
                }
            }
            tryDecodeSource(RGBLuminanceSource(nw, nh, scaled))?.let { return it }
        }

        // 暗色主题截图下可能为黑底白码，尝试反色识别
        tryDecodeSource(primarySource.invert())?.let { return it }

        return null
    }

    private fun tryDecodeSource(source: LuminanceSource): String? {
        val hints = mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.CHARACTER_SET to "UTF-8",
            DecodeHintType.ALSO_INVERTED to true
        )
        val reader = MultiFormatReader().apply { setHints(hints) }

        runCatching {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }

        reader.reset()
        runCatching {
            reader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(source))).text
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }

        return null
    }
}
