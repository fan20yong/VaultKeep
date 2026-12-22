package com.vaultkeep.core.mail

import kotlinx.serialization.Serializable

/**
 * 邮箱服务商（KDBX 4.1 自定义字段持久化）。
 */
@Serializable
enum class MailboxProvider(val displayName: String) {
    OUTLOOK("Outlook"),
    HOTMAIL("Hotmail"),
    ICLOUD("iCloud"),
    GENERIC_IMAP("其他 IMAP")
}

/**
 * 取件文件夹范围。
 */
@Serializable
enum class MailFolder(val displayName: String) {
    ALL("全部邮件"),
    INBOX("收件箱"),
    JUNK("垃圾邮件")
}

/**
 * 认证方式：微软 OAuth2 双通道 或 标准 IMAP 应用密码。
 */
@Serializable
enum class MailboxAuthType {
    MICROSOFT_OAUTH2,
    IMAP_PASSWORD
}

/**
 * 邮箱账户配置。仅存于加密 KDBX 自定义字段 [com.vaultkeep.core.model.VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG]，
 * 其中 refreshToken / clientId 等敏感串绝不落明文盘。
 */
@Serializable
data class MailboxAccountConfig(
    val provider: MailboxProvider,
    val authType: MailboxAuthType,
    val email: String,
    val clientId: String = "",
    val refreshToken: String = "",
    val imapHost: String = "",
    val imapPort: Int = 993,
    val preferredProtocol: String = "AUTO",
    val aliasFilter: String = ""
)

/**
 * 一封已安全脱敏的邮件（正文为纯文本，验证码已提取）。
 */
@Serializable
data class MailMessage(
    val id: String,
    val folder: MailFolder,
    val subject: String,
    val fromName: String,
    val fromAddress: String,
    val toAddresses: List<String>,
    val receivedAtEpochMillis: Long,
    val receivedAtText: String,
    val snippet: String,
    val bodyText: String,
    val verificationCodes: List<String>,
    val hasVerificationCode: Boolean,
    val isRead: Boolean = true,
    val bodyLoaded: Boolean = true,
    val cachedAtEpochMillis: Long = 0L
) {
    val key: String get() = "${folder.name}:$id"
}

/** A list read can reuse cached rows, a detail read must target one stable ID. */
data class MailReadPlan(
    val summaries: Boolean = false,
    val known: List<MailMessage> = emptyList(),
    val detail: MailMessage? = null
)

enum class MailRouteMode(val label: String) {
    AUTO("自动"), DIRECT("强制直连"), CUSTOM("指定代理");

    companion object {
        fun of(raw: String?): MailRouteMode = when (raw?.trim()?.lowercase()) {
            null, "" -> AUTO
            "none", "direct" -> DIRECT
            else -> CUSTOM
        }
    }
}

/**
 * 单次拉信结果。usedChannel 便于 UI 展示实际生效的通道（Graph API / IMAPS XOAUTH2 / IMAPS LOGIN）。
 */
data class MailFetchResult(
    val success: Boolean,
    val messages: List<MailMessage> = emptyList(),
    val usedChannel: String = "",
    val updatedRefreshToken: String? = null,
    val errorMessage: String? = null,
    val route: String = ""
)

/**
 * 批量解析出的单条账户输入（含原始密码，仅短暂驻留内存）。
 */
data class ParsedMailboxInput(
    val email: String,
    val password: String,
    val config: MailboxAccountConfig,
    val sourceLine: Int
)

/**
 * 批量解析结果：有效账户 + 需要用户关注的友好警告（如裸邮箱必须补 App 专用密码）。
 */
data class MailboxBulkParseResult(
    val accounts: List<ParsedMailboxInput>,
    val warnings: List<String>
)
