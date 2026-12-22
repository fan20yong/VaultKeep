package com.vaultkeep.core.mail

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale

/**
 * 解析结果：邮件头部元数据 + 安全脱敏后的纯文本正文。
 */
data class ParsedMimeMessage(
    val subject: String,
    val fromName: String,
    val fromAddress: String,
    val toAddresses: List<String>,
    val receivedAtEpochMillis: Long,
    val receivedAtText: String,
    val bodyText: String
)

/**
 * 纯 Kotlin RFC 5322 原始邮件解析器：RFC 2047 头部解码、multipart 递归、
 * base64 / quoted-printable 解码与 RFC 2822 日期解析；HTML 正文统一走安全脱敏。
 */
object MimeMessageParser {

    private val RFC2047_REGEX = Regex("=\\?([^?]+)\\?([bBqQ])\\?([^?]*)\\?=")
    private val DATE_PATTERNS = listOf(
        "EEE, d MMM yyyy HH:mm:ss Z",
        "EEE, dd MMM yyyy HH:mm:ss Z",
        "d MMM yyyy HH:mm:ss Z",
        "dd MMM yyyy HH:mm:ss Z",
        "EEE, d MMM yyyy HH:mm:ss zzz",
        "yyyy-MM-dd'T'HH:mm:ssXXX"
    )
    private val LOCAL_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        .withZone(ZoneId.systemDefault())

    fun parse(raw: String): ParsedMimeMessage {
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        val split = normalized.indexOf("\n\n")
        val headerBlock: String
        val body: String
        if (split >= 0) {
            headerBlock = normalized.substring(0, split)
            body = normalized.substring(split + 2)
        } else {
            headerBlock = normalized
            body = ""
        }

        val headers = parseHeaders(headerBlock)
        val subject = decodeRfc2047(headers["subject"]?.firstOrNull().orEmpty())
        val fromHeader = decodeRfc2047(headers["from"]?.firstOrNull().orEmpty())
        val toHeader = decodeRfc2047(headers["to"]?.firstOrNull().orEmpty())
        val (fromName, fromAddress) = parseAddressList(fromHeader).firstOrNull()
            ?: ("" to fromHeader.trim())
        val toAddresses = parseAddressList(toHeader).map { it.second }.filter { it.isNotBlank() }
        val (epochMillis, readableDate) = parseDate(headers["date"]?.firstOrNull().orEmpty())

        val (plainText, htmlText) = extractBodies(headers, body)
        val bodyText = plainText.trim().takeIf { it.isNotBlank() } ?: stripHtmlToSafeText(htmlText)

        return ParsedMimeMessage(
            subject = subject,
            fromName = fromName,
            fromAddress = fromAddress,
            toAddresses = toAddresses,
            receivedAtEpochMillis = epochMillis,
            receivedAtText = readableDate,
            bodyText = bodyText
        )
    }

    // ---------------------------------------------------------------------------------------------
    // RFC 2047 / 地址 / 日期
    // ---------------------------------------------------------------------------------------------

    /** 解码相邻多段编码词（含其间的折叠空白），未知字符集回退 UTF-8。 */
    fun decodeRfc2047(input: String): String {
        if (!input.contains("=?")) return input
        val collapsed = input.replace(Regex("(?<=\\?=)\\s+(?==\\?)"), "")
        return RFC2047_REGEX.replace(collapsed) { match ->
            val charset = safeCharset(match.groupValues[1])
            val payload = match.groupValues[3]
            val bytes = if (match.groupValues[2].equals("B", ignoreCase = true)) {
                runCatching { Base64.getDecoder().decode(payload) }
                    .getOrDefault(payload.toByteArray(Charsets.UTF_8))
            } else {
                decodeQuotedPrintable(payload.replace('_', ' ').toByteArray(Charsets.ISO_8859_1))
            }
            String(bytes, charset)
        }
    }

    private fun parseHeaders(headerBlock: String): Map<String, List<String>> {
        val unfolded = mutableListOf<String>()
        for (line in headerBlock.lines()) {
            if ((line.startsWith(' ') || line.startsWith('\t')) && unfolded.isNotEmpty()) {
                unfolded[unfolded.size - 1] += " " + line.trim()
            } else if (line.isNotBlank()) {
                unfolded += line
            }
        }
        val result = linkedMapOf<String, MutableList<String>>()
        for (line in unfolded) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val key = line.substring(0, idx).trim().lowercase()
            result.getOrPut(key) { mutableListOf() } += line.substring(idx + 1).trim()
        }
        return result
    }

    /** 拆分 To/From 地址列表，尊重引号与尖括号内的逗号。返回 (显示名, 地址)。 */
    private fun parseAddressList(header: String): List<Pair<String, String>> {
        if (header.isBlank()) return emptyList()
        val result = mutableListOf<Pair<String, String>>()
        val sb = StringBuilder()
        var inQuote = false
        var inAngle = false
        var escaped = false
        for (ch in header) {
            when {
                escaped -> { sb.append(ch); escaped = false }
                ch == '\\' && inQuote -> { sb.append(ch); escaped = true }
                ch == '"' -> { inQuote = !inQuote; sb.append(ch) }
                ch == '<' -> { inAngle = true; sb.append(ch) }
                ch == '>' -> { inAngle = false; sb.append(ch) }
                ch == ',' && !inQuote && !inAngle -> {
                    result += parseSingleAddress(sb.toString().trim())
                    sb.setLength(0)
                }
                else -> sb.append(ch)
            }
        }
        if (sb.isNotBlank()) result += parseSingleAddress(sb.toString().trim())
        return result
    }

    private fun parseSingleAddress(raw: String): Pair<String, String> {
        val value = raw.trim()
        val lt = value.indexOf('<')
        val gt = value.indexOf('>', lt + 1)
        if (lt >= 0 && gt > lt) {
            val address = value.substring(lt + 1, gt).trim()
            val name = value.substring(0, lt).trim().trim('"').trim()
            return name to address
        }
        return "" to value.trim('"', '<', '>')
    }

    private fun parseDate(raw: String): Pair<Long, String> {
        val cleaned = raw.trim().replace(Regex("\\s*\\([^)]*\\)$"), "")
        var instant: Instant? = if (cleaned.isNotBlank()) {
            runCatching { ZonedDateTime.parse(cleaned, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
        } else null

        if (instant == null && cleaned.isNotBlank()) {
            for (pattern in DATE_PATTERNS) {
                val formatter = DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH)
                val parsed = runCatching { OffsetDateTime.parse(cleaned, formatter).toInstant() }.getOrNull()
                    ?: runCatching { ZonedDateTime.parse(cleaned, formatter).toInstant() }.getOrNull()
                if (parsed != null) { instant = parsed; break }
            }
        }

        val millis = instant?.toEpochMilli() ?: System.currentTimeMillis()
        return millis to LOCAL_DATE_FORMAT.format(Instant.ofEpochMilli(millis))
    }

    // ---------------------------------------------------------------------------------------------
    // MIME 树遍历
    // ---------------------------------------------------------------------------------------------

    /** 返回 (纯文本累积, HTML 累积)；正文优先 text/plain。 */
    private fun extractBodies(headers: Map<String, List<String>>, body: String): Pair<String, String> {
        val contentTypeHeader = headers["content-type"]?.firstOrNull().orEmpty()
        val (mime, params) = if (contentTypeHeader.isBlank()) {
            "text/plain" to emptyMap()
        } else {
            parseContentType(contentTypeHeader)
        }
        val cte = headers["content-transfer-encoding"]?.firstOrNull().orEmpty()
        val disposition = headers["content-disposition"]?.firstOrNull().orEmpty()
        if (disposition.contains("attachment", ignoreCase = true)) return "" to ""

        if (mime.startsWith("multipart/")) {
            val boundary = params["boundary"].orEmpty()
            if (boundary.isBlank()) return "" to ""
            val plain = StringBuilder()
            val html = StringBuilder()
            for (segment in splitMultipart(body, boundary)) {
                val split = segment.indexOf("\n\n")
                val partHeaders = parseHeaders(if (split >= 0) segment.substring(0, split) else segment)
                val partBody = if (split >= 0) segment.substring(split + 2) else ""
                val (p, h) = extractBodies(partHeaders, partBody)
                if (p.isNotBlank()) {
                    if (plain.isNotEmpty()) plain.append('\n')
                    plain.append(p)
                }
                if (h.isNotBlank()) {
                    if (html.isNotEmpty()) html.append('\n')
                    html.append(h)
                }
            }
            return plain.toString() to html.toString()
        }

        return when (mime) {
            "text/plain" -> decodeText(body, cte, params["charset"]) to ""
            "text/html" -> "" to decodeText(body, cte, params["charset"])
            else -> "" to ""
        }
    }

    private fun parseContentType(header: String): Pair<String, Map<String, String>> {
        val parts = splitSemicolons(header)
        val mime = parts.first().trim().lowercase()
        val params = linkedMapOf<String, String>()
        for (part in parts.drop(1)) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val key = part.substring(0, idx).trim().lowercase()
            var value = part.substring(idx + 1).trim()
            if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
                value = value.substring(1, value.length - 1)
                    .replace("\\\"", "\"").replace("\\\\", "\\")
            }
            params[key] = value
        }
        return mime to params
    }

    private fun splitSemicolons(value: String): List<String> {
        val parts = mutableListOf<String>()
        val sb = StringBuilder()
        var quoted = false
        var escaped = false
        for (ch in value) {
            when {
                escaped -> { sb.append(ch); escaped = false }
                ch == '\\' && quoted -> { sb.append(ch); escaped = true }
                ch == '"' -> { quoted = !quoted; sb.append(ch) }
                ch == ';' && !quoted -> { parts += sb.toString(); sb.setLength(0) }
                else -> sb.append(ch)
            }
        }
        parts += sb.toString()
        return parts
    }

    private fun splitMultipart(body: String, boundary: String): List<String> {
        val delimiter = "--$boundary"
        val segments = mutableListOf<String>()
        var current: StringBuilder? = null
        for (line in body.lines()) {
            val trimmed = line.trim()
            if (trimmed == delimiter || trimmed == "$delimiter--") {
                current?.let { segments += it.toString().trimStart('\n') }
                current = if (trimmed == "$delimiter--") null else StringBuilder()
                if (trimmed == "$delimiter--") break
            } else if (current != null) {
                current.append(line).append('\n')
            }
        }
        current?.let { segments += it.toString().trimStart('\n') }
        return segments
    }

    private fun decodeText(raw: String, cte: String, charsetName: String?): String {
        val charset = safeCharset(charsetName)
        val bytes = when (cte.trim().lowercase()) {
            "base64" -> runCatching { Base64.getMimeDecoder().decode(raw) }
                .getOrDefault(raw.toByteArray(charset))
            "quoted-printable" -> decodeQuotedPrintable(raw.toByteArray(Charsets.ISO_8859_1))
            else -> if (raw.all { it.code <= 0xFF }) raw.toByteArray(Charsets.ISO_8859_1) else raw.toByteArray(charset)
        }
        return String(bytes, charset)
    }

    private fun safeCharset(name: String?): Charset {
        val raw = name?.trim()?.trim('"').orEmpty()
        if (raw.isBlank()) return Charsets.UTF_8
        return runCatching { Charset.forName(raw) }.getOrDefault(Charsets.UTF_8)
    }

    private fun decodeQuotedPrintable(input: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < input.size) {
            val b = input[i].toInt() and 0xFF
            if (b == 0x3D) { // '='
                if (i + 2 < input.size && input[i + 1] == 13.toByte() && input[i + 2] == 10.toByte()) {
                    i += 3
                    continue
                }
                if (i + 1 < input.size && input[i + 1] == 10.toByte()) {
                    i += 2
                    continue
                }
                if (i + 2 < input.size) {
                    val hex = String(input, i + 1, 2, Charsets.US_ASCII)
                    val value = hex.toIntOrNull(16)
                    if (value != null) {
                        out.write(value)
                        i += 3
                        continue
                    }
                }
                out.write(b)
                i++
            } else {
                out.write(b)
                i++
            }
        }
        return out.toByteArray()
    }

    // ---------------------------------------------------------------------------------------------
    // HTML 安全脱敏（Graph API 的 HTML 正文共用）
    // ---------------------------------------------------------------------------------------------

    /**
     * 彻底移除 script/style/head/img（绝不保留远程追踪像素）与所有 HTML 标签，
     * 保留 br/p/div/tr/li 等换行结构，解码常见 HTML 实体并压缩多余空行。
     */
    fun stripHtmlToSafeText(html: String): String {
        if (html.isBlank()) return ""
        var text = html
        text = Regex("(?is)<script\\b[^>]*>.*?</script\\s*>").replace(text, "")
        text = Regex("(?is)<style\\b[^>]*>.*?</style\\s*>").replace(text, "")
        text = Regex("(?is)<head\\b[^>]*>.*?</head\\s*>").replace(text, "")
        text = Regex("(?s)<!--.*?-->").replace(text, "")
        text = Regex("(?is)<img\\b[^>]*>").replace(text, "")
        text = Regex("(?i)<br\\s*/?>").replace(text, "\n")
        text = Regex(
            "(?i)</?(?:p|div|tr|li|h[1-6]|table|ul|ol|hr|blockquote|section|article|header|footer)\\b[^>]*>"
        ).replace(text, "\n")
        text = Regex("(?s)<[^>]*>").replace(text, "")
        text = decodeHtmlEntities(text)
        text = text.replace('\u00a0', ' ')
        text = Regex("[ \\t]+").replace(text, " ")
        text = text.lines().joinToString("\n") { it.trimEnd() }
        text = Regex("\n{3,}").replace(text, "\n\n")
        return text.trim()
    }

    private fun decodeHtmlEntities(input: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < input.length) {
            if (input[i] == '&') {
                val semi = input.indexOf(';', i + 1)
                if (semi in (i + 2)..(i + 34)) {
                    val name = input.substring(i + 1, semi)
                    val decoded = decodedEntity(name)
                    if (decoded != null) {
                        sb.append(decoded)
                        i = semi + 1
                        continue
                    }
                }
            }
            sb.append(input[i])
            i++
        }
        return sb.toString()
    }

    private fun decodedEntity(name: String): String? = when {
        name.equals("nbsp", ignoreCase = true) -> "\u00a0"
        name.equals("amp", ignoreCase = true) -> "&"
        name.equals("lt", ignoreCase = true) -> "<"
        name.equals("gt", ignoreCase = true) -> ">"
        name.equals("quot", ignoreCase = true) -> "\""
        name.equals("apos", ignoreCase = true) -> "'"
        name.equals("#39", ignoreCase = true) -> "'"
        name.startsWith("#x", ignoreCase = true) ->
            name.substring(2).toIntOrNull(16)?.let(::codePointToString)
        name.startsWith("#") -> name.substring(1).toIntOrNull(10)?.let(::codePointToString)
        else -> null
    }

    private fun codePointToString(codePoint: Int): String? = runCatching {
        StringBuilder().appendCodePoint(codePoint).toString()
    }.getOrNull()
}
