package com.vaultkeep.core.crypto

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

data class GoogleMigrationBatch(
    val entries: List<GoogleMigrationEntry>,
    val version: Int = 1,
    val batchSize: Int = 1,
    val batchIndex: Int = 0,
    val batchId: Int = 0
)

data class GoogleMigrationEntry(
    val config: TotpConfig,
    val isHotp: Boolean = false,
    val hotpCounter: Long = 0L
)

/**
 * 纯 Kotlin 实现的 Google Authenticator `otpauth-migration://offline?data=...` Protobuf 编解码器。
 *
 * 参考 `Kuingsmile/decodeGoogleOTP` 与 Google Authenticator `MigrationPayload` 协议定义：
 * - 零额外 protobuf 运行时依赖，同时兼容 Windows 桌面端与 Android；
 * - 完整支持 SHA1 / SHA256 / SHA512、6位 / 8位、TOTP / HOTP 以及多批次导出二维码。
 */
object TotpMigrationCodec {

    fun isMigrationUri(raw: String): Boolean =
        raw.trim().startsWith("otpauth-migration://", ignoreCase = true)

    /**
     * 解码单条 `otpauth-migration://offline?data=...` 链接。
     */
    fun decodeMigrationUri(rawUri: String): GoogleMigrationBatch {
        val trimmed = rawUri.trim()
        require(isMigrationUri(trimmed)) { "不是有效的 Google Authenticator 迁移链接（需以 otpauth-migration:// 开头）" }

        val dataParam = extractDataQueryParam(trimmed)
            ?: throw IllegalArgumentException("迁移链接缺少 data 参数")

        val decodedData = decodeBase64Flexible(dataParam)
        return decodeProtobufPayload(decodedData)
    }

    /**
     * 编码为标准 Google Authenticator 兼容的 `otpauth-migration://offline?data=...` 链接。
     */
    fun encodeMigrationUri(
        configs: List<TotpConfig>,
        batchSize: Int = 1,
        batchIndex: Int = 0,
        batchId: Int = 1
    ): String {
        val root = ByteArrayOutputStream()
        for (cfg in configs) {
            val itemBytes = encodeOtpParameters(cfg)
            writeTag(root, 1, 2)
            writeVarint(root, itemBytes.size.toLong())
            root.write(itemBytes)
        }
        writeTag(root, 2, 0); writeVarint(root, 1L) // version = 1
        writeTag(root, 3, 0); writeVarint(root, batchSize.toLong())
        if (batchIndex > 0) {
            writeTag(root, 4, 0); writeVarint(root, batchIndex.toLong())
        }
        if (batchId != 0) {
            writeTag(root, 5, 0); writeVarint(root, batchId.toLong())
        }
        val b64 = Base64.getEncoder().encodeToString(root.toByteArray())
        val encoded = URLEncoder.encode(b64, Charsets.UTF_8.name())
        return "otpauth-migration://offline?data=$encoded"
    }

    internal fun decodeProtobufPayload(bytes: ByteArray): GoogleMigrationBatch {
        val reader = ProtoReader(bytes)
        val entries = mutableListOf<GoogleMigrationEntry>()
        var version = 1
        var batchSize = 1
        var batchIndex = 0
        var batchId = 0

        while (reader.hasRemaining()) {
            val tag = reader.readVarint()
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            when (fieldNumber) {
                1 -> {
                    require(wireType == 2) { "字段 otp_parameters 线类型异常: $wireType" }
                    val sub = reader.readLengthDelimited()
                    decodeOtpParameters(sub)?.let { entries += it }
                }
                2 -> version = reader.readVarint().toInt()
                3 -> batchSize = reader.readVarint().toInt()
                4 -> batchIndex = reader.readVarint().toInt()
                5 -> batchId = reader.readVarint().toInt()
                else -> reader.skipField(wireType)
            }
        }

        return GoogleMigrationBatch(
            entries = entries,
            version = version,
            batchSize = batchSize,
            batchIndex = batchIndex,
            batchId = batchId
        )
    }

    private fun decodeOtpParameters(bytes: ByteArray): GoogleMigrationEntry? {
        val reader = ProtoReader(bytes)
        var secretBytes = ByteArray(0)
        var rawName = ""
        var rawIssuer = ""
        var algorithm = TotpAlgorithm.SHA1
        var digits = 6
        var isHotp = false
        var counter = 0L

        while (reader.hasRemaining()) {
            val tag = reader.readVarint()
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            when (fieldNumber) {
                1 -> secretBytes = reader.readLengthDelimited()
                2 -> rawName = String(reader.readLengthDelimited(), Charsets.UTF_8).trim()
                3 -> rawIssuer = String(reader.readLengthDelimited(), Charsets.UTF_8).trim()
                4 -> {
                    algorithm = when (reader.readVarint().toInt()) {
                        2 -> TotpAlgorithm.SHA256
                        3 -> TotpAlgorithm.SHA512
                        else -> TotpAlgorithm.SHA1
                    }
                }
                5 -> {
                    digits = when (reader.readVarint().toInt()) {
                        2, 8 -> 8
                        else -> 6
                    }
                }
                6 -> {
                    isHotp = reader.readVarint().toInt() == 1
                }
                7 -> counter = reader.readVarint()
                else -> reader.skipField(wireType)
            }
        }

        if (secretBytes.isEmpty()) return null
        val secretBase32 = TotpEngine.encodeBase32(secretBytes)

        // Google Authenticator 常把 name 存成 "Issuer:account@mail.com"
        val (issuer, account) = if (":" in rawName) {
            val left = rawName.substringBefore(":").trim()
            val right = rawName.substringAfter(":").trim()
            val resolvedIssuer = rawIssuer.ifBlank { left }
            resolvedIssuer to right
        } else {
            rawIssuer to rawName
        }

        val config = TotpConfig(
            secretBase32 = secretBase32,
            issuer = issuer,
            accountName = account,
            digits = digits,
            periodSeconds = 30,
            algorithm = algorithm
        )
        return GoogleMigrationEntry(config = config, isHotp = isHotp, hotpCounter = counter)
    }

    private fun encodeOtpParameters(cfg: TotpConfig): ByteArray {
        val out = ByteArrayOutputStream()
        val secretBytes = TotpEngine.decodeBase32(cfg.secretBase32)
        writeTag(out, 1, 2); writeVarint(out, secretBytes.size.toLong()); out.write(secretBytes)

        val fullName = when {
            cfg.issuer.isNotBlank() && cfg.accountName.isNotBlank() -> "${cfg.issuer}:${cfg.accountName}"
            cfg.accountName.isNotBlank() -> cfg.accountName
            cfg.issuer.isNotBlank() -> cfg.issuer
            else -> "VaultKeep"
        }
        val nameBytes = fullName.toByteArray(Charsets.UTF_8)
        writeTag(out, 2, 2); writeVarint(out, nameBytes.size.toLong()); out.write(nameBytes)

        if (cfg.issuer.isNotBlank()) {
            val issuerBytes = cfg.issuer.toByteArray(Charsets.UTF_8)
            writeTag(out, 3, 2); writeVarint(out, issuerBytes.size.toLong()); out.write(issuerBytes)
        }

        val algoNum = when (cfg.algorithm) {
            TotpAlgorithm.SHA1 -> 1L
            TotpAlgorithm.SHA256 -> 2L
            TotpAlgorithm.SHA512 -> 3L
        }
        writeTag(out, 4, 0); writeVarint(out, algoNum)

        val digitsEnum = if (cfg.digits == 8) 2L else 1L
        writeTag(out, 5, 0); writeVarint(out, digitsEnum)

        writeTag(out, 6, 0); writeVarint(out, 2L) // TOTP
        return out.toByteArray()
    }

    private fun extractDataQueryParam(rawUri: String): String? {
        val query = runCatching { URI(rawUri).rawQuery }.getOrNull()
            ?: rawUri.substringAfter('?', missingDelimiterValue = "")
        if (query.isBlank()) return null
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val key = pair.substring(0, idx).lowercase()
                if (key == "data") {
                    val rawVal = pair.substring(idx + 1)
                    // 兼容复制时 "+" 变成空格的情况
                    val urlDecoded = runCatching {
                        URLDecoder.decode(rawVal, Charsets.UTF_8.name())
                    }.getOrDefault(rawVal)
                    return urlDecoded.replace(' ', '+').trim()
                }
            }
        }
        return null
    }

    private fun decodeBase64Flexible(raw: String): ByteArray {
        val cleaned = raw.replace("\r", "").replace("\n", "").replace(" ", "+")
            .replace('-', '+').replace('_', '/')
        val padded = when (cleaned.length % 4) {
            2 -> "$cleaned=="
            3 -> "$cleaned="
            else -> cleaned
        }
        return Base64.getDecoder().decode(padded)
    }

    private fun writeTag(out: ByteArrayOutputStream, fieldNumber: Int, wireType: Int) {
        writeVarint(out, ((fieldNumber shl 3) or wireType).toLong())
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write((v and 0x7FL).toInt())
                return
            }
            out.write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
    }

    private class ProtoReader(private val data: ByteArray) {
        private var pos = 0

        fun hasRemaining(): Boolean = pos < data.size

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (pos < data.size && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalArgumentException("Protobuf Varint 截断或格式损坏")
        }

        fun readLengthDelimited(): ByteArray {
            val len = readVarint().toInt()
            require(len >= 0 && pos + len <= data.size) { "Protobuf 长度字段越界: len=$len" }
            val slice = data.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        fun skipField(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> {
                    require(pos + 8 <= data.size) { "Protobuf 64-bit 字段越界" }
                    pos += 8
                }
                2 -> readLengthDelimited()
                5 -> {
                    require(pos + 4 <= data.size) { "Protobuf 32-bit 字段越界" }
                    pos += 4
                }
                else -> throw IllegalArgumentException("不支持的 Protobuf wireType: $wireType")
            }
        }
    }
}
