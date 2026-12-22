package com.vaultkeep.core.crypto

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.pow

enum class TotpAlgorithm(val hmacName: String, val uriValue: String) {
    SHA1("HmacSHA1", "SHA1"),
    SHA256("HmacSHA256", "SHA256"),
    SHA512("HmacSHA512", "SHA512");

    companion object {
        fun fromString(raw: String?): TotpAlgorithm = when (raw?.uppercase()?.trim()) {
            "SHA256", "HMACSHA256" -> SHA256
            "SHA512", "HMACSHA512" -> SHA512
            else -> SHA1
        }
    }
}

data class TotpConfig(
    val secretBase32: String,
    val issuer: String = "",
    val accountName: String = "",
    val digits: Int = 6,
    val periodSeconds: Int = 30,
    val algorithm: TotpAlgorithm = TotpAlgorithm.SHA1
) {
    /**
     * 序列化为 KeePassXC / Google Authenticator 通用标准 otpauth://totp/... URI。
     */
    fun toOtpAuthUri(): String {
        val cleanSecret = secretBase32.replace(" ", "").replace("-", "").uppercase()
        val label = when {
            issuer.isNotBlank() && accountName.isNotBlank() ->
                "${encodePart(issuer)}:${encodePart(accountName)}"
            accountName.isNotBlank() -> encodePart(accountName)
            issuer.isNotBlank() -> encodePart(issuer)
            else -> "VaultKeep"
        }
        val params = mutableListOf("secret=$cleanSecret")
        if (issuer.isNotBlank()) params += "issuer=${encodePart(issuer)}"
        if (algorithm != TotpAlgorithm.SHA1) params += "algorithm=${algorithm.uriValue}"
        if (digits != 6) params += "digits=$digits"
        if (periodSeconds != 30) params += "period=$periodSeconds"
        return "otpauth://totp/$label?${params.joinToString("&")}"
    }

    private fun encodePart(v: String): String =
        URLEncoder.encode(v, Charsets.UTF_8.name()).replace("+", "%20")
}

data class TotpCodeSnapshot(
    val code: String,
    val remainingSeconds: Int,
    val periodSeconds: Int,
    val nextCode: String = "",
    val remainingMillis: Long = remainingSeconds * 1000L
) {
    val progress: Float
        get() = (remainingMillis.toFloat() / (periodSeconds.coerceAtLeast(1) * 1000f)).coerceIn(0f, 1f)

    fun formatted(): String = formatOtpCode(code)

    fun formattedNext(): String = if (nextCode.isBlank()) "" else formatOtpCode(nextCode)

    companion object {
        fun formatOtpCode(raw: String): String = when (raw.length) {
            6 -> "${raw.substring(0, 3)} ${raw.substring(3)}"
            8 -> "${raw.substring(0, 4)} ${raw.substring(4)}"
            else -> raw
        }
    }
}

/**
 * 标准 RFC 6238 (TOTP) / RFC 4226 (HOTP) 动态验证码引擎：
 * - 兼容 KeePassXC / Bitwarden / Google Authenticator / 微软验证器 / 阿里云等全部标准 2FA 密钥；
 * - 支持直接解析 `otpauth://totp/...` 二维码链接，或直接粘贴纯 Base32 密钥。
 */
object TotpEngine {

    /**
     * 解析用户输入：支持完整 `otpauth://totp/...` URI，也支持直接输入纯 Base32 密钥字符串。
     */
    fun parse(rawInput: String, fallbackIssuer: String = "", fallbackAccount: String = ""): TotpConfig? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("otpauth://", ignoreCase = true)) {
            return runCatching {
                val safeUriText = trimmed.replace(" ", "%20")
                val uri = URI(safeUriText)
                if (!uri.host.equals("totp", ignoreCase = true)) return null
                val queryMap = parseQuery(uri.rawQuery.orEmpty())
                val rawSecret = queryMap["secret"]?.trim()?.takeIf { it.isNotBlank() } ?: return null
                val secret = normalizeSecretToBase32(rawSecret, allowBase64Fallback = true) ?: return null

                val rawPath = uri.rawPath.orEmpty().removePrefix("/")
                val decodedLabel = runCatching {
                    URLDecoder.decode(rawPath, Charsets.UTF_8.name())
                }.getOrDefault(rawPath)
                val (labelIssuer, labelAccount) = if (":" in decodedLabel) {
                    decodedLabel.substringBefore(":").trim() to decodedLabel.substringAfter(":").trim()
                } else {
                    "" to decodedLabel.trim()
                }

                val issuer = queryMap["issuer"]?.takeIf { it.isNotBlank() } ?: labelIssuer.ifBlank { fallbackIssuer }
                val account = labelAccount.ifBlank { fallbackAccount }
                val digits = queryMap["digits"]?.toIntOrNull()?.coerceIn(6, 8) ?: 6
                val period = queryMap["period"]?.toIntOrNull()?.coerceIn(10, 120) ?: 30
                val algo = TotpAlgorithm.fromString(queryMap["algorithm"])

                TotpConfig(
                    secretBase32 = secret,
                    issuer = issuer,
                    accountName = account,
                    digits = digits,
                    periodSeconds = period,
                    algorithm = algo
                )
            }.getOrNull()
        }

        // 纯 Base32 密钥模式
        val normalized = normalizeSecretToBase32(trimmed, allowBase64Fallback = false) ?: return null

        return TotpConfig(
            secretBase32 = normalized,
            issuer = fallbackIssuer,
            accountName = fallbackAccount,
            digits = 6,
            periodSeconds = 30,
            algorithm = TotpAlgorithm.SHA1
        )
    }

    /**
     * 规范化存储到 KDBX customFields["otp"] 的标准 URI。
     */
    fun normalizeToUri(rawInput: String, fallbackIssuer: String = "", fallbackAccount: String = ""): String? {
        return parse(rawInput, fallbackIssuer, fallbackAccount)?.toOtpAuthUri()
    }

    fun generate(config: TotpConfig, nowEpochMillis: Long = System.currentTimeMillis()): TotpCodeSnapshot {
        val keyBytes = decodeBase32(config.secretBase32)
        val periodMs = config.periodSeconds.toLong() * 1000L
        val counter = nowEpochMillis / periodMs
        val code = generateHotp(keyBytes, counter, config.digits, config.algorithm)
        val nextCode = generateHotp(keyBytes, counter + 1L, config.digits, config.algorithm)
        val elapsedMs = nowEpochMillis % periodMs
        val remainingMs = (periodMs - elapsedMs).coerceAtLeast(1L)
        val remainingSec = ((remainingMs + 999L) / 1000L).toInt().coerceIn(1, config.periodSeconds)
        return TotpCodeSnapshot(
            code = code,
            remainingSeconds = remainingSec,
            periodSeconds = config.periodSeconds,
            nextCode = nextCode,
            remainingMillis = remainingMs
        )
    }

    /**
     * 将 Base32 密钥规范化（可选兼容微软验证器 8 位账号可能出现的 Base64 密钥并转换为标准 Base32）。
     * 注意：Base32 大小写不敏感（通常全大写或全小写），而 Base64 严格区分大小写；
     * 因此当检测到混合大小写或出现 0/1/8/9/+/ / 等 Base64 专属字符时，优先按 Base64 解码再转 Base32。
     */
    fun normalizeSecretToBase32(rawSecret: String, allowBase64Fallback: Boolean = false): String? {
        val stripped = rawSecret.trim().replace(" ", "").replace("-", "")
        if (stripped.isEmpty()) return null

        val hasMixedCase = stripped.any { it in 'a'..'z' } && stripped.any { it in 'A'..'Z' }
        val hasBase64OnlyChars = stripped.any { it in setOf('0', '1', '8', '9', '+', '/', '_') }

        if (allowBase64Fallback && (hasMixedCase || hasBase64OnlyChars)) {
            val base64Bytes = decodeBase64Flexible(stripped)
            if (base64Bytes != null && base64Bytes.isNotEmpty()) {
                return encodeBase32(base64Bytes)
            }
        }

        val upper = stripped.uppercase().trimEnd('=')
        val base32Candidate = runCatching { decodeBase32(upper) }.getOrNull()
        if (base32Candidate != null && base32Candidate.isNotEmpty()) {
            return upper
        }

        if (allowBase64Fallback) {
            val base64Bytes = decodeBase64Flexible(stripped)
            if (base64Bytes != null && base64Bytes.isNotEmpty()) {
                return encodeBase32(base64Bytes)
            }
        }
        return null
    }

    private fun decodeBase64Flexible(raw: String): ByteArray? = runCatching {
        val normalizedB64 = raw.replace('-', '+').replace('_', '/')
        val padded = when (normalizedB64.length % 4) {
            2 -> "$normalizedB64=="
            3 -> "$normalizedB64="
            else -> normalizedB64
        }
        Base64.getDecoder().decode(padded)
    }.getOrNull()

    /**
     * RFC 4648 标准 Base32 编码（大写无填充，兼容 Google Authenticator / KeePassXC / 2fa.fun）。
     */
    fun encodeBase32(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bitsLeft = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                bitsLeft -= 5
                out.append(alphabet[(buffer shr bitsLeft) and 0x1F])
            }
        }
        if (bitsLeft > 0) {
            out.append(alphabet[(buffer shl (5 - bitsLeft)) and 0x1F])
        }
        return out.toString()
    }

    fun generateFromInput(rawInput: String, nowEpochMillis: Long = System.currentTimeMillis()): TotpCodeSnapshot? {
        val cfg = parse(rawInput) ?: return null
        return generate(cfg, nowEpochMillis)
    }

    /**
     * RFC 4226 HOTP 核心计算（同时支持直接传入原始字节密钥用于 RFC 6238 官方测试向量校验）。
     */
    fun generateHotp(
        secretBytes: ByteArray,
        counter: Long,
        digits: Int = 6,
        algorithm: TotpAlgorithm = TotpAlgorithm.SHA1
    ): String {
        val counterBytes = ByteBuffer.allocate(8).putLong(counter).array()
        val mac = Mac.getInstance(algorithm.hmacName)
        mac.init(SecretKeySpec(secretBytes, algorithm.hmacName))
        val hash = mac.doFinal(counterBytes)

        val offset = hash.last().toInt() and 0x0F
        val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
            ((hash[offset + 1].toInt() and 0xFF) shl 16) or
            ((hash[offset + 2].toInt() and 0xFF) shl 8) or
            (hash[offset + 3].toInt() and 0xFF)

        val modulo = 10.0.pow(digits.toDouble()).toInt()
        val otp = binary % modulo
        return otp.toString().padStart(digits, '0')
    }

    /**
     * RFC 4648 Base32 解码（忽略空格、连字符、末尾 `=` 填充与大小写）。
     */
    fun decodeBase32(input: String): ByteArray {
        val clean = input.uppercase().replace("=", "").replace(" ", "").replace("-", "")
        if (clean.isEmpty()) return ByteArray(0)

        val out = ByteArray((clean.length * 5) / 8)
        var buffer = 0
        var bitsLeft = 0
        var outIndex = 0

        for (ch in clean) {
            val value = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in '2'..'7' -> ch - '2' + 26
                else -> throw IllegalArgumentException("非法 Base32 字符: '$ch'")
            }
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                if (outIndex < out.size) {
                    out[outIndex++] = ((buffer shr bitsLeft) and 0xFF).toByte()
                }
            }
        }
        return if (outIndex == out.size) out else out.copyOf(outIndex)
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val map = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), Charsets.UTF_8.name()).lowercase()
                val v = URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8.name())
                map[k] = v
            }
        }
        return map
    }
}
