package com.vaultkeep.app.autofill

import android.content.Context
import android.service.autofill.Dataset
import android.service.autofill.FillResponse
import android.service.autofill.SaveInfo
import android.view.autofill.AutofillId
import android.view.autofill.AutofillValue
import android.widget.RemoteViews
import com.vaultkeep.app.platform.InMemorySessionVault
import com.vaultkeep.app.state.AppPreferences
import com.vaultkeep.core.autofill.SiteRule
import com.vaultkeep.core.autofill.SiteRuleEngine
import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.model.VaultGroup
import com.vaultkeep.core.sync.SyncBaselineStore
import com.vaultkeep.core.sync.SyncCoordinator
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class ActiveVaultHint(
    val vaultFile: File,
    val keyFile: File?,
    val missingKeyFileName: String? = null,
    val profileId: String,
    val autoLockSeconds: Int
)

/**
 * 进程内存待自动保存令牌仓库（D02 加固）：
 * - 绝不把用户刚输入的明文密码放进 Intent / PendingIntent Extras（防系统 IPC 日志/转储泄露）；
 * - 绑定签发时的目标库与密钥文件规范路径，切库后拒绝写入错误库；
 * - 使用单调时钟（System.nanoTime）+ 后台定时主动清理，到期即自动焚毁；
 * - 显式原子状态机 PENDING -> COMMITTING(claimToken, claimedAtMillis) -> 落盘成功后移除：
 *   1. `peek` 只读核验（供解锁前校验主密码，输错可重试，绝不提前销毁）；
 *   2. `claimForCommit` 在锁内原子抢占（并发双击/多窗口只会有一个成功，超 30s 的僵死抢占可被回收）；
 *   3. `finalizeCommit` 仅在磁盘写入成功后永久移除；
 *   4. `releaseClaim` 在写盘失败时回滚为 PENDING，用户可原地重试。
 */
object PendingAutofillSaveStore {
    private const val TTL_SECONDS = 120L
    private const val CLAIM_TIMEOUT_MILLIS = 30_000L

    enum class State { PENDING, COMMITTING }

    data class ClaimedPendingSave(
        val nonce: String,
        val claimToken: String,
        val payload: InMemorySessionVault.AutoSavePayload
    )

    private data class Stored(
        val payload: InMemorySessionVault.AutoSavePayload,
        val targetVaultCanonicalPath: String?,
        val targetKeyCanonicalPath: String?,
        val expiresAtNanos: Long,
        val state: State = State.PENDING,
        val claimToken: String? = null,
        val claimedAtMillis: Long = 0L
    )

    private val map = ConcurrentHashMap<String, Stored>()
    private val cleaner = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "VaultKeep-PendingSaveCleaner").apply { isDaemon = true }
    }

    fun put(
        payload: InMemorySessionVault.AutoSavePayload,
        targetVaultFile: File? = null,
        targetKeyFile: File? = null
    ): String {
        pruneExpired()
        val nonce = UUID.randomUUID().toString()
        val vaultCanonical = targetVaultFile?.let { f -> runCatching { f.canonicalPath }.getOrElse { f.absolutePath } }
        val keyCanonical = targetKeyFile?.let { f -> runCatching { f.canonicalPath }.getOrElse { f.absolutePath } }
        map[nonce] = Stored(
            payload = payload,
            targetVaultCanonicalPath = vaultCanonical,
            targetKeyCanonicalPath = keyCanonical,
            expiresAtNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(TTL_SECONDS)
        )
        cleaner.schedule({
            val cur = map[nonce]
            if (cur != null && System.nanoTime() >= cur.expiresAtNanos) {
                map.remove(nonce, cur)
            }
        }, TTL_SECONDS + 1L, TimeUnit.SECONDS)
        return nonce
    }

    /**
     * 只读核验待保存令牌（不提前销毁、不改变状态），供解锁校验主密码前检查是否过期或发生切库。
     * 若另一路径已抢占且未超时，则返回 null（避免重复提交）；超时僵死抢占视为可回收，仍返回 payload。
     */
    fun peek(
        nonce: String?,
        expectedVaultFile: File? = null,
        expectedKeyFile: File? = null
    ): InMemorySessionVault.AutoSavePayload? {
        pruneExpired()
        if (nonce.isNullOrBlank()) return null
        val entry = map[nonce] ?: return null
        val nowNanos = System.nanoTime()
        if (nowNanos > entry.expiresAtNanos) {
            map.remove(nonce, entry)
            return null
        }
        if (!vaultPathMatches(entry, expectedVaultFile) || !keyPathMatches(entry, expectedKeyFile)) {
            map.remove(nonce, entry)
            return null
        }
        if (entry.state == State.COMMITTING && !isClaimExpired(entry, System.currentTimeMillis())) return null
        return entry.payload
    }

    /**
     * 原子抢占 PENDING -> COMMITTING：
     * - 仅在 nonce 存在、未过期、目标库/密钥路径与绑定时一致、且当前为 PENDING（或抢占已超 30s 可回收）时成功；
     * - 返回 null 表示该请求已处理、已被其他线程占用或已过期，调用方必须干净中止。
     */
    fun claimForCommit(nonce: String, vaultFilePath: String, keyFilePath: String?): ClaimedPendingSave? {
        if (nonce.isBlank()) return null
        pruneExpired()
        val nowNanos = System.nanoTime()
        val nowMillis = System.currentTimeMillis()
        var claimed: ClaimedPendingSave? = null
        map.compute(nonce) { _, entry ->
            when {
                entry == null -> null
                nowNanos > entry.expiresAtNanos -> null
                entry.targetVaultCanonicalPath != null &&
                    canonicalPathOf(vaultFilePath) != entry.targetVaultCanonicalPath -> null
                entry.targetVaultCanonicalPath != null &&
                    (keyFilePath?.takeIf { it.isNotBlank() }?.let { canonicalPathOf(it) } != entry.targetKeyCanonicalPath) -> null
                entry.state == State.COMMITTING && !isClaimExpired(entry, nowMillis) -> entry
                else -> {
                    val token = UUID.randomUUID().toString()
                    claimed = ClaimedPendingSave(nonce = nonce, claimToken = token, payload = entry.payload)
                    entry.copy(state = State.COMMITTING, claimToken = token, claimedAtMillis = nowMillis)
                }
            }
        }
        return claimed
    }

    /**
     * 写盘失败（尚未落盘）时回滚 COMMITTING -> PENDING，使同一次保存请求可原地重试。
     */
    fun releaseClaim(nonce: String, claimToken: String): Boolean {
        if (nonce.isBlank() || claimToken.isBlank()) return false
        var released = false
        map.compute(nonce) { _, entry ->
            if (entry == null || entry.state != State.COMMITTING || entry.claimToken != claimToken) {
                entry
            } else {
                released = true
                entry.copy(state = State.PENDING, claimToken = null, claimedAtMillis = 0L)
            }
        }
        return released
    }

    /**
     * 磁盘写入成功后的最终确认：永久移除该条待保存请求。
     */
    fun finalizeCommit(nonce: String, claimToken: String): Boolean {
        if (nonce.isBlank() || claimToken.isBlank()) return false
        var finalized = false
        map.compute(nonce) { _, entry ->
            if (entry == null || entry.state != State.COMMITTING || entry.claimToken != claimToken) {
                entry
            } else {
                finalized = true
                null
            }
        }
        return finalized
    }

    fun discard(nonce: String?) {
        if (!nonce.isNullOrBlank()) map.remove(nonce)
    }

    private fun isClaimExpired(entry: Stored, nowMillis: Long): Boolean =
        nowMillis - entry.claimedAtMillis > CLAIM_TIMEOUT_MILLIS

    private fun vaultPathMatches(entry: Stored, expectedVaultFile: File?): Boolean {
        val bound = entry.targetVaultCanonicalPath ?: return true
        if (expectedVaultFile == null) return false
        return canonicalPathOf(expectedVaultFile) == bound
    }

    private fun keyPathMatches(entry: Stored, expectedKeyFile: File?): Boolean {
        if (entry.targetVaultCanonicalPath == null && entry.targetKeyCanonicalPath == null) return true
        val expectedCanonical = expectedKeyFile?.let { canonicalPathOf(it) }
        return expectedCanonical == entry.targetKeyCanonicalPath
    }

    private fun canonicalPathOf(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

    private fun canonicalPathOf(path: String): String =
        canonicalPathOf(File(path))

    private fun pruneExpired() {
        val now = System.nanoTime()
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (now > e.value.expiresAtNanos) {
                iter.remove()
            }
        }
    }
}

object AutofillResponseHelper {
    private val json = Json { ignoreUnknownKeys = true }

    fun appDataDir(context: Context): File = File(context.filesDir, "vaultkeep").apply { mkdirs() }

    /**
     * 只读读取 preferences.json 中的站点自动填充规则；文件缺失、损坏或字段未知时安全回退为空列表。
     */
    fun loadSiteRules(context: Context): List<SiteRule> {
        return runCatching {
            val prefsFile = File(appDataDir(context), "preferences.json")
            if (!prefsFile.exists()) {
                emptyList()
            } else {
                json.decodeFromString<AppPreferences>(prefsFile.readText(Charsets.UTF_8)).siteRules
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 只读获取当前内存会话中的已解锁密码库（不修改任何会话状态与过期截止时间）。
     */
    private fun currentSessionVault(): VaultData? = InMemorySessionVault.currentVault()

    /**
     * 在被杀后台冷启动场景下，只读解析本地 preferences.json 定位当前活跃的 .kdbx 与 .keyx 路径。
     */
    fun resolveActiveVaultHint(context: Context): ActiveVaultHint? {
        val dataDir = appDataDir(context)
        val prefsFile = File(dataDir, "preferences.json")
        val prefs = runCatching {
            if (prefsFile.exists()) json.decodeFromString<AppPreferences>(prefsFile.readText(Charsets.UTF_8))
            else AppPreferences()
        }.getOrDefault(AppPreferences())

        val activeProfile = prefs.vaultProfiles.firstOrNull { it.id == prefs.activeProfileId }
            ?: prefs.vaultProfiles.firstOrNull()
        val vaultPath = activeProfile?.vaultFilePath?.takeIf { it.isNotBlank() }
            ?: prefs.lastVaultPath.takeIf { it.isNotBlank() }
            ?: File(dataDir, "personal.kdbx").absolutePath
        val keyPath = activeProfile?.keyFilePath?.takeIf { it.isNotBlank() }
            ?: prefs.lastKeyFilePath.takeIf { it.isNotBlank() }

        val vaultFile = File(vaultPath)
        if (!vaultFile.exists() || vaultFile.length() == 0L) return null
        val configuredKey = keyPath?.let { File(it) }
        val keyFile = configuredKey?.takeIf { it.exists() }
        val missingKeyName = if (configuredKey != null && !configuredKey.exists()) configuredKey.name else null
        val profileId = activeProfile?.id?.ifBlank { "vp_default" } ?: "vp_default"
        val autoLockSec = activeProfile?.autoLockSeconds ?: prefs.autoLockSeconds

        return ActiveVaultHint(
            vaultFile = vaultFile,
            keyFile = keyFile,
            missingKeyFileName = missingKeyName,
            profileId = profileId,
            autoLockSeconds = autoLockSec
        )
    }

    fun buildSaveInfo(usernameIds: List<AutofillId>, passwordIds: List<AutofillId>): SaveInfo? {
        val requiredSaveIds = passwordIds.toTypedArray()
        if (requiredSaveIds.isEmpty()) return null
        var saveTypes = SaveInfo.SAVE_DATA_TYPE_PASSWORD
        if (usernameIds.isNotEmpty()) {
            saveTypes = saveTypes or SaveInfo.SAVE_DATA_TYPE_USERNAME
        }
        val builder = SaveInfo.Builder(saveTypes, requiredSaveIds)
        if (usernameIds.isNotEmpty()) {
            builder.setOptionalIds(usernameIds.toTypedArray())
        }
        return builder.build()
    }

    /**
     * 在密码库已解锁时，构造包含精确站点匹配候选集与 SaveInfo 的 FillResponse。
     */
    fun buildUnlockedFillResponse(
        context: Context,
        webDomain: String?,
        packageName: String?,
        usernameIds: List<AutofillId>,
        passwordIds: List<AutofillId>
    ): Pair<FillResponse?, Int> {
        val responseBuilder = FillResponse.Builder()
        var hasContent = false
        var matchedDatasetCount = 0

        val rules = loadSiteRules(context)
        val targetUrl = webDomain?.let { "https://$it" }.orEmpty()
        val effectivePackage = if (webDomain.isNullOrBlank()) packageName else null
        val rule = SiteRuleEngine.findRuleFor(targetUrl, effectivePackage, rules)
        if (rule?.disableAutofill == true) {
            return null to 0
        }

        val vault = currentSessionVault()
        val matches = if (vault != null) {
            SiteRuleEngine.matchEntriesWithRules(
                vault = vault,
                targetUrl = targetUrl,
                androidPackage = effectivePackage,
                rules = rules
            )
        } else {
            InMemorySessionVault.findMatchingEntries(
                webDomain = webDomain,
                appPackageName = packageName
            )
        }

        for (entry in matches.take(8)) {
            val presentation = RemoteViews(context.packageName, android.R.layout.simple_list_item_1).apply {
                val label = if (entry.username.isNotBlank()) {
                    "VaultKeep · ${entry.title} (${entry.username})"
                } else {
                    "VaultKeep · ${entry.title}"
                }
                setTextViewText(android.R.id.text1, label)
            }

            @Suppress("DEPRECATION")
            val datasetBuilder = Dataset.Builder(presentation)
            var fieldBound = false

            if (entry.username.isNotBlank()) {
                usernameIds.forEach { id ->
                    @Suppress("DEPRECATION")
                    datasetBuilder.setValue(id, AutofillValue.forText(entry.username), presentation)
                    fieldBound = true
                }
            }
            if (entry.password.isNotBlank()) {
                passwordIds.forEach { id ->
                    @Suppress("DEPRECATION")
                    datasetBuilder.setValue(id, AutofillValue.forText(entry.password), presentation)
                    fieldBound = true
                }
            }

            if (fieldBound) {
                responseBuilder.addDataset(datasetBuilder.build())
                matchedDatasetCount++
                hasContent = true
            }
        }

        if (rule?.neverPromptSave != true) {
            buildSaveInfo(usernameIds, passwordIds)?.let { saveInfo ->
                responseBuilder.setSaveInfo(saveInfo)
                hasContent = true
            }
        }

        return (if (hasContent) responseBuilder.build() else null) to matchedDatasetCount
    }
}

/**
 * 冷启动 / 锁屏验证通过后的统一原子写入助手：
 * 复用 SyncCoordinator.lockForFile、RollingBackupManager 与 SyncBaselineStore，确保与主界面写盘完全一致。
 */
object AutofillVaultSaver {

    data class SaveOutcome(
        val saved: Boolean,
        val actionLabel: String,
        val updatedVault: VaultData? = null,
        val diskSha256: String? = null
    )

    fun upsertAndPersistLocked(
        context: Context,
        hint: ActiveVaultHint,
        credentials: VaultCredentials,
        payload: InMemorySessionVault.AutoSavePayload,
        preloadedVault: VaultData? = null
    ): SaveOutcome {
        val dataDir = AutofillResponseHelper.appDataDir(context)
        val backupDir = if (hint.profileId == "vp_default") File(dataDir, "backups") else File(dataDir, "backups/${hint.profileId}")
        val backupManager = RollingBackupManager(backupDir, maxSnapshots = 20)
        val baselineStore = SyncBaselineStore(File(dataDir, "sync_baselines"))
        val repo = KdbxVaultRepository()
        val lock = SyncCoordinator.lockForFile(hint.vaultFile)

        return synchronized(lock) {
            val current = preloadedVault ?: repo.loadFromFile(hint.vaultFile, credentials)
            val now = System.currentTimeMillis()
            val cleanUser = payload.username.trim()
            val cleanUrl = payload.url.trim()
            val cleanPkg = payload.androidPackage?.trim()?.takeIf { it.isNotBlank() }

            val matches = current.activeEntries().filter { entry ->
                val sameUser = entry.username.equals(cleanUser, ignoreCase = true)
                val sameSite = when {
                    cleanUrl.isNotBlank() -> entry.url.equals(cleanUrl, ignoreCase = true) ||
                        com.vaultkeep.core.bridge.LocalBrowserBridgeServer.hostMatches(
                            entry.url,
                            cleanUrl,
                            entry.customFields["associated_domains"]
                        )
                    cleanPkg != null -> entry.customFields["android_package"].equals(cleanPkg, ignoreCase = true)
                    else -> false
                }
                sameUser && sameSite
            }

            if (matches.any { it.password == payload.password }) {
                val curSha = runCatching { backupManager.sha256Hex(hint.vaultFile.readBytes()) }.getOrNull()
                InMemorySessionVault.update(current)
                return@synchronized SaveOutcome(
                    saved = true,
                    actionLabel = "密码已是最新，无需重复写入",
                    updatedVault = current,
                    diskSha256 = curSha
                )
            }

            val updatedVault: VaultData
            val label: String
            if (matches.size == 1) {
                val existing = matches.single()
                val newCustom = existing.customFields.toMutableMap()
                if (cleanPkg != null) newCustom["android_package"] = cleanPkg
                val updatedEntry = existing.copy(
                    password = payload.password,
                    url = cleanUrl.ifBlank { existing.url },
                    customFields = newCustom,
                    lastModifiedEpochMillis = now,
                    history = (listOf(existing.toHistoryItem()) + existing.history).take(50)
                )
                updatedVault = current.copy(
                    entries = current.entries.map { if (it.uuid == existing.uuid) updatedEntry else it },
                    metadata = current.metadata.copy(lastModifiedEpochMillis = now)
                )
                label = "已更新「${existing.title}」的密码（旧密码已留档历史）"
            } else {
                // 0 条命中或多条同名候选歧义（B11）：绝不盲目覆盖第一条，新增独立条目保护全部原账号
                val isAmbiguous = matches.size > 1
                val autoGroupName = "浏览器自动保存"
                // 目标分组必须排除回收站根及其全部子孙分组（B03），否则新条目会静默落入回收站
                val recycleUuids = current.recycleBinGroupUuids()
                val existingGroup = current.groups.firstOrNull { it.uuid !in recycleUuids && it.name == autoGroupName }
                val (groupsAfter, targetGroupUuid) = if (existingGroup != null) {
                    current.groups to existingGroup.uuid
                } else {
                    val g = VaultGroup(name = autoGroupName, parentUuid = current.rootGroupUuid, lastModifiedEpochMillis = now)
                    (current.groups + g) to g.uuid
                }
                val customFields = linkedMapOf<String, String>()
                if (cleanPkg != null) customFields["android_package"] = cleanPkg
                val baseTitle = payload.title.ifBlank { "Android 自动保存" }
                val newEntry = VaultEntry(
                    groupUuid = targetGroupUuid,
                    title = if (isAmbiguous) "$baseTitle（自动保存新副本）" else baseTitle,
                    username = cleanUser,
                    password = payload.password,
                    url = cleanUrl,
                    notes = if (isAmbiguous) "检测到 ${matches.size} 条同站点同用户名的已有账号，已独立另存以防误覆盖原账号。" else "",
                    tags = listOf("自动保存"),
                    customFields = customFields,
                    createdEpochMillis = now,
                    lastModifiedEpochMillis = now,
                    lastAccessedEpochMillis = now
                )
                updatedVault = current.copy(
                    groups = groupsAfter,
                    entries = current.entries + newEntry,
                    metadata = current.metadata.copy(lastModifiedEpochMillis = now)
                )
                label = if (isAmbiguous) "检测到多条候选账号，已另存为「${newEntry.title}」" else "已加密保存「${newEntry.title}」"
            }

            val savedBytes = repo.saveToFile(hint.vaultFile, updatedVault, credentials, backupManager)
            val savedSha = backupManager.sha256Hex(savedBytes)
            val storageKey = SyncBaselineStore.storageKeyFor(updatedVault.rootGroupUuid, hint.vaultFile)
            val meta = baselineStore.recordLocalMutation(updatedVault.rootGroupUuid, storageKey = storageKey)

            InMemorySessionVault.update(updatedVault)
            InMemorySessionVault.notifyExternalMutation(
                InMemorySessionVault.ExternalMutationEvent(
                    vaultFilePath = hint.vaultFile.absolutePath,
                    vault = updatedVault,
                    diskSha256 = savedSha,
                    pendingUploadCount = meta.pendingMutationCount
                )
            )
            SaveOutcome(saved = true, actionLabel = label, updatedVault = updatedVault, diskSha256 = savedSha)
        }
    }
}
