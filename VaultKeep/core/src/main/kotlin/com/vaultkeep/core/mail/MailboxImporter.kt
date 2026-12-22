package com.vaultkeep.core.mail

import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.VaultEntry

/**
 * 批量邮箱账户文本解析器。
 *
 * 兼容分隔符：`----` / `---` / `|` / 制表符 / `::`，自动容忍行首 `Outlook:`、
 * `Hotmail:`、`iCloud:`、`IMAP:` 等可选前缀（大小写不敏感），并按小写邮箱去重
 * （同一邮箱保留最后出现的有效行）。裸邮箱不会静默跳过，而是给出可操作的中文提示。
 */
object MailboxImporter {

    // 长分隔符必须排在短分隔符之前，避免 "----" 被 "---" 抢先切分。
    private val SEPARATOR_REGEX = Regex("----|---|\\t|::|\\|")
    private val PREFIX_REGEX = Regex(
        "^\\s*(outlook|hotmail|icloud|imap|microsoft|office365|live|msn)\\s*[:：]\\s*",
        RegexOption.IGNORE_CASE
    )
    private val UUID_REGEX = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    )
    private val EMAIL_REGEX = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$")

    private const val OUTLOOK_IMAP_HOST = "outlook.office365.com"

    fun parseBulk(raw: String): MailboxBulkParseResult {
        val warnings = mutableListOf<String>()
        // LinkedHashMap：覆盖旧值时保持首次插入顺序，最终结果稳定可预测。
        val byEmail = LinkedHashMap<String, ParsedMailboxInput>()

        raw.lines().forEachIndexed { index, originalLine ->
            val line = originalLine.trim()
            if (line.isEmpty()) return@forEachIndexed

            val body = PREFIX_REGEX.replace(line, "").trim()
            val parts = body.split(SEPARATOR_REGEX).map { it.trim() }
            val sourceLine = index + 1
            val email = parts.firstOrNull().orEmpty()
            if (email.isEmpty() || !EMAIL_REGEX.matches(email)) {
                warnings += "第 $sourceLine 行：无法识别邮箱地址「${email.ifBlank { line }}」，已跳过。"
                return@forEachIndexed
            }

            when (parts.size) {
                4 -> {
                    val password = parts[1]
                    val third = parts[2]
                    val fourth = parts[3]
                    val imapPort = fourth.toIntOrNull()
                    val parsed = if (imapPort != null && imapPort in 1..65535 && looksLikeDomain(third)) {
                        // 4 列自定义 IMAP：email----password----imap_host----imap_port
                        ParsedMailboxInput(
                            email = email,
                            password = password,
                            config = MailboxAccountConfig(
                                provider = MailboxProvider.GENERIC_IMAP,
                                authType = MailboxAuthType.IMAP_PASSWORD,
                                email = email,
                                imapHost = third,
                                imapPort = imapPort
                            ),
                            sourceLine = sourceLine
                        )
                    } else {
                        // 4 列 Outlook/Hotmail OAuth2：email----password----client_id----refresh_token
                        ParsedMailboxInput(
                            email = email,
                            password = password,
                            config = MailboxAccountConfig(
                                provider = oauthProviderFor(email),
                                authType = MailboxAuthType.MICROSOFT_OAUTH2,
                                email = email,
                                clientId = third,
                                refreshToken = fourth,
                                imapHost = OUTLOOK_IMAP_HOST,
                                imapPort = 993
                            ),
                            sourceLine = sourceLine
                        )
                    }
                    byEmail[email.lowercase()] = parsed
                }

                2 -> {
                    val password = parts[1]
                    if (password.isEmpty()) {
                        warnings += "第 $sourceLine 行：邮箱「$email」未提供应用专用密码，已跳过。"
                        return@forEachIndexed
                    }
                    // 2 列标准 IMAP：email----app_password
                    val (provider, imapHost) = inferImapProfile(email)
                    if (imapHost.isBlank()) {
                        warnings += "第 $sourceLine 行：域名 ${email.substringAfter('@')} 未内置默认 IMAP 服务器，" +
                            "建议补充为「邮箱----密码----IMAP主机----端口」（如 ${email}----密码----imap.example.com----993）。"
                    }
                    byEmail[email.lowercase()] = ParsedMailboxInput(
                        email = email,
                        password = password,
                        config = MailboxAccountConfig(
                            provider = provider,
                            authType = MailboxAuthType.IMAP_PASSWORD,
                            email = email,
                            imapHost = imapHost,
                            imapPort = 993
                        ),
                        sourceLine = sourceLine
                    )
                }

                1 -> {
                    warnings += "第 $sourceLine 行：邮箱「$email」仅有裸地址，本地独立客户端无法仅凭邮箱地址读取邮件" +
                        "（尤其是 iCloud）。请填写「邮箱----App专用密码」（iCloud 请在 account.apple.com 生成 App 专用密码），" +
                        "或配置主转发邮箱的 IMAP + 别名过滤后重试，本行已跳过。"
                }

                else -> {
                    warnings += "第 $sourceLine 行：列数无法识别（应为 4 列、2 列或单列邮箱），已跳过。"
                }
            }
        }

        return MailboxBulkParseResult(byEmail.values.toList(), warnings)
    }

    /** 第 3 列是否像 IMAP 域名：含点号、非 UUID、仅域名字符。 */
    private fun looksLikeDomain(value: String): Boolean {
        if (value.length < 3 || value.length > 253) return false
        if (!value.contains('.')) return false
        if (UUID_REGEX.matches(value)) return false
        if (value.any { it.isWhitespace() }) return false
        if (!value.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) return false
        return value.any { it.isLetter() } && value.substringAfterLast('.').length >= 2
    }

    /** OAuth2 四列：按域名归类，微软系默认 OUTLOOK。 */
    private fun oauthProviderFor(email: String): MailboxProvider {
        val domain = email.substringAfter('@').lowercase()
        return when {
            domain.startsWith("hotmail.") -> MailboxProvider.HOTMAIL
            domain.startsWith("outlook.") || domain.startsWith("live.") || domain.startsWith("msn.") ->
                MailboxProvider.OUTLOOK
            else -> MailboxProvider.OUTLOOK
        }
    }

    /**
     * 将单条邮箱账号格式化为可无损重新导入的导出行：
     * - 微软 OAuth2（Outlook/Hotmail 等）：`email----password----client-id----refresh-token`
     * - iCloud / 常见内置主机且默认 993 端口：`email----password`
     * - 其他自定义 IMAP：`email----password----imapHost----imapPort`
     */
    fun formatExportLine(
        email: String,
        password: String,
        config: MailboxAccountConfig?
    ): String {
        val cleanEmail = email.trim()
        if (cleanEmail.isEmpty()) return ""
        val cleanPass = password.replace("\r", "").replace("\n", "")
        if (config == null) {
            return if (cleanPass.isNotEmpty()) "$cleanEmail----$cleanPass" else cleanEmail
        }
        val useOAuthFormat = config.authType == MailboxAuthType.MICROSOFT_OAUTH2 ||
            config.clientId.isNotBlank() || config.refreshToken.isNotBlank()
        if (useOAuthFormat) {
            val cleanClientId = config.clientId.trim().replace("\r", "").replace("\n", "")
            val cleanRefresh = config.refreshToken.trim().replace("\r", "").replace("\n", "")
            return "$cleanEmail----$cleanPass----$cleanClientId----$cleanRefresh"
        }
        val cleanHost = config.imapHost.trim().replace("\r", "").replace("\n", "")
        val inferred = inferImapProfile(cleanEmail).second
        return if (cleanHost.isNotBlank() &&
            (!cleanHost.equals(inferred, ignoreCase = true) || config.imapPort != 993)
        ) {
            "$cleanEmail----$cleanPass----$cleanHost----${config.imapPort}"
        } else {
            "$cleanEmail----$cleanPass"
        }
    }

    /** 格式化邮箱导出预览（遮蔽密码与 Refresh Token，避免弹窗默认暴露明文）。 */
    fun formatMaskedExportLine(
        email: String,
        password: String,
        config: MailboxAccountConfig?
    ): String {
        val cleanEmail = email.trim()
        if (cleanEmail.isEmpty()) return ""
        val maskedPass = if (password.isBlank()) "" else "••••••••"
        if (config == null) {
            return if (maskedPass.isNotEmpty()) "$cleanEmail----$maskedPass" else cleanEmail
        }
        val useOAuthFormat = config.authType == MailboxAuthType.MICROSOFT_OAUTH2 ||
            config.clientId.isNotBlank() || config.refreshToken.isNotBlank()
        if (useOAuthFormat) {
            val cleanClientId = config.clientId.trim()
            val maskedRefresh = maskToken(config.refreshToken.trim())
            return "$cleanEmail----$maskedPass----$cleanClientId----$maskedRefresh"
        }
        val cleanHost = config.imapHost.trim()
        val inferred = inferImapProfile(cleanEmail).second
        return if (cleanHost.isNotBlank() &&
            (!cleanHost.equals(inferred, ignoreCase = true) || config.imapPort != 993)
        ) {
            "$cleanEmail----$maskedPass----$cleanHost----${config.imapPort}"
        } else {
            "$cleanEmail----$maskedPass"
        }
    }

    /** 批量导出多条邮箱条目为标准文本（每行一条）。 */
    fun formatExportBulk(entries: List<VaultEntry>): String =
        entries.mapNotNull { entry ->
            val cfg = EntryExtensions.parseMailboxConfig(entry)
            val mail = cfg?.email?.takeIf { it.isNotBlank() } ?: entry.username
            formatExportLine(mail, entry.password, cfg).takeIf { it.isNotBlank() }
        }.joinToString("\n")

    /** 批量脱敏预览文本（每行一条）。 */
    fun formatMaskedExportBulk(entries: List<VaultEntry>): String =
        entries.mapNotNull { entry ->
            val cfg = EntryExtensions.parseMailboxConfig(entry)
            val mail = cfg?.email?.takeIf { it.isNotBlank() } ?: entry.username
            formatMaskedExportLine(mail, entry.password, cfg).takeIf { it.isNotBlank() }
        }.joinToString("\n")

    private fun maskToken(token: String): String {
        if (token.isBlank()) return ""
        if (token.length <= 10) return "••••••"
        return "${token.take(4)}••••••${token.takeLast(4)}"
    }

    /** 两列：按域名推断服务商与默认 IMAP 主机；未知域名留空以便上层提示补充。 */
    private fun inferImapProfile(email: String): Pair<MailboxProvider, String> {
        val domain = email.substringAfter('@').lowercase()
        return when (domain) {
            "icloud.com", "me.com", "mac.com" -> MailboxProvider.ICLOUD to "imap.mail.me.com"
            "qq.com", "foxmail.com" -> MailboxProvider.GENERIC_IMAP to "imap.qq.com"
            "163.com" -> MailboxProvider.GENERIC_IMAP to "imap.163.com"
            "126.com" -> MailboxProvider.GENERIC_IMAP to "imap.126.com"
            "gmail.com" -> MailboxProvider.GENERIC_IMAP to "imap.gmail.com"
            else -> MailboxProvider.GENERIC_IMAP to ""
        }
    }
}
