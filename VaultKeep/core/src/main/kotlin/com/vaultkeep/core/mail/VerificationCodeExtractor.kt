package com.vaultkeep.core.mail

import kotlin.math.abs

/**
 * 邮件验证码提取器：从主题 + 安全纯文本正文中智能抽取验证码。
 *
 * - 4–8 位纯数字码；明确验证码关键词后的 6 位字母数字混合码（同时含字母与数字）。
 * - 上下文加权：紧邻中英文验证码关键词的候选置信度更高，排在最前。
 * - 严格过滤年份、时间戳、日期、十六进制颜色、URL 数字、订单号/手机号等误判。
 */
object VerificationCodeExtractor {

    private val TOKEN_REGEX = Regex("\\b[A-Za-z0-9]{4,8}\\b")
    private val KEYWORD_REGEX = Regex(
        "(验证码|动态码|校验码|安全代码|登录码|确认码|一次性密码|" +
            "verification\\s*code|security\\s*code|passcode|one[- ]?time|otp|pin|2fa|" +
            "code\\s*(?:is|为|:|：))",
        RegexOption.IGNORE_CASE
    )
    private val NEGATIVE_CONTEXT_REGEX = Regex(
        "(订单号?|单号|流水号|交易号|编号|序号|手机号?|电话号码?|phone|mobile|身份证)",
        RegexOption.IGNORE_CASE
    )
    private val DATE8_REGEX = Regex("^(19|20)\\d{2}(0[1-9]|1[0-2])(0[1-9]|[12]\\d|3[01])$")

    private data class Candidate(val value: String, val start: Int, val length: Int, val score: Int)

    /** 从主题与正文联合提取（正文应已由 MimeMessageParser 安全脱敏为纯文本）。 */
    fun extract(subject: String, body: String): List<String> = extract("$subject\n$body")

    /** 从任意文本提取。 */
    fun extract(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val candidates = mutableListOf<Candidate>()

        for (match in TOKEN_REGEX.findAll(text)) {
            val token = match.value
            val start = match.range.first
            val end = match.range.last + 1
            when {
                token.all { it.isDigit() } -> {
                    val length = token.length
                    if (length !in 4..8) continue
                    if (isHardExcluded(text, token, start, length)) continue
                    candidates += Candidate(token, start, length, keywordScore(text, start, end))
                }

                token.length == 6 && token.any { it.isLetter() } && token.any { it.isDigit() } -> {
                    val score = keywordScore(text, start, end)
                    if (score <= 0) continue
                    candidates += Candidate(token, start, 6, score)
                }
            }
        }

        return candidates
            .sortedWith(
                compareByDescending<Candidate> { it.score }
                    .thenBy { abs(it.length - 6) }
                    .thenBy { it.start }
            )
            .distinctBy { it.value.lowercase() }
            .map { it.value }
    }

    /** 关键词在前（紧邻）权重最高，其次关键词在后。 */
    private fun keywordScore(text: String, start: Int, end: Int): Int {
        val before = text.substring(maxOf(0, start - 40), start)
        val after = text.substring(end, minOf(text.length, end + 24))
        return when {
            KEYWORD_REGEX.containsMatchIn(before) -> 2
            KEYWORD_REGEX.containsMatchIn(after) -> 1
            else -> 0
        }
    }

    /** 硬性误判过滤（与关键词无关，命中即丢弃）。 */
    private fun isHardExcluded(text: String, token: String, start: Int, length: Int): Boolean {
        // 十六进制颜色，如 #123456 / #AABBCC（后者本就不是纯数字，不会被候选化）。
        if (start > 0 && (text[start - 1] == '#' || text[start - 1] == '＃')) return true
        // URL 中的数字路径 / 查询值。
        if (isInsideUrl(text, start)) return true

        val hasKeyword = keywordScore(text, start, start + length) > 0
        // 订单号 / 手机号等长编号的邻近上下文。
        val negativeWindow = text.substring(maxOf(0, start - 16), start)
        if (!hasKeyword && NEGATIVE_CONTEXT_REGEX.containsMatchIn(negativeWindow)) return true
        // 年份（1990–2099）。
        if (length == 4 && !hasKeyword) {
            val year = token.toIntOrNull()
            if (year != null && year in 1990..2099) return true
        }
        // YYYYMMDD 形式的日期。
        if (length == 8 && !hasKeyword && DATE8_REGEX.matches(token)) return true
        // 形如 12:34:56 的时间戳：任一侧紧贴「数字:」时不是独立验证码。
        val leftIsTimePart = start >= 2 && text[start - 1] == ':' && text[start - 2].isDigit()
        val rightIsTimePart = start + length < text.length && text[start + length] == ':' &&
            text.getOrNull(start + length + 1)?.isDigit() == true
        if (!hasKeyword && (leftIsTimePart || rightIsTimePart)) return true
        return false
    }

    /** 向前扫描至最近空白，判断候选是否位于 URL 片段内。 */
    private fun isInsideUrl(text: String, start: Int): Boolean {
        var i = start - 1
        while (i >= 0 && !text[i].isWhitespace()) i--
        val segment = text.substring(i + 1, start)
        return segment.contains("://") || segment.startsWith("www.") ||
            segment.contains(".com/") || segment.contains(".cn/") || segment.contains(".net/")
    }
}
