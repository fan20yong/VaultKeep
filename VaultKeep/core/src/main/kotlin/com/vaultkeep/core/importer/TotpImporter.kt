package com.vaultkeep.core.importer

import com.vaultkeep.core.crypto.TotpAlgorithm
import com.vaultkeep.core.crypto.TotpConfig
import com.vaultkeep.core.crypto.TotpEngine
import com.vaultkeep.core.crypto.TotpMigrationCodec
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.model.VaultGroup
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.util.UUID

/**
 * 来自 Microsoft Authenticator `PhoneFactor` SQLite `accounts` 表的原始行。
 */
data class RawMicrosoftAuthAccount(
    val name: String,
    val username: String,
    val secretKey: String,
    val accountType: Int
)

data class ParsedTotpToken(
    val title: String,
    val accountName: String,
    val config: TotpConfig,
    val sourceHint: String = "",
    val password: String = "",
    val notes: String = ""
) {
    val otpAuthUri: String
        get() = config.toOtpAuthUri()
}

data class TotpParseResult(
    val tokens: List<ParsedTotpToken>,
    val detectedFormat: String,
    val warnings: List<String> = emptyList()
)

data class TotpVaultImportSummary(
    val updatedVault: VaultData,
    val addedNewCount: Int,
    val attachedToExistingCount: Int,
    val skippedDuplicateCount: Int
)

enum class TotpImportDisposition(val label: String) {
    NEW_STANDALONE("新建独立 2FA 条目"),
    ATTACH_TO_EXISTING("挂接到已有同名账号"),
    DUPLICATE_SKIP("库中已有相同密钥（跳过）")
}

data class TotpImportPlanItem(
    val token: ParsedTotpToken,
    val disposition: TotpImportDisposition,
    val matchedEntryUuid: String? = null,
    val matchedEntryLabel: String? = null
)

data class TotpConsistencyMatch(
    val entryUuid: String,
    val title: String,
    val accountName: String,
    val offsetPeriods: Int, // 0 = 当前周期完全一致, -1 = 上一周期, +1 = 下一周期
    val expectedCurrentCode: String
)

@Serializable
private data class ExportedTotpJsonItem(
    val title: String,
    val issuer: String,
    val account: String,
    val secret: String,
    val digits: Int,
    val period: Int,
    val algorithm: String,
    val otpauthUrl: String
)

/**
 * 全格式 2FA (TOTP) 统一解析与导入引擎：
 *
 * 完整参考并原生兼容：
 * 1. `Kuingsmile/decodeGoogleOTP`：Google Authenticator `otpauth-migration://offline?data=...`（二维码或文本）、
 *    以及该工具导出的 JSON / CSV / TXT / URL 文件；
 * 2. `ZeroBlock0/Microsoft-Authenticator-Export`：微软验证器 `PhoneFactor` SQLite `accounts` 表（同时支持第三方 6 位与微软账号 8 位）
 *    以及 `dump.py` 导出的 `output_*.json`（含 `otpauthstr` 字段）；
 * 3. `2fa.fun` 风格纯 Base32 密钥、`名称:密钥` 文本、以及 Aegis / 2FAS / Bitwarden JSON 导出。
 */
object TotpImporter {

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        isLenient = true
    }

    /**
     * 解析来自微软验证器 `PhoneFactor` SQLite 数据库的原始记录。
     */
    fun parseMicrosoftAuthenticatorRows(
        rows: List<RawMicrosoftAuthAccount>,
        includeMicrosoftAccounts: Boolean = true
    ): TotpParseResult {
        val tokens = mutableListOf<ParsedTotpToken>()
        val warnings = mutableListOf<String>()

        for (row in rows) {
            val isMsNative = row.accountType == 1
            if (isMsNative && !includeMicrosoftAccounts) continue
            val rawSecret = row.secretKey.trim()
            if (rawSecret.isEmpty()) continue

            val base32 = TotpEngine.normalizeSecretToBase32(rawSecret, allowBase64Fallback = true)
            if (base32 == null) {
                warnings += "跳过无法解码密钥的账号：${row.name.ifBlank { row.username }}"
                continue
            }

            val issuer = row.name.trim().ifBlank { if (isMsNative) "Microsoft" else "Microsoft Authenticator" }
            val account = row.username.trim()
            val digits = if (isMsNative) 8 else 6

            val cfg = TotpConfig(
                secretBase32 = base32,
                issuer = issuer,
                accountName = account,
                digits = digits,
                periodSeconds = 30,
                algorithm = TotpAlgorithm.SHA1
            )
            tokens += ParsedTotpToken(
                title = issuer.ifBlank { account.ifBlank { "2FA 令牌" } },
                accountName = account,
                config = cfg,
                sourceHint = if (isMsNative) "Microsoft Authenticator (8位微软账号)" else "Microsoft Authenticator"
            )
        }

        return TotpParseResult(
            tokens = deduplicateParsed(tokens),
            detectedFormat = "Microsoft Authenticator SQLite (PhoneFactor)",
            warnings = warnings
        )
    }

    /**
     * 智能自动识别并解析任意 2FA 文本或文件内容：
     * 支持 JSON / CSV / `otpauth-migration://` / `otpauth://` / `decodeGoogleOTP` 文本 / 纯 Base32 密钥。
     */
    fun parseFlexibleInput(rawText: String): TotpParseResult {
        val clean = rawText.removePrefix("\uFEFF").trim()
        if (clean.isEmpty()) {
            return TotpParseResult(emptyList(), "空内容", listOf("输入内容为空"))
        }

        // 1. JSON 格式（Microsoft-Authenticator-Export / decodeGoogleOTP / Aegis / 2FAS / Bitwarden）
        if (clean.startsWith("{") || clean.startsWith("[")) {
            val jsonRes = runCatching { parseJsonContent(clean) }.getOrNull()
            if (jsonRes != null && jsonRes.tokens.isNotEmpty()) {
                return jsonRes
            }
        }

        // 2. CSV 格式（含 decodeGoogleOTP 的 Issuer,Name,Secret,Type,Counter,URL 表头）
        val firstLineLower = clean.lineSequence().firstOrNull()?.lowercase().orEmpty()
        if ("," in firstLineLower && ("secret" in firstLineLower || "otpauth" in firstLineLower || "login_totp" in firstLineLower)) {
            val csvRes = runCatching { parseCsvContent(clean) }.getOrNull()
            if (csvRes != null && csvRes.tokens.isNotEmpty()) {
                return csvRes
            }
        }

        // 3. 逐行扫描：Google 迁移码、标准 otpauth://、decodeGoogleOTP 文本输出、或纯 Base32 密钥
        val tokens = mutableListOf<ParsedTotpToken>()
        val warnings = mutableListOf<String>()
        var sawMigration = false
        var sawOtpAuth = false
        var sawDelimitedCredential = false
        var sawRawSecret = false

        val lines = clean.lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("---") }
        for (line in lines) {
            // 兼容 decodeGoogleOTP 的 "url: otpauth://..." 前缀
            val cleanedLine = line
                .removePrefix("url:").removePrefix("URL:")
                .removePrefix("uri:").removePrefix("URI:")
                .trim()

            // 忽略 decodeGoogleOTP TXT 文件中伴随的元信息行（由后面的 url: 行承载完整信息）
            val lower = line.lowercase()
            if (lower.startsWith("issuer:") || lower.startsWith("name:") ||
                lower.startsWith("secret:") || lower.startsWith("type:") || lower.startsWith("counter:")
            ) {
                continue
            }

            if (TotpMigrationCodec.isMigrationUri(cleanedLine)) {
                sawMigration = true
                runCatching { TotpMigrationCodec.decodeMigrationUri(cleanedLine) }
                    .onSuccess { batch ->
                        batch.entries.forEach { entry ->
                            if (entry.isHotp) {
                                warnings += "条目「${entry.config.issuer.ifBlank { entry.config.accountName }}」为 HOTP 计数器模式，已跳过（VaultKeep 仅支持基于时间的 TOTP）"
                            } else {
                                val title = entry.config.issuer.ifBlank { entry.config.accountName }.ifBlank { "Google 迁移 2FA" }
                                tokens += ParsedTotpToken(
                                    title = title,
                                    accountName = entry.config.accountName,
                                    config = entry.config,
                                    sourceHint = "Google Authenticator 迁移码"
                                )
                            }
                        }
                    }
                    .onFailure { err ->
                        warnings += "Google 迁移码解析失败：${err.message}"
                    }
                continue
            }

            if (cleanedLine.startsWith("otpauth://", ignoreCase = true)) {
                sawOtpAuth = true
                val cfg = TotpEngine.parse(cleanedLine)
                if (cfg != null) {
                    val title = cfg.issuer.ifBlank { cfg.accountName }.ifBlank { "2FA 令牌" }
                    tokens += ParsedTotpToken(
                        title = title,
                        accountName = cfg.accountName,
                        config = cfg,
                        sourceHint = "otpauth URI"
                    )
                } else {
                    warnings += "跳过无法解析的 otpauth 链接：${cleanedLine.take(48)}"
                }
                continue
            }

            // 尝试 "账号---密码----2FA" / "名称:密钥" / "名称,密钥" 或纯 Base32 密钥（类 2fa.fun 输入）
            val parsedManual = parseManualSecretLine(cleanedLine)
            if (parsedManual != null) {
                if (parsedManual.sourceHint.contains("组合行")) {
                    sawDelimitedCredential = true
                } else {
                    sawRawSecret = true
                }
                tokens += parsedManual
            } else if (lines.size <= 5) {
                warnings += "无法识别内容：${cleanedLine.take(40)}"
            }
        }

        val format = when {
            sawMigration && !sawOtpAuth -> "Google Authenticator 迁移码 (otpauth-migration)"
            sawMigration && sawOtpAuth -> "Google 迁移码 + 标准 otpauth URI"
            sawOtpAuth -> "标准 otpauth:// URI 列表"
            sawDelimitedCredential && !sawRawSecret -> "账号-密码-2FA 组合行格式"
            sawDelimitedCredential && sawRawSecret -> "账号-密码-2FA 组合行 + Base32 密钥"
            sawRawSecret -> "纯 Base32 密钥（类 2fa.fun 格式）"
            else -> "未知格式"
        }

        return TotpParseResult(
            tokens = deduplicateParsed(tokens),
            detectedFormat = format,
            warnings = warnings
        )
    }

    private val MULTI_DASH_DELIMITER = Regex("\\s*-{3,}\\s*")
    private val PIPE_DELIMITER = Regex("\\s*\\|\\s*")
    private val STRICT_BASE32_SECRET_PATTERN = Regex("^[A-Za-z2-7=\\s]{16,}$")

    private fun parseManualSecretLine(line: String): ParsedTotpToken? {
        // 1. 先尝试整行作为纯 Base32 密钥（例如 JBSW Y3DP EHPK 3PXP）
        val directCfg = TotpEngine.parse(line)
        if (directCfg != null && directCfg.secretBase32.length >= 8) {
            return ParsedTotpToken(
                title = "2FA 令牌",
                accountName = "",
                config = directCfg,
                sourceHint = "Base32 密钥"
            )
        }

        // 2. 尝试 "账号---密码----2FA" / "服务----账号----密码----2FA" / "账号|密码|2FA" / "账号\t密码\t2FA" 多段组合格式
        val delimited = parseDelimitedCredentialTotpLine(line)
        if (delimited != null) return delimited

        // 3. 再尝试 "服务名:密钥" / "服务名：密钥" / "服务名,密钥" / "服务名\t密钥"
        val separators = listOf("\t", ",", "：", ":")
        for (sep in separators) {
            if (sep in line) {
                val left = line.substringBefore(sep).trim()
                val right = line.substringAfter(sep).trim()
                val cfg = TotpEngine.parse(right, fallbackIssuer = left)
                if (cfg != null && cfg.secretBase32.length >= 8) {
                    return ParsedTotpToken(
                        title = left.ifBlank { "2FA 令牌" },
                        accountName = "",
                        config = cfg,
                        sourceHint = "手动密钥"
                    )
                }
            }
        }
        return null
    }

    /**
     * 解析常见批量账号组合行：
     * - `账号----密码----2FA密钥`（如 `demo.user@icloud.com----DemoPass#2026----JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP`）
     * - `账号---密码----2FA密钥`（任意 3 个及以上连续短横线混合分隔，避免误切密码中的单个 `-` 或 `--`）
     * - `服务名----账号----密码----2FA密钥` 或末尾附带额外备注/辅助邮箱列
     * - `账号|密码|2FA密钥` 或 Tab 分隔的 3+ 列格式
     */
    private fun parseDelimitedCredentialTotpLine(line: String): ParsedTotpToken? {
        val rawParts: List<String> = when {
            MULTI_DASH_DELIMITER.containsMatchIn(line) -> line.split(MULTI_DASH_DELIMITER)
            line.count { it == '|' } >= 2 -> line.split(PIPE_DELIMITER)
            line.count { it == '\t' } >= 2 -> line.split('\t')
            else -> return null
        }.map { it.trim() }

        if (rawParts.size < 2 || rawParts.all { it.isEmpty() }) return null

        // 定位 2FA 密钥所在列：优先 otpauth://，否则从右向左寻找长度 >= 16 的严格 Base32 密钥列（次选 >= 8 且全大写 Base32）
        val secretIdx = rawParts.indexOfFirst { it.startsWith("otpauth://", ignoreCase = true) }
            .takeIf { it >= 0 }
            ?: (rawParts.lastIndex downTo 1).firstOrNull { idx ->
                val col = rawParts[idx]
                isLikelyTotpSecretColumn(col, minLen = 16)
            }
            ?: (rawParts.lastIndex downTo 1).firstOrNull { idx ->
                val col = rawParts[idx]
                isLikelyTotpSecretColumn(col, minLen = 8) && col == col.uppercase()
            }
            ?: return null

        val secretCol = rawParts[secretIdx]
        val beforeSecret = rawParts.subList(0, secretIdx).filter { it.isNotEmpty() }
        val afterSecret = if (secretIdx + 1 < rawParts.size) {
            rawParts.subList(secretIdx + 1, rawParts.size).filter { it.isNotEmpty() }
        } else {
            emptyList()
        }

        val (explicitTitle, account, password) = when (beforeSecret.size) {
            0 -> Triple("", "", "")
            1 -> Triple("", beforeSecret[0], "")
            2 -> Triple("", beforeSecret[0], beforeSecret[1])
            else -> Triple(beforeSecret[0], beforeSecret[1], beforeSecret[2])
        }

        val extraLeadingNotes = if (beforeSecret.size > 3) beforeSecret.drop(3) else emptyList()
        val extraNotesList = extraLeadingNotes + afterSecret
        val extraNotes = if (extraNotesList.isNotEmpty()) {
            "附加信息：${extraNotesList.joinToString(" | ")}"
        } else {
            ""
        }

        val inferredTitle = explicitTitle.ifBlank { inferTitleFromAccount(account) }.ifBlank { "2FA 令牌" }
        val cfg = TotpEngine.parse(
            secretCol,
            fallbackIssuer = inferredTitle,
            fallbackAccount = account
        ) ?: return null
        if (cfg.secretBase32.length < 8) return null

        return ParsedTotpToken(
            title = cfg.issuer.ifBlank { inferredTitle },
            accountName = cfg.accountName.ifBlank { account },
            config = cfg,
            sourceHint = if (password.isNotEmpty()) "账号-密码-2FA 组合行" else "账号-2FA 组合行",
            password = password,
            notes = extraNotes
        )
    }

    private fun isLikelyTotpSecretColumn(col: String, minLen: Int): Boolean {
        if (col.length < minLen) return false
        if ("@" in col || "://" in col || "." in col) return false
        if (!STRICT_BASE32_SECRET_PATTERN.matches(col) && col.length >= 16) return false
        val cfg = TotpEngine.parse(col) ?: return false
        return cfg.secretBase32.length >= minLen
    }

    private fun inferTitleFromAccount(account: String): String {
        val clean = account.trim()
        if (clean.isEmpty()) return ""
        val domain = clean.substringAfter("@", "").lowercase()
        if (domain.isBlank()) return clean
        return when {
            domain == "icloud.com" || domain == "me.com" || domain == "mac.com" -> "iCloud"
            domain == "gmail.com" || domain == "googlemail.com" -> "Google"
            domain == "outlook.com" || domain == "hotmail.com" || domain == "live.com" || domain == "msn.com" -> "Microsoft"
            domain == "yahoo.com" || domain.startsWith("yahoo.") -> "Yahoo"
            domain == "proton.me" || domain == "protonmail.com" -> "Proton"
            domain == "qq.com" -> "QQ"
            domain == "163.com" || domain == "126.com" -> "网易邮箱"
            else -> domain
        }
    }

    private fun parseJsonContent(rawJson: String): TotpParseResult {
        val root = json.parseToJsonElement(rawJson)
        val tokens = mutableListOf<ParsedTotpToken>()
        val warnings = mutableListOf<String>()
        var format = "2FA JSON"

        when (root) {
            is JsonArray -> {
                // 可能是 ZeroBlock0/Microsoft-Authenticator-Export JSON（含 otpauthstr）
                // 或 Kuingsmile/decodeGoogleOTP JSON（含 issuer/name/secret/url）
                // 或 VaultKeep 自己导出的 JSON（含 otpauthUrl）
                for (elem in root) {
                    val obj = elem as? JsonObject ?: continue
                    val otpAuthStr = obj.str("otpauthstr")
                    val decodeGoogleUrl = obj.str("url")
                    val vkUrl = obj.str("otpauthUrl")
                    when {
                        !otpAuthStr.isNullOrBlank() -> {
                            format = "Microsoft-Authenticator-Export JSON"
                            val fallbackName = obj.str("name").orEmpty()
                            TotpEngine.parse(otpAuthStr, fallbackIssuer = fallbackName)?.let { cfg ->
                                tokens += ParsedTotpToken(
                                    title = fallbackName.ifBlank { cfg.issuer }.ifBlank { cfg.accountName }.ifBlank { "2FA" },
                                    accountName = cfg.accountName,
                                    config = cfg,
                                    sourceHint = "Microsoft Authenticator Export"
                                )
                            }
                        }
                        !decodeGoogleUrl.isNullOrBlank() || !obj.str("secret").isNullOrBlank() -> {
                            format = if (!vkUrl.isNullOrBlank()) "VaultKeep 2FA JSON" else "decodeGoogleOTP / 通用 2FA JSON"
                            val urlToUse = vkUrl ?: decodeGoogleUrl
                            val issuer = obj.str("issuer").orEmpty()
                            val name = obj.str("name") ?: obj.str("account") ?: obj.str("title") ?: ""
                            val type = obj.str("type").orEmpty()
                            if (type.equals("HOTP", ignoreCase = true)) {
                                warnings += "跳过 HOTP 条目：${issuer.ifBlank { name }}"
                                continue
                            }
                            val cfg = if (!urlToUse.isNullOrBlank()) {
                                TotpEngine.parse(urlToUse, fallbackIssuer = issuer, fallbackAccount = name)
                            } else {
                                val sec = obj.str("secret")?.let { TotpEngine.normalizeSecretToBase32(it, true) }
                                sec?.let {
                                    TotpConfig(
                                        secretBase32 = it,
                                        issuer = issuer,
                                        accountName = name,
                                        digits = obj.intVal("digits") ?: 6,
                                        periodSeconds = obj.intVal("period") ?: 30,
                                        algorithm = TotpAlgorithm.fromString(obj.str("algorithm") ?: obj.str("algo"))
                                    )
                                }
                            }
                            if (cfg != null) {
                                val title = obj.str("title")?.takeIf { it.isNotBlank() }
                                    ?: cfg.issuer.ifBlank { cfg.accountName }.ifBlank { "2FA 令牌" }
                                tokens += ParsedTotpToken(title, cfg.accountName, cfg, format)
                            }
                        }
                    }
                }
            }

            is JsonObject -> {
                // 1. Aegis JSON: { "db": { "entries": [...] } }
                val aegisEntries = (root["db"] as? JsonObject)?.get("entries") as? JsonArray
                if (aegisEntries != null) {
                    format = "Aegis Authenticator JSON"
                    for (elem in aegisEntries) {
                        val obj = elem as? JsonObject ?: continue
                        val type = obj.str("type").orEmpty()
                        if (type.isNotBlank() && !type.equals("totp", ignoreCase = true)) continue
                        val info = obj["info"] as? JsonObject ?: continue
                        val secret = info.str("secret")?.let { TotpEngine.normalizeSecretToBase32(it, true) } ?: continue
                        val issuer = obj.str("issuer").orEmpty()
                        val account = obj.str("name").orEmpty()
                        val cfg = TotpConfig(
                            secretBase32 = secret,
                            issuer = issuer,
                            accountName = account,
                            digits = info.intVal("digits") ?: 6,
                            periodSeconds = info.intVal("period") ?: 30,
                            algorithm = TotpAlgorithm.fromString(info.str("algo"))
                        )
                        tokens += ParsedTotpToken(issuer.ifBlank { account }.ifBlank { "Aegis 2FA" }, account, cfg, "Aegis")
                    }
                }

                // 2. 2FAS JSON: { "services": [...] }
                val twoFasServices = root["services"] as? JsonArray
                if (twoFasServices != null) {
                    format = "2FAS Authenticator JSON"
                    for (elem in twoFasServices) {
                        val obj = elem as? JsonObject ?: continue
                        val secret = obj.str("secret")?.let { TotpEngine.normalizeSecretToBase32(it, true) } ?: continue
                        val otp = obj["otp"] as? JsonObject
                        val issuer = otp?.str("issuer")?.takeIf { it.isNotBlank() } ?: obj.str("name").orEmpty()
                        val account = otp?.str("account").orEmpty()
                        val cfg = TotpConfig(
                            secretBase32 = secret,
                            issuer = issuer,
                            accountName = account,
                            digits = otp?.intVal("digits") ?: 6,
                            periodSeconds = otp?.intVal("period") ?: 30,
                            algorithm = TotpAlgorithm.fromString(otp?.str("algorithm"))
                        )
                        tokens += ParsedTotpToken(issuer.ifBlank { account }.ifBlank { "2FAS" }, account, cfg, "2FAS")
                    }
                }

                // 3. Bitwarden JSON: { "items": [...] }
                val bwItems = root["items"] as? JsonArray
                if (bwItems != null) {
                    format = "Bitwarden JSON"
                    for (elem in bwItems) {
                        val obj = elem as? JsonObject ?: continue
                        val login = obj["login"] as? JsonObject ?: continue
                        val rawTotp = login.str("totp")?.takeIf { it.isNotBlank() } ?: continue
                        val title = obj.str("name").orEmpty()
                        val username = login.str("username").orEmpty()
                        TotpEngine.parse(rawTotp, fallbackIssuer = title, fallbackAccount = username)?.let { cfg ->
                            tokens += ParsedTotpToken(title.ifBlank { cfg.issuer }.ifBlank { "Bitwarden 2FA" }, username.ifBlank { cfg.accountName }, cfg, "Bitwarden")
                        }
                    }
                }
            }

            else -> Unit
        }

        return TotpParseResult(deduplicateParsed(tokens), format, warnings)
    }

    private fun parseCsvContent(rawCsv: String): TotpParseResult {
        val rows = BrowserCsvImporter.parseCsvRows(rawCsv)
        if (rows.size < 2) return TotpParseResult(emptyList(), "CSV", listOf("CSV 无有效数据行"))

        val headers = rows.first().map { it.trim().lowercase() }
        val issuerIdx = headers.indexOf("issuer").takeIf { it >= 0 } ?: headers.indexOf("title")
        val nameIdx = headers.indexOf("name").takeIf { it >= 0 } ?: headers.indexOf("account").takeIf { it >= 0 } ?: headers.indexOf("login_username")
        val secretIdx = headers.indexOf("secret").takeIf { it >= 0 } ?: headers.indexOf("totp").takeIf { it >= 0 } ?: headers.indexOf("login_totp")
        val urlIdx = headers.indexOf("url").takeIf { it >= 0 } ?: headers.indexOf("uri").takeIf { it >= 0 } ?: headers.indexOf("otpauth")
        val typeIdx = headers.indexOf("type")

        val tokens = mutableListOf<ParsedTotpToken>()
        val warnings = mutableListOf<String>()
        for (row in rows.drop(1)) {
            if (row.all { it.isBlank() }) continue
            val type = row.getOrNull(typeIdx)?.trim().orEmpty()
            if (type.equals("HOTP", ignoreCase = true)) {
                warnings += "跳过 HOTP 行：${row.getOrNull(issuerIdx).orEmpty()}"
                continue
            }
            val issuer = row.getOrNull(issuerIdx)?.trim().orEmpty()
            val name = row.getOrNull(nameIdx)?.trim().orEmpty()
            val secret = row.getOrNull(secretIdx)?.trim().orEmpty()
            val url = row.getOrNull(urlIdx)?.trim().orEmpty()

            val cfg = when {
                url.startsWith("otpauth://", ignoreCase = true) ->
                    TotpEngine.parse(url, fallbackIssuer = issuer, fallbackAccount = name)
                secret.isNotBlank() ->
                    TotpEngine.parse(secret, fallbackIssuer = issuer, fallbackAccount = name)
                else -> null
            }
            if (cfg != null) {
                val title = issuer.ifBlank { cfg.issuer }.ifBlank { name }.ifBlank { "2FA 令牌" }
                tokens += ParsedTotpToken(title, cfg.accountName.ifBlank { name }, cfg, "CSV 导入")
            }
        }
        val fmt = if ("issuer" in headers && "secret" in headers && "url" in headers) {
            "decodeGoogleOTP CSV"
        } else {
            "2FA CSV"
        }
        return TotpParseResult(deduplicateParsed(tokens), fmt, warnings)
    }

    /**
     * 将解析出的 2FA 令牌批量加密写入 KDBX 密码库：
     * - 自动按 Base32 密钥去重，避免重复导入；
     * - 若开启 attachToMatchingEntries 且已有同标题/同账号条目尚无 2FA，则自动挂接到该账号下；
     * - 其余独立令牌存入「2FA 验证器」分组并打上 `2FA` 标签。
     */
    fun importTokensIntoVault(
        tokens: List<ParsedTotpToken>,
        currentVault: VaultData,
        attachToMatchingEntries: Boolean = true
    ): TotpVaultImportSummary {
        if (tokens.isEmpty()) {
            return TotpVaultImportSummary(currentVault, 0, 0, 0)
        }
        val now = System.currentTimeMillis()
        val recycleUuids = currentVault.recycleBinGroupUuids()
        val mutableGroups = currentVault.groups.toMutableList()
        val mutableEntries = currentVault.entries.toMutableList()

        val existingSecrets = mutableEntries
            .filter { it.groupUuid !in recycleUuids }
            .mapNotNull { it.totpUri?.let { uri -> TotpEngine.parse(uri)?.secretBase32 } }
            .toMutableSet()

        fun ensureAuthenticatorGroupUuid(): String {
            val groupName = "2FA 验证器"
            val existing = mutableGroups.firstOrNull {
                !it.isRecycleBin && it.uuid !in recycleUuids && it.name == groupName
            }
            if (existing != null) return existing.uuid
            val created = VaultGroup(
                uuid = UUID.randomUUID().toString(),
                name = groupName,
                parentUuid = currentVault.rootGroupUuid,
                lastModifiedEpochMillis = now
            )
            mutableGroups += created
            return created.uuid
        }

        var addedNew = 0
        var attached = 0
        var skippedDup = 0

        for (token in tokens) {
            val secret = token.config.secretBase32
            if (secret in existingSecrets) {
                skippedDup++
                continue
            }

            val otpUri = token.otpAuthUri
            var wasAttached = false

            if (attachToMatchingEntries && token.title.isNotBlank() && token.accountName.isNotBlank()) {
                // 严格匹配：仅当标题精确一致且非空账号名精确一致，且命中唯一候选时才自动挂接，防止同服务多账号错绑
                val matches = mutableEntries.indices.filter { idx ->
                    val e = mutableEntries[idx]
                    val active = e.groupUuid !in recycleUuids
                    active && !e.hasTotp &&
                        e.title.equals(token.title, ignoreCase = true) &&
                        e.username.equals(token.accountName, ignoreCase = true)
                }
                if (matches.size == 1) {
                    val matchIdx = matches.single()
                    val existing = mutableEntries[matchIdx]
                    val newCustom = existing.customFields.toMutableMap().apply {
                        put("otp", otpUri)
                        remove("TOTP")
                        if (existing.password.isEmpty() && token.password.isNotEmpty()) {
                            put(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT, now.toString())
                        }
                    }
                    val mergedNotes = listOf(existing.notes, token.notes)
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct()
                        .joinToString("\n")
                    mutableEntries[matchIdx] = existing.copy(
                        password = existing.password.ifEmpty { token.password },
                        notes = mergedNotes,
                        customFields = newCustom,
                        lastModifiedEpochMillis = now,
                        history = (listOf(existing.toHistoryItem()) + existing.history).take(20)
                    )
                    existingSecrets += secret
                    attached++
                    wasAttached = true
                }
            }

            if (!wasAttached) {
                val groupUuid = ensureAuthenticatorGroupUuid()
                val customFields = linkedMapOf("otp" to otpUri)
                if (token.password.isNotEmpty()) {
                    customFields[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT] = now.toString()
                }
                val combinedNotes = buildList {
                    if (token.notes.isNotBlank()) add(token.notes.trim())
                    if (token.sourceHint.isNotBlank()) add("导入来源：${token.sourceHint}")
                }.joinToString("\n")
                val newEntry = VaultEntry(
                    uuid = UUID.randomUUID().toString(),
                    groupUuid = groupUuid,
                    title = token.title.ifBlank { "2FA 令牌" },
                    username = token.accountName,
                    password = token.password,
                    url = "",
                    notes = combinedNotes,
                    tags = listOf("2FA"),
                    customFields = customFields,
                    createdEpochMillis = now,
                    lastModifiedEpochMillis = now,
                    lastAccessedEpochMillis = now
                )
                mutableEntries += newEntry
                existingSecrets += secret
                addedNew++
            }
        }

        val updatedVault = if (addedNew > 0 || attached > 0) {
            currentVault.copy(
                metadata = currentVault.metadata.copy(lastModifiedEpochMillis = now),
                groups = mutableGroups,
                entries = mutableEntries
            )
        } else {
            currentVault
        }

        return TotpVaultImportSummary(
            updatedVault = updatedVault,
            addedNewCount = addedNew,
            attachedToExistingCount = attached,
            skippedDuplicateCount = skippedDup
        )
    }

    fun exportVaultTotpAsUriLines(vault: VaultData): String {
        return vault.activeEntries()
            .mapNotNull { entry ->
                entry.totpUri?.let { TotpEngine.parse(it, fallbackIssuer = entry.title, fallbackAccount = entry.username) }
            }
            .joinToString("\n") { it.toOtpAuthUri() }
    }

    /**
     * 预演每条待导入 2FA 的去向（重复跳过 / 精确挂接到某账号 / 新建独立令牌），供导入前逐条核对确认。
     * 同步追踪批次内已占用的目标账号 UUID 与已规划密钥，确保预览计划与实际落盘 100% 一致（B12）。
     */
    fun planImportPreview(
        tokens: List<ParsedTotpToken>,
        currentVault: VaultData,
        attachToMatchingEntries: Boolean = true
    ): List<TotpImportPlanItem> {
        val active = currentVault.activeEntries()
        val plannedSecrets = active
            .mapNotNull { it.totpUri?.let { uri -> TotpEngine.parse(uri)?.secretBase32 } }
            .toMutableSet()
        val claimedEntryUuids = mutableSetOf<String>()

        return tokens.map { token ->
            val secret = token.config.secretBase32
            if (secret in plannedSecrets) {
                TotpImportPlanItem(token, TotpImportDisposition.DUPLICATE_SKIP)
            } else if (attachToMatchingEntries && token.title.isNotBlank() && token.accountName.isNotBlank()) {
                val matches = active.filter { e ->
                    !e.hasTotp &&
                        e.uuid !in claimedEntryUuids &&
                        e.title.equals(token.title, ignoreCase = true) &&
                        e.username.equals(token.accountName, ignoreCase = true)
                }
                if (matches.size == 1) {
                    val m = matches.single()
                    claimedEntryUuids += m.uuid
                    plannedSecrets += secret
                    TotpImportPlanItem(
                        token = token,
                        disposition = TotpImportDisposition.ATTACH_TO_EXISTING,
                        matchedEntryUuid = m.uuid,
                        matchedEntryLabel = "${m.title}（${m.username}）"
                    )
                } else {
                    plannedSecrets += secret
                    TotpImportPlanItem(token, TotpImportDisposition.NEW_STANDALONE)
                }
            } else {
                plannedSecrets += secret
                TotpImportPlanItem(token, TotpImportDisposition.NEW_STANDALONE)
            }
        }
    }

    /**
     * 迁移一致性核对工具：输入旧验证器当前显示的 6/8 位动态码，在当前库全部 2FA 中检查匹配项（支持 ±1 周期容差提示）。
     */
    fun verifyMigratedCodeConsistency(
        vault: VaultData,
        observedCode: String,
        nowEpochMillis: Long = System.currentTimeMillis()
    ): List<TotpConsistencyMatch> {
        val cleanCode = observedCode.filter { it.isDigit() }
        if (cleanCode.length !in 6..8) return emptyList()
        val matches = mutableListOf<TotpConsistencyMatch>()
        for (entry in vault.activeEntries()) {
            val uri = entry.totpUri ?: continue
            val cfg = TotpEngine.parse(uri, fallbackIssuer = entry.title, fallbackAccount = entry.username) ?: continue
            val periodMs = cfg.periodSeconds * 1000L
            val curSnap = TotpEngine.generate(cfg, nowEpochMillis)
            val offsets = listOf(0, -1, 1)
            for (off in offsets) {
                val snap = if (off == 0) curSnap else TotpEngine.generate(cfg, nowEpochMillis + off * periodMs)
                if (snap.code == cleanCode) {
                    matches += TotpConsistencyMatch(
                        entryUuid = entry.uuid,
                        title = entry.title.ifBlank { cfg.issuer },
                        accountName = entry.username.ifBlank { cfg.accountName },
                        offsetPeriods = off,
                        expectedCurrentCode = curSnap.formatted()
                    )
                    break
                }
            }
        }
        return matches.sortedBy { kotlin.math.abs(it.offsetPeriods) }
    }

    fun exportVaultTotpAsJson(vault: VaultData): String {
        val items = vault.activeEntries().mapNotNull { entry ->
            val cfg = entry.totpUri?.let {
                TotpEngine.parse(it, fallbackIssuer = entry.title, fallbackAccount = entry.username)
            } ?: return@mapNotNull null
            ExportedTotpJsonItem(
                title = entry.title,
                issuer = cfg.issuer.ifBlank { entry.title },
                account = cfg.accountName.ifBlank { entry.username },
                secret = cfg.secretBase32,
                digits = cfg.digits,
                period = cfg.periodSeconds,
                algorithm = cfg.algorithm.uriValue,
                otpauthUrl = cfg.toOtpAuthUri()
            )
        }
        return json.encodeToString(items)
    }

    private fun deduplicateParsed(items: List<ParsedTotpToken>): List<ParsedTotpToken> {
        val seen = linkedSetOf<String>()
        return items.filter { seen.add(it.config.secretBase32) }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()

    private fun JsonObject.intVal(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull
}
