package com.vaultkeep.core.crypto

import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 2FA 密钥加密备份编解码器（`.vk2fa`）：
 * - 使用用户自设保护口令 + PBKDF2-HMAC-SHA256 (100,000 次) + AES-256-GCM 加密封装 2FA JSON；
 * - 默认推荐替代明文导出，防止迁移过程中导出文件滞留磁盘或传输渠道造成密钥泄露。
 */
object TotpEncryptedBackupCodec {
    private const val PREFIX = "vaultkeep-2fa-enc://v1/"
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private val random = SecureRandom()

    fun isEncryptedBackup(rawText: String): Boolean =
        rawText.removePrefix("\uFEFF").trim().startsWith(PREFIX)

    fun encryptJson(plainJson: String, passphrase: String): String {
        MasterPasswordPolicy.backupError(passphrase)?.let { throw IllegalArgumentException(it) }
        val salt = ByteArray(SALT_LEN).also { random.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { random.nextBytes(it) }
        val key = deriveKey(passphrase, salt)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))

        val out = ByteArrayOutputStream(SALT_LEN + IV_LEN + ct.size).apply {
            write(salt)
            write(iv)
            write(ct)
        }.toByteArray()
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(out)
    }

    fun decryptToJson(encryptedText: String, passphrase: String): String {
        val clean = encryptedText.removePrefix("\uFEFF").trim()
        require(clean.startsWith(PREFIX)) { "不是有效的 VaultKeep 加密 2FA 备份（.vk2fa）" }
        val payload = Base64.getUrlDecoder().decode(clean.removePrefix(PREFIX))
        require(payload.size > SALT_LEN + IV_LEN + 16) { "加密 2FA 备份数据损坏或不完整" }

        val salt = payload.copyOfRange(0, SALT_LEN)
        val iv = payload.copyOfRange(SALT_LEN, SALT_LEN + IV_LEN)
        val ct = payload.copyOfRange(SALT_LEN + IV_LEN, payload.size)

        val key = deriveKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(ct)
        return String(plain, Charsets.UTF_8)
    }

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, 100_000, 256)
        val keyBytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(keyBytes, "AES")
    }
}
