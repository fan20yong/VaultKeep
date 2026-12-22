package com.vaultkeep.core.model

import com.vaultkeep.core.mail.MailboxAccountConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/**
 * 一次性恢复码条目：`code` 为明文恢复码，`used`/`usedAtEpochMillis` 记录使用状态。
 * 仅随所属条目的加密 KDBX 自定义字段（[VaultEntry.CUSTOM_FIELD_RECOVERY_CODES]）持久化，绝不落明文盘。
 */
@Serializable
data class RecoveryCodeItem(
    val code: String,
    val used: Boolean = false,
    val usedAtEpochMillis: Long? = null
)

/**
 * 安全改密助手暂存：同一时刻保留旧密码与新密码两份，
 * 一旦守卫发现写入/同步中断，可在下次解锁时据此回滚或续做，崩溃不丢失改密过程。
 * 该对象始终存放在加密 KDBX 自定义字段（[VaultEntry.CUSTOM_FIELD_PENDING_ROTATION]）内。
 */
@Serializable
data class PendingPasswordRotation(
    val oldPassword: String,
    val newPassword: String,
    val startedAtEpochMillis: Long = System.currentTimeMillis(),
    val targetUrl: String = ""
)

/**
 * Passkey 元数据预留模型：WebAuthn 私钥本体交由系统凭据提供者保管，
 * 此处只持久化 RP 身份与凭据标识，打通未来「系统 Passkey ↔ KDBX 条目」的映射格式。
 */
@Serializable
data class PasskeyMetadata(
    val rpId: String,
    val credentialId: String,
    val userName: String = "",
    val displayName: String = "",
    val createdAtEpochMillis: Long = System.currentTimeMillis(),
    val lastUsedAtEpochMillis: Long? = null
)

/**
 * 条目内容解析与确定性摘要工具（纯 Kotlin，Android / Desktop / BridgeServer 三端共享）。
 *
 * 关键约定：
 * 1. [computeContentSha256] 只覆盖「业务内容」字段，刻意忽略 [VaultEntry.lastAccessedEpochMillis]、
 *    [VaultEntry.lastModifiedEpochMillis] 等易变元数据，以及 `vk_pwd_changed_at`、`vk_pending_rotation`
 *    这两个随时间自变的派生字段，保证同一条密码在未被用户真正改动时摘要恒定 —— 这是「单条已同步版本」判定的基石。
 * 2. 所有 JSON 编解码一律 `ignoreUnknownKeys = true`，将来新增字段不会让旧版本读取失败（向后兼容）。
 */
object EntryExtensions {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val RECOVERY_CODES_SERIALIZER = ListSerializer(RecoveryCodeItem.serializer())
    private val PASSKEYS_SERIALIZER = ListSerializer(PasskeyMetadata.serializer())

    /** 内容摘要计算时被刻意忽略的自定义字段键（纯派生/易变，不代表用户编辑行为）。 */
    private val HASH_IGNORED_CUSTOM_FIELDS = setOf(
        VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT,
        VaultEntry.CUSTOM_FIELD_PENDING_ROTATION
    )

    private const val FIELD_SEPARATOR = '\u001F'
    private const val LENGTH_SEPARATOR = '\u001E'
    private const val RECORD_SEPARATOR = '\u001D'
    private const val NULL_MARKER = '\u0000'

    /**
     * 计算单条密码内容的确定性 SHA-256（小写 hex）。
     *
     * 覆盖字段：title / username / password / url / notes / tags / groupUuid / isFavorite /
     * expires / expiryEpochMillis / customFields（按 key 排序）；
     * 忽略字段：全部时间戳（含访问时间与修改时间）、`vk_pwd_changed_at`、`vk_pending_rotation`。
     *
     * 采用「字段名 + 长度前缀 + 内容」的定界拼接，杜绝字段值内包含分隔符时产生的哈希碰撞。
     */
    fun computeContentSha256(entry: VaultEntry): String {
        val builder = StringBuilder(512)
        appendField(builder, "vk-hash-version", "1")
        appendField(builder, "title", entry.title)
        appendField(builder, "username", entry.username)
        appendField(builder, "password", entry.password)
        appendField(builder, "url", entry.url)
        appendField(builder, "notes", entry.notes)
        entry.tags.forEachIndexed { index, tag ->
            appendField(builder, "tag[$index]", tag)
        }
        appendField(builder, "groupUuid", entry.groupUuid)
        appendField(builder, "isFavorite", entry.isFavorite.toString())
        appendField(builder, "expires", entry.expires.toString())
        appendField(builder, "expiryEpochMillis", entry.expiryEpochMillis?.toString())
        // 自定义字段：按 key 升序排序，跳过派生/易变字段
        entry.customFields
            .filterKeys { it !in HASH_IGNORED_CUSTOM_FIELDS }
            .toSortedMap()
            .forEach { (key, value) -> appendField(builder, "cf:$key", value) }

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(builder.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    // ---------------------------------------------------------------------------------------------
    // 一次性恢复码
    // ---------------------------------------------------------------------------------------------

    /** 解析条目上的一次性恢复码清单；兼容非 JSON 的纯文本批量粘贴格式。 */
    fun parseRecoveryCodes(entry: VaultEntry): List<RecoveryCodeItem> {
        val raw = entry.customFields[VaultEntry.CUSTOM_FIELD_RECOVERY_CODES]?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        if (raw.startsWith("[")) {
            val decoded = runCatching { json.decodeFromString(RECOVERY_CODES_SERIALIZER, raw) }.getOrNull()
            if (decoded != null) return normalizeRecoveryCodes(decoded)
        }
        if (raw.startsWith("{")) {
            val single = runCatching { json.decodeFromString(RecoveryCodeItem.serializer(), raw) }.getOrNull()
            if (single != null) return normalizeRecoveryCodes(listOf(single))
        }
        return parseBulkRecoveryCodeLines(raw)
    }

    /** 序列化一次性恢复码清单（写回 [VaultEntry.CUSTOM_FIELD_RECOVERY_CODES]）。 */
    fun encodeRecoveryCodes(items: List<RecoveryCodeItem>): String =
        json.encodeToString(RECOVERY_CODES_SERIALIZER, normalizeRecoveryCodes(items))

    /**
     * 解析用户「整段粘贴」的恢复码文本：按换行 / 空格 / 逗号 / 分号拆分，去除包裹引号与空行，
     * 并按出现顺序去重（大小写敏感，恢复码本身通常为大写分组串）。
     */
    fun parseBulkRecoveryCodeLines(raw: String): List<RecoveryCodeItem> {
        if (raw.isBlank()) return emptyList()
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<RecoveryCodeItem>()
        raw.split(Regex("[\\s,;，、]+"))
            .asSequence()
            .map { it.trim().trim('\'', '"', '`', '[', ']', '(', ')') }
            .filter { it.isNotEmpty() }
            .forEach { code ->
                if (seen.add(code)) {
                    result += RecoveryCodeItem(code = code)
                }
            }
        return result
    }

    /**
     * 返回 `unusedCount to totalCount`：剩余（未使用）恢复码数量与总数，供保存/登录界面提示。
     */
    fun remainingRecoveryCodesCount(entry: VaultEntry): Pair<Int, Int> {
        val items = parseRecoveryCodes(entry)
        val unused = items.count { !it.used }
        return unused to items.size
    }

    // ---------------------------------------------------------------------------------------------
    // 安全改密助手暂存
    // ---------------------------------------------------------------------------------------------

    /** 解析未完成的改密暂存；不存在或格式损坏时返回 null（安全降级为「无暂存」）。 */
    fun parsePendingRotation(entry: VaultEntry): PendingPasswordRotation? {
        val raw = entry.customFields[VaultEntry.CUSTOM_FIELD_PENDING_ROTATION]?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching {
            json.decodeFromString(PendingPasswordRotation.serializer(), raw)
        }.getOrNull()?.takeIf { it.oldPassword.isNotEmpty() || it.newPassword.isNotEmpty() }
    }

    /** 序列化改密暂存（写回 [VaultEntry.CUSTOM_FIELD_PENDING_ROTATION]）。 */
    fun encodePendingRotation(rotation: PendingPasswordRotation): String =
        json.encodeToString(PendingPasswordRotation.serializer(), rotation)

    // ---------------------------------------------------------------------------------------------
    // Passkey 元数据
    // ---------------------------------------------------------------------------------------------

    /** 解析条目上的 Passkey 元数据清单；缺失/损坏时返回空列表。 */
    fun parsePasskeys(entry: VaultEntry): List<PasskeyMetadata> {
        val raw = entry.customFields[VaultEntry.CUSTOM_FIELD_PASSKEYS]?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        if (raw.startsWith("[")) {
            return runCatching { json.decodeFromString(PASSKEYS_SERIALIZER, raw) }.getOrNull().orEmpty()
        }
        if (raw.startsWith("{")) {
            val single = runCatching { json.decodeFromString(PasskeyMetadata.serializer(), raw) }.getOrNull()
            return if (single != null) listOf(single) else emptyList()
        }
        return emptyList()
    }

    /** 序列化 Passkey 元数据清单（写回 [VaultEntry.CUSTOM_FIELD_PASSKEYS]）。 */
    fun encodePasskeys(items: List<PasskeyMetadata>): String =
        json.encodeToString(PASSKEYS_SERIALIZER, items)

    // ---------------------------------------------------------------------------------------------
    // 跨端邮箱取件账户
    // ---------------------------------------------------------------------------------------------

    /** 解析条目上的邮箱取件账户配置；缺失或格式损坏时返回 null（安全降级为「未配置」）。 */
    fun parseMailboxConfig(entry: VaultEntry): MailboxAccountConfig? {
        val raw = entry.customFields[VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG]?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching {
            json.decodeFromString(MailboxAccountConfig.serializer(), raw)
        }.getOrNull()?.takeIf { it.email.isNotBlank() }
    }

    /** 序列化邮箱取件账户配置（写回 [VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG]）。 */
    fun encodeMailboxConfig(config: MailboxAccountConfig): String =
        json.encodeToString(MailboxAccountConfig.serializer(), config)

    // ---------------------------------------------------------------------------------------------
    // 内部工具
    // ---------------------------------------------------------------------------------------------

    private fun appendField(builder: StringBuilder, name: String, value: String?) {
        builder.append(name).append(FIELD_SEPARATOR)
        if (value == null) {
            builder.append(NULL_MARKER)
        } else {
            builder.append(value.length).append(LENGTH_SEPARATOR).append(value)
        }
        builder.append(RECORD_SEPARATOR)
    }

    /** 合并同码重复项（保留首次出现项的状态），并剔除空白恢复码。 */
    private fun normalizeRecoveryCodes(items: List<RecoveryCodeItem>): List<RecoveryCodeItem> {
        if (items.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        val result = ArrayList<RecoveryCodeItem>(items.size)
        for (item in items) {
            val code = item.code.trim()
            if (code.isEmpty()) continue
            if (seen.add(code)) {
                result += item.copy(code = code)
            }
        }
        return result
    }
}
