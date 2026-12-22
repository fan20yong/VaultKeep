package com.vaultkeep.core.crypto

/** Applied only to new secrets, never to unlocking or restoring older data. */
object MasterPasswordPolicy {
    const val MIN_LENGTH = 6
    const val BACKUP_MIN_LENGTH = 12

    fun error(password: String): String? = validate(password, MIN_LENGTH)

    fun backupError(passphrase: String): String? = validate(passphrase, BACKUP_MIN_LENGTH)

    private val common = setOf(
        "password", "password1", "password123", "password1234", "password12345",
        "123456789012", "1234567890123456", "qwertyuiopasdf", "qwertyuiop123", "abcdefghijkl"
    )
    private val sequences = listOf("123456789012", "012345678901", "9876543210", "qwertyuiopas", "abcdefghijkl")

    private fun validate(password: String, minimum: Int): String? {
        val trimmed = password.trim()
        val length = trimmed.codePointCount(0, trimmed.length)
        if (length < minimum) return "请使用至少 ${minimum} 个字符的口令"
        val text = trimmed.lowercase()
        val repeated = (1..(text.length.coerceAtMost(12) / 2)).any { n ->
            text.length % n == 0 && text.take(n).repeat(text.length / n) == text
        }
        if (text.toSet().size < 5 || text in common || repeated ||
            (length < BACKUP_MIN_LENGTH && sequences.any { it.startsWith(text) })) {
            return "请避免常见口令或重复字符，建议使用多个不相关的词"
        }
        return null
    }
}
