package com.vaultkeep.app.security

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 生产级 Android 生物识别快速解锁管理器：
 * - 使用 Android Keystore 生成受硬件保护的 AES-256-GCM 密钥；
 * - 强制开启 setUserAuthenticationRequired(true) 与 setInvalidatedByBiometricEnrollment(true)；
 * - 通过 BiometricPrompt.CryptoObject 将生物识别与硬件加解密原子绑定，避免仅靠布尔回调被绕过；
 * - 指纹仅用于本机快速解锁，绝不参与跨设备加密（换机仍凭主密码+密钥文件恢复）。
 */
class BiometricKeystoreManager(private val activity: FragmentActivity) {
    private val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        private const val PREFS_NAME = "vaultkeep_biometric_prefs"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val AUTHENTICATORS = BiometricManager.Authenticators.BIOMETRIC_STRONG

        fun isBiometricAvailable(context: Context): Boolean {
            val manager = BiometricManager.from(context)
            return manager.canAuthenticate(AUTHENTICATORS) == BiometricManager.BIOMETRIC_SUCCESS
        }

        fun hasEnrolledKey(context: Context, vaultPath: String): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val id = computeVaultKeyId(vaultPath)
            return prefs.contains("${id}_ct") && prefs.contains("${id}_iv")
        }

        private fun computeVaultKeyId(vaultPath: String): String {
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(vaultPath.toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(it) }
            return "vaultkeep_bio_$hash"
        }
    }

    fun isBiometricAvailable(): Boolean = isBiometricAvailable(activity)

    fun hasEnrolledKey(vaultPath: String): Boolean {
        val id = computeVaultKeyId(vaultPath)
        return prefs.contains("${id}_ct") && prefs.contains("${id}_iv")
    }

    fun clearEnrolledKey(vaultPath: String) {
        val id = vaultKeyId(vaultPath)
        prefs.edit()
            .remove("${id}_ct")
            .remove("${id}_iv")
            .apply()
        runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            if (ks.containsAlias(id)) ks.deleteEntry(id)
        }
    }

    fun enroll(
        vaultPath: String,
        masterPassword: String,
        onResult: (Boolean, String) -> Unit
    ) {
        if (!isBiometricAvailable()) {
            onResult(false, "当前设备未启用强生物识别（指纹/强人脸）")
            return
        }

        val id = vaultKeyId(vaultPath)
        val cipher = try {
            val key = createFreshKey(id)
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.ENCRYPT_MODE, key)
            }
        } catch (e: Exception) {
            onResult(false, "初始化硬件密钥失败：${e.message}")
            return
        }

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("开启生物识别快速解锁")
            .setSubtitle("验证指纹以使用 Android Keystore 硬件加密保护本机快速解锁凭据")
            .setNegativeButtonText("取消")
            .setAllowedAuthenticators(AUTHENTICATORS)
            .build()

        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val authedCipher = result.cryptoObject?.cipher
                    if (authedCipher == null) {
                        onResult(false, "未获取到硬件加密会话")
                        return
                    }
                    try {
                        val encrypted = authedCipher.doFinal(masterPassword.toByteArray(Charsets.UTF_8))
                        val iv = authedCipher.iv
                        prefs.edit()
                            .putString("${id}_ct", Base64.encodeToString(encrypted, Base64.NO_WRAP))
                            .putString("${id}_iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                            .apply()
                        onResult(true, "生物识别快速解锁已开启")
                    } catch (e: Exception) {
                        onResult(false, "加密存储失败：${e.message}")
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onResult(false, errString.toString())
                }
            }
        )

        activity.runOnUiThread {
            prompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(cipher))
        }
    }

    fun authenticate(
        vaultPath: String,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (!hasEnrolledKey(vaultPath)) {
            onError("尚未为此密码库开启生物识别解锁")
            return
        }

        val id = vaultKeyId(vaultPath)
        val ctBase64 = prefs.getString("${id}_ct", null)
        val ivBase64 = prefs.getString("${id}_iv", null)
        if (ctBase64 == null || ivBase64 == null) {
            onError("生物识别凭据已失效，请使用主密码解锁")
            return
        }

        val encryptedBytes = Base64.decode(ctBase64, Base64.NO_WRAP)
        val ivBytes = Base64.decode(ivBase64, Base64.NO_WRAP)

        val cipher = try {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val key = ks.getKey(id, null) as? SecretKey
                ?: run {
                    clearEnrolledKey(vaultPath)
                    onError("硬件密钥已不存在，请用主密码解锁后重新开启")
                    return
                }
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, ivBytes))
            }
        } catch (_: KeyPermanentlyInvalidatedException) {
            clearEnrolledKey(vaultPath)
            onError("检测到系统已变更生物识别信息，为保安全已重置指纹解锁，请输入主密码")
            return
        } catch (e: Exception) {
            onError("准备生物识别解密失败：${e.message}")
            return
        }

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("指纹解锁 VaultKeep")
            .setSubtitle("验证身份以解密当前密码库")
            .setNegativeButtonText("改用主密码")
            .setAllowedAuthenticators(AUTHENTICATORS)
            .build()

        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val authedCipher = result.cryptoObject?.cipher
                    if (authedCipher == null) {
                        onError("未能获取解密会话")
                        return
                    }
                    try {
                        val plainBytes = authedCipher.doFinal(encryptedBytes)
                        val password = String(plainBytes, Charsets.UTF_8)
                        plainBytes.fill(0)
                        onSuccess(password)
                    } catch (e: Exception) {
                        onError("生物识别解密失败：${e.message}")
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onError(errString.toString())
                }
            }
        )

        activity.runOnUiThread {
            prompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(cipher))
        }
    }

    private fun createFreshKey(alias: String): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (ks.containsAlias(alias)) {
            ks.deleteEntry(alias)
        }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(-1)
        }

        keyGenerator.init(builder.build())
        return keyGenerator.generateKey()
    }

    private fun vaultKeyId(vaultPath: String): String = computeVaultKeyId(vaultPath)
}
