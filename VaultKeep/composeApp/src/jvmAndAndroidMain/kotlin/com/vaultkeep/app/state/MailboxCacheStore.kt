package com.vaultkeep.app.state

import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.core.mail.MailMessage
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class MailboxCachedAccount(
    val messages: List<MailMessage> = emptyList(),
    val channel: String = "",
    val lastFetchedAtEpochMillis: Long = 0L,
    val route: String = "",
    val email: String = ""
)

@Serializable
data class MailboxCacheSnapshot(
    val byMailboxUuid: Map<String, MailboxCachedAccount> = emptyMap()
)

/**
 * 邮箱取件结果本地加密缓存：
 * - 按密码库档案隔离存放在 `mail_cache/<profileId>.enc`；
 * - 全文使用平台 AES-256-GCM 密钥（[PlatformBridge.protectLocalSecret]）加密落盘，
 *   fail-closed 绝不写明文邮件到磁盘；
 * - 锁库时内存照常清空，重新解锁后自动恢复上次拉取结果，避免每次切回都重复联网。
 */
class MailboxCacheStore(
    private val cacheDir: File,
    private val platformBridge: PlatformBridge
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun cacheFile(profileKey: String): File {
        val safeName = profileKey.trim().ifBlank { "vp_default" }
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(cacheDir, "$safeName.enc")
    }

    @Synchronized
    fun load(
        profileKey: String, activeMailboxUuids: Set<String>, days: Int = 7,
        now: Long = System.currentTimeMillis()
    ): MailboxCacheSnapshot {
        val file = cacheFile(profileKey)
        if (!file.exists()) return MailboxCacheSnapshot()
        if (days <= 0) {
            clear(profileKey)
            return MailboxCacheSnapshot()
        }
        return runCatching {
            val cipherText = file.readText(Charsets.UTF_8).trim()
            if (!cipherText.startsWith("enc:v1:")) return MailboxCacheSnapshot()
            val plainJson = platformBridge.unprotectLocalSecret(cipherText)
            if (plainJson.isBlank() || plainJson.startsWith("enc:v1:")) return MailboxCacheSnapshot()
            val decoded = json.decodeFromString<MailboxCacheSnapshot>(plainJson)
            val cutoff = now - days.coerceIn(1, 365) * 86_400_000L
            val pruned = decoded.byMailboxUuid.filter { (uuid, account) ->
                uuid in activeMailboxUuids && account.lastFetchedAtEpochMillis > cutoff
            }.mapValues { (_, account) ->
                account.copy(messages = account.messages.filter {
                    (it.cachedAtEpochMillis.takeIf { stamp -> stamp > 0 } ?: account.lastFetchedAtEpochMillis) > cutoff
                })
            }
            MailboxCacheSnapshot(pruned).also { if (decoded != it) save(profileKey, it) }
        }.getOrElse { MailboxCacheSnapshot() }
    }

    @Synchronized
    fun save(profileKey: String, snapshot: MailboxCacheSnapshot): Boolean {
        val file = cacheFile(profileKey)
        if (snapshot.byMailboxUuid.isEmpty()) {
            return clear(profileKey)
        }
        return runCatching {
            cacheDir.mkdirs()
            val rawJson = json.encodeToString(snapshot)
            val encrypted = platformBridge.protectLocalSecret(rawJson)
            // Fail-closed：若本机加密保护失败返回了明文，拒绝落盘，绝不写明文邮件
            if (encrypted.isBlank() || !encrypted.startsWith("enc:v1:")) {
                return false
            }
            val tmp = File(cacheDir, "${file.name}.tmp")
            tmp.writeText(encrypted, Charsets.UTF_8)
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        }.getOrElse { false }
    }

    @Synchronized
    fun clear(profileKey: String): Boolean = runCatching {
        val file = cacheFile(profileKey)
        val temp = File(cacheDir, "${file.name}.tmp")
        (!file.exists() || file.delete()) && (!temp.exists() || temp.delete())
    }.getOrDefault(false)

    // Reserve on the UI thread, then serialize only the newest snapshot on IO.
    private val versions = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun reserve(key: String): Long = versions.merge(key, 1L) { last, _ -> last + 1 }!!

    @Synchronized
    fun saveLatest(key: String, version: Long, snapshot: MailboxCacheSnapshot): Boolean =
        versions[key] != version || save(key, snapshot)
}
