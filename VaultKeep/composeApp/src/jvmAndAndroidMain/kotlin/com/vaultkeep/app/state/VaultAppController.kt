package com.vaultkeep.app.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.vaultkeep.app.platform.InMemorySessionVault
import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.theme.ThemePreference
import com.vaultkeep.core.audit.SecurityAuditor
import com.vaultkeep.core.autofill.AutofillDiagnosticReport
import com.vaultkeep.core.autofill.SiteRule
import com.vaultkeep.core.autofill.SiteRuleEngine
import com.vaultkeep.core.backup.BackupSnapshotInfo
import com.vaultkeep.core.backup.RecoveryDryRunResult
import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.backup.SnapshotDiffReport
import com.vaultkeep.core.backup.VaultIntegrityReport
import com.vaultkeep.core.backup.VaultRecoveryInspector
import com.vaultkeep.core.bridge.BridgeSaveRequest
import com.vaultkeep.core.bridge.BridgeSaveResponse
import com.vaultkeep.core.bridge.LocalBrowserBridgeServer
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.crypto.QrCodeCodec
import com.vaultkeep.core.crypto.TotpConfig
import com.vaultkeep.core.crypto.TotpEncryptedBackupCodec
import com.vaultkeep.core.crypto.TotpEngine
import com.vaultkeep.core.importer.BrowserCsvImporter
import com.vaultkeep.core.importer.ParsedTotpToken
import com.vaultkeep.core.importer.TotpConsistencyMatch
import com.vaultkeep.core.importer.TotpImporter
import com.vaultkeep.core.importer.TotpParseResult
import com.vaultkeep.core.mail.MailFolder
import com.vaultkeep.core.mail.MailMessage
import com.vaultkeep.core.mail.MailReadPlan
import com.vaultkeep.core.mail.MailRouteMode
import com.vaultkeep.core.mail.MailboxAccountConfig
import com.vaultkeep.core.mail.MailboxAuthType
import com.vaultkeep.core.mail.MailboxFetcher
import com.vaultkeep.core.mail.MailboxImporter
import com.vaultkeep.core.mail.MailboxProvider
import com.vaultkeep.core.model.DeletedObjectRecord
import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.EntryHistoryItem
import com.vaultkeep.core.model.PasskeyMetadata
import com.vaultkeep.core.model.PendingPasswordRotation
import com.vaultkeep.core.model.RecoveryCodeItem
import com.vaultkeep.core.model.SecurityAuditReport
import com.vaultkeep.core.model.SecurityIssue
import com.vaultkeep.core.model.SyncConfig
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.VaultConflictRecord
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.model.VaultGroup
import com.vaultkeep.core.sync.AuthorizedDeviceInfo
import com.vaultkeep.core.sync.CredentialMigration
import com.vaultkeep.core.sync.SyncBaselineMetadata
import com.vaultkeep.core.sync.DeviceRevokedException
import com.vaultkeep.core.sync.LanSyncServer
import com.vaultkeep.core.sync.LanTransportCrypto
import com.vaultkeep.core.sync.LanVersionConflictException
import com.vaultkeep.core.sync.PrivatePairingCodec
import com.vaultkeep.core.sync.PrivateSyncClient
import com.vaultkeep.core.sync.SyncBaselineStore
import com.vaultkeep.core.sync.SyncConfigShareCodec
import com.vaultkeep.core.sync.SyncConflictStore
import com.vaultkeep.core.sync.SyncCoordinator
import com.vaultkeep.core.sync.SyncDirection
import com.vaultkeep.core.sync.SyncGate
import com.vaultkeep.core.sync.SyncGateDecision
import com.vaultkeep.core.sync.SyncGateState
import com.vaultkeep.core.sync.SyncIntent
import com.vaultkeep.core.sync.SyncProviderFactory
import com.vaultkeep.core.sync.VaultSyncStatusResponse
import java.util.UUID
import okhttp3.WebSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class MainTab(val title: String) {
    VAULT("密码库"),
    AUTHENTICATOR("2FA"),
    MAILBOX("邮箱"),
    GENERATOR("生成器"),
    SECURITY("安全"),
    SETTINGS("设置")
}

enum class VaultFilter(val label: String) {
    ALL("全部"),
    FAVORITES("收藏"),
    RECENT("最近"),
    RECYCLE_BIN("回收站")
}

enum class ConflictResolutionChoice {
    KEEP_LOCAL,
    KEEP_REMOTE,
    KEEP_BOTH
}

data class LocalSyncEventRecord(
    val timestampEpochMillis: Long,
    val summary: String,
    val version: Long? = null,
    val success: Boolean = true
)

/**
 * 单次保存动作的精确结果状态（F01）：供界面在保存结束后给出可解释的反馈，
 * 并在拦截时保留表单草稿，绝不静默吞掉失败。
 */
enum class SaveEntryStatus {
    SAVED,
    NO_CHANGE,
    CONFLICT_NEEDS_REVIEW,
    FILE_MISSING_OR_REPLACED,
    METADATA_WRITE_FAILED,
    LOCKED_OR_STALE,
    ERROR
}

data class SaveEntryOutcome(
    val status: SaveEntryStatus,
    val message: String,
    val savedEntry: VaultEntry? = null
)

/**
 * 历史快照局部恢复模式（F03）：绝不整体替换现网 KDBX。
 */
enum class SingleEntryRecoveryMode {
    RESTORE_AS_NEW_COPY,
    OVERWRITE_EXISTING_ENTRY,
    RESTORE_FIELDS_ONLY
}

/**
 * 同步去向与阻塞原因诊断报告（F02，纯只读）。
 */
data class SyncDiagnosticReport(
    val primaryReason: String,
    val detail: String,
    val actionHint: String,
    val targetSummary: String,
    val isBlocked: Boolean,
    val pendingUploadCount: Int,
    val pendingConflictCount: Int,
    val awaitingRestoreApproval: Boolean,
    val currentConfirmedVersion: Long?,
    val serverLatestVersion: Long?,
    val hasDeviceReceipts: Boolean
)

data class EntryDeviceSyncItem(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val isCurrent: Boolean,
    val confirmed: Boolean,
    val ackedVersion: Long,
    val ackedAtEpochMillis: Long? = null
)

data class EntrySyncStatusReport(
    val localSaved: Boolean,
    val syncConfigured: Boolean,
    val serverConfirmed: Boolean,
    val entryConfirmedServerVersion: Long?,
    val latestServerVersion: Long?,
    val hasDeviceReceipts: Boolean,
    val devices: List<EntryDeviceSyncItem>,
    val lastSyncEpochMillis: Long?,
    val summary: String,
    val entryConfirmedAtEpochMillis: Long? = null,
    val serverUpdatedAtEpochMillis: Long? = null
)

/**
 * 强固跨端应用核心状态控制器（桌面端与 Android 100% 复用）：
 * - 会话代次（sessionGeneration）严格防锁定/切库后的异步回调回流；
 * - 1.5 秒防抖合并自动上传 + 解锁/回前台/定时 60 秒轻量 HEAD 校对自动拉取；
 * - 恢复快照强制先解密并校验 rootGroupUuid 再原子替换；
 * - 密钥文件排他生成绝不覆写已有文件。
 */
class VaultAppController(
    val platformBridge: PlatformBridge
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val appDataDir = platformBridge.defaultAppDataDir()
    private val profileManager = VaultProfileManager(appDataDir)
    private val prefsStore = AppPreferencesStore(File(appDataDir, "preferences.json"), platformBridge)
    private val baselineStore = SyncBaselineStore(File(appDataDir, "sync_baselines"))
    private val conflictStore = SyncConflictStore(File(appDataDir, "conflicts"))
    private val mailboxCacheStore = MailboxCacheStore(File(appDataDir, "mail_cache"), platformBridge)
    private val repository = KdbxVaultRepository()

    // 每库独立快照目录（默认档案沿用旧 backups 根目录以确保老快照不丢失，新建档案独立隔离）
    private val backupManager: RollingBackupManager
        get() {
            val pid = preferences.activeProfileId.ifBlank { "vp_default" }
            val dir = if (pid == "vp_default") File(appDataDir, "backups") else File(appDataDir, "backups/$pid")
            return RollingBackupManager(dir, maxSnapshots = 20)
        }

    private val syncCoordinator: SyncCoordinator
        get() = SyncCoordinator(repository, backupManager)

    private val session = VaultSessionManager()
    private val sessionGeneration = session.generation
    private val credentialCommitLock = Any()
    private fun advanceSession() = synchronized(credentialCommitLock) { sessionGeneration.incrementAndGet() }

    /**
     * 同步配置代次（C01）：任何同步配置变更都会递增，使在途同步任务立即失效，
     * 避免旧配置下的上传/拉取在切换目标后继续回写。
     */
    private val syncConfigGeneration = AtomicLong(0L)

    /**
     * 本会话内已提前对账采纳的「同库外部写入」旧内存祖先（A04-1）：
     * 供同一秒内连续多次保存时进行三方合并，避免同一秒的旧表单覆盖外部队列修改。
     */
    private val reconciledExternalAncestors = ConcurrentHashMap<String, MutableList<EntryHistoryItem>>()

    private val syncInProgress = AtomicBoolean(false)
    private val mutationMutex = Mutex()
    private val busyOpsByGen = ConcurrentHashMap<Long, AtomicInteger>()
    private var debouncedUploadJob: Job? = null

    @Volatile
    private var latestCommittedVault: VaultData? = null
        set(value) = synchronized(credentialCommitLock) {
            if (value == null || activeCredentials != null) field = value
        }

    @Volatile
    private var lastSyncedEtag: String? = null

    @Volatile
    private var lastSyncedBaselineVault: VaultData? = null

    @Volatile
    private var lastKnownLocalDiskSha256: String? = null

    var confirmedServerVersion by mutableStateOf<Long?>(null)
        private set

    var awaitingRestoreApproval by mutableStateOf(false)
        private set

    var preferences by mutableStateOf(prefsStore.load())
        private set

    var preferenceProblem by mutableStateOf(prefsStore.recoveryProblem)
        private set
    val preferenceBackupCount get() = prefsStore.backupCount

    fun recoverPreferences(reset: Boolean? = null) {
        if (preferenceProblem == null || isUnlocked) return
        val loaded = if (reset == null) prefsStore.load().takeIf { prefsStore.recoveryProblem == null }
            else prefsStore.recover(reset)
        if (loaded == null) {
            preferenceProblem = "配置恢复失败。请检查本机密钥和目录权限，或尝试其他恢复方式。原文件仍保留。"
            return
        }
        preferences = loaded
        preferenceProblem = null
        themePreference = runCatching { ThemePreference.valueOf(loaded.themeMode) }.getOrDefault(ThemePreference.SYSTEM)
        applySelectedProfile()
    }

    var themePreference by mutableStateOf(
        runCatching { ThemePreference.valueOf(preferences.themeMode) }.getOrDefault(ThemePreference.SYSTEM)
    )
        private set

    var currentVaultFile by mutableStateOf(
        preferences.lastVaultPath.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: File(appDataDir, "personal.kdbx")
    )
        private set

    var selectedKeyFile by mutableStateOf(
        preferences.lastKeyFilePath.takeIf { it.isNotBlank() }?.let { File(it) }
    )
        private set

    val isSelectedKeyFileMissing: Boolean
        get() = selectedKeyFile?.let { !it.exists() || it.length() == 0L } ?: false

    var isUnlocked by mutableStateOf(false)
        private set

    var vaultData by mutableStateOf<VaultData?>(null)
        private set

    @Volatile private var activeCredentials: VaultCredentials? = null

    var activeTab by mutableStateOf(MainTab.VAULT)
    var searchQuery by mutableStateOf("")
    var searchFocusRequested by mutableStateOf(false)
    var activeFilter by mutableStateOf(VaultFilter.ALL)
    var selectedGroupUuid by mutableStateOf<String?>(null)

    // ==================== 邮箱取件（跨端共享状态） ====================

    /** 可注入取件器工厂：单元测试可在零外网环境下注入假实现（如本地 mock 服务器）。 */
    var mailboxFetcherFactory: () -> MailboxFetcher = { MailboxFetcher() }

    val mailboxEntries: List<VaultEntry>
        get() = vaultData?.activeEntries()?.filter { it.isMailboxAccount }.orEmpty()

    var selectedMailboxUuid by mutableStateOf<String?>(null)
    var selectedMailboxFolder by mutableStateOf(MailFolder.INBOX)
    var mailboxFetchLimit by mutableStateOf(preferences.mailboxFetchLimit.coerceIn(1, 200))
    var mailboxMessagesByUuid by mutableStateOf<Map<String, List<com.vaultkeep.core.mail.MailMessage>>>(emptyMap())
    var mailboxChannelByUuid by mutableStateOf<Map<String, String>>(emptyMap())
    var mailboxErrorByUuid by mutableStateOf<Map<String, String>>(emptyMap())
    var mailboxLastFetchedAtByUuid by mutableStateOf<Map<String, Long>>(emptyMap())
    var fetchingMailboxUuid by mutableStateOf<String?>(null)
    var fetchingMailboxUuids by mutableStateOf<Set<String>>(emptySet())
        private set
    var mailboxRoutes by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    private val mailboxRequests = MailboxManager()
    private var mailboxBatch: Job? = null
    var mailboxBatchStatus by mutableStateOf("")
        private set
    var lastMailboxImportWarnings by mutableStateOf<List<String>>(emptyList())

    var isBusy by mutableStateOf(false)
        private set

    var busyMessage by mutableStateOf("")
        private set

    var snackbarMessage by mutableStateOf<String?>(null)
        private set

    var unlockError by mutableStateOf<String?>(null)
        private set

    var auditReport by mutableStateOf<SecurityAuditReport?>(null)
        private set

    var snapshots by mutableStateOf<List<BackupSnapshotInfo>>(emptyList())
        private set

    // 同步管理中心 & 设备回执状态（Feature 1）
    var vaultSyncStatus by mutableStateOf<VaultSyncStatusResponse?>(null)
        private set

    // 每条密码的服务器确认版本戳（uuid → 内容摘要 + 确认版本），绝不以整库版本冒充单条已同步
    var entrySyncedVersions by mutableStateOf<Map<String, com.vaultkeep.core.sync.EntrySyncStamp>>(emptyMap())
        private set

    var localSyncLogs by mutableStateOf<List<LocalSyncEventRecord>>(emptyList())
        private set

    // 密码冲突处理中心状态（Feature 2）
    var pendingConflicts by mutableStateOf<List<VaultConflictRecord>>(emptyList())
        private set

    // 密码库恢复与体检中心状态（Feature 3）
    var integrityReport by mutableStateOf<VaultIntegrityReport?>(null)
        private set

    var dryRunResult by mutableStateOf<RecoveryDryRunResult?>(null)
        private set

    var snapshotDiffPreview by mutableStateOf<Pair<BackupSnapshotInfo, SnapshotDiffReport>?>(null)
        private set

    // 加密 2FA 备份待输入解密密码弹窗状态（Feature 4）
    var pendingEncryptedTotpText by mutableStateOf<String?>(null)
        private set

    val activeProfile: VaultProfile
        get() = preferences.vaultProfiles.firstOrNull { it.id == preferences.activeProfileId }
            ?: preferences.vaultProfiles.firstOrNull()
            ?: VaultProfile(id = "vp_default", name = "个人生活密码库", vaultFilePath = currentVaultFile.absolutePath)

    val vaultProfiles: List<VaultProfile>
        get() = preferences.vaultProfiles

    var lastSyncMessage by mutableStateOf<String?>(null)
        private set

    var lastSyncEpochMillis by mutableStateOf<Long?>(null)
        private set

    var pendingLocalUploadCount by mutableStateOf(0)
        private set

    // 局域网直连服务端状态
    private var lanSyncServer: LanSyncServer? = null
    var lanServerRunning by mutableStateOf(false)
        private set
    var lanServerPort by mutableStateOf(18443)
        private set
    var lanServerPairingCode by mutableStateOf("")
        private set
    var lanServerIps by mutableStateOf<List<String>>(emptyList())
        private set

    // 桌面端浏览器插件本机回环两段式桥接服务（127.0.0.1）
    private val browserBridge = BrowserBridgeManager(preferences.browserBridgePort)
    val browserBridgeRunning get() = browserBridge.running
    val browserBridgeActualPort get() = browserBridge.port

    // 方案 B（PRIVATE_SYNC_V1）实时 WebSocket 推送与设备管理状态
    private var privateEventSocket: WebSocket? = null
    private var wsReconnectJob: Job? = null
    var privateWsConnected by mutableStateOf(false)
        private set
    var privateWsStatusText by mutableStateOf("未连接")
        private set
    var privateDeviceRevoked by mutableStateOf(false)
        private set
    var authorizedDevices by mutableStateOf<List<AuthorizedDeviceInfo>>(emptyList())
        private set
    var currentDeviceCanManage by mutableStateOf<Boolean?>(null)
        private set
    var generatedPairingBundle by mutableStateOf<String?>(null)
        private set
    var generatedPairingGrantsAdmin by mutableStateOf(false)
        private set

    val lastActivityEpochMillis: Long get() = session.lastActivityEpochMillis

    val vaultFileExists: Boolean
        get() = currentVaultFile.exists() && currentVaultFile.length() > 0

    private fun baselineKeyFor(vaultUuid: String, file: File = currentVaultFile): String =
        SyncBaselineStore.storageKeyFor(vaultUuid, file)

    private fun beginBusy(gen: Long, message: String) {
        busyOpsByGen.computeIfAbsent(gen) { AtomicInteger(0) }.incrementAndGet()
        if (gen == sessionGeneration.get()) {
            isBusy = true
            busyMessage = message
        }
    }

    private fun endBusy(expectedGen: Long) {
        val remaining = busyOpsByGen[expectedGen]?.decrementAndGet() ?: 0
        if (remaining <= 0) {
            busyOpsByGen.remove(expectedGen)
        }
        if (expectedGen == sessionGeneration.get() && remaining <= 0) {
            isBusy = false
            busyMessage = ""
        }
    }

    init {
        if (preferenceProblem == null && preferences.browserBridgeToken.isBlank()) {
            val freshToken = LocalBrowserBridgeServer.generateBridgeToken()
            persistPreferences(preferences.copy(browserBridgeToken = freshToken))
        }
        snapshots = backupManager.listSnapshots()
        registerAutofillSessionHooks()
    }

    private fun registerAutofillSessionHooks() {
        // 全平台注册活跃态提供器与空闲锁屏钩子：当控制器尚未解锁时，允许冷启动内存会话在到期后独立自清理
        InMemorySessionVault.setControllerActiveProvider { isUnlocked }
        InMemorySessionVault.setIdleLockCheckHook {
            scope.launch { checkAutoLockTimeout() }
        }
        if (platformBridge.isDesktop) return
        InMemorySessionVault.setExternalUnlockListener { event ->
            val targetFile = currentVaultFile
            val targetMatches = runCatching {
                File(event.vaultFilePath).canonicalPath == targetFile.canonicalPath
            }.getOrDefault(false)
            if (!targetMatches) return@setExternalUnlockListener false
            scope.launch {
                if (isUnlocked) return@launch
                val gen = advanceSession()
                val expectedBinding = SyncBaselineStore.bindingKeyFor(preferences.syncConfig)
                val storageKey = baselineKeyFor(event.vault.rootGroupUuid, targetFile)
                val (baseLoad, conflictLoad) = withContext(Dispatchers.IO) {
                    baselineStore.claimLegacyLayoutIfNeeded(event.vault.rootGroupUuid, storageKey)
                    conflictStore.claimLegacyStorageIfNeeded(event.vault.rootGroupUuid, storageKey, event.credentials)
                    val baseRes = baselineStore.loadBaselineVaultDetailed(
                        vaultUuid = event.vault.rootGroupUuid,
                        credentials = event.credentials,
                        codec = repository,
                        expectedBindingKey = expectedBinding,
                        storageKey = storageKey
                    )
                    val conflictsRes = conflictStore.loadDetailed(
                        vaultUuid = event.vault.rootGroupUuid,
                        vault = event.vault,
                        credentials = event.credentials,
                        storageKey = storageKey
                    )
                    baseRes to conflictsRes
                }
                if (gen != sessionGeneration.get()) return@launch
                val persistedBase = baseLoad.baselineVault
                val baseMeta = baseLoad.metadata
                InMemorySessionVault.cancelColdSessionAutoLock()
                activeCredentials = event.credentials
                latestCommittedVault = event.vault
                vaultData = event.vault
                lastSyncedBaselineVault = persistedBase
                lastSyncedEtag = if (persistedBase != null) baseMeta.confirmedEtag else null
                lastKnownLocalDiskSha256 = event.diskSha256
                confirmedServerVersion = PrivateSyncClient.parseVersionFromEtag(lastSyncedEtag).takeIf { it > 0L }
                entrySyncedVersions = baseMeta.entrySyncedVersions
                if (lastSyncEpochMillis == null && persistedBase != null && baseMeta.updatedAtEpochMillis > 0L) {
                    lastSyncEpochMillis = baseMeta.updatedAtEpochMillis
                }
                pendingLocalUploadCount = baseMeta.pendingMutationCount
                awaitingRestoreApproval = baseMeta.awaitingRestoreApproval || baseLoad.metadataCorrupted
                pendingConflicts = conflictLoad.records
                isUnlocked = true
                if (!baseLoad.warningMessage.isNullOrBlank()) {
                    showMessage("安全提醒：${baseLoad.warningMessage}")
                }
                onVaultUnlocked(event.vault, triggerInitialPull = false)
                refreshAuditAndSnapshots()
                recordUserActivity()
                // 即使 MainActivity 仍处于后台挂起态，也通过独立后台调度器兜底执行空闲自动锁定
                InMemorySessionVault.scheduleColdSessionAutoLock(preferences.autoLockSeconds)
            }
            true
        }
        InMemorySessionVault.setExternalMutationListener { event ->
            val targetMatches = runCatching {
                File(event.vaultFilePath).canonicalPath == currentVaultFile.canonicalPath
            }.getOrDefault(false)
            if (!targetMatches) return@setExternalMutationListener
            scope.launch {
                if (!isUnlocked) return@launch
                lastKnownLocalDiskSha256 = event.diskSha256
                latestCommittedVault = event.vault
                vaultData = event.vault
                pendingLocalUploadCount = event.pendingUploadCount
                InMemorySessionVault.update(event.vault)
                refreshAuditAndSnapshots()
                recordUserActivity()
                scheduleDebouncedAutoUpload()
            }
        }
    }

    fun recordUserActivity() {
        session.recordActivity()
        if (isUnlocked) {
            InMemorySessionVault.refreshActivityDeadline(preferences.autoLockSeconds)
        }
    }

    fun checkAutoLockTimeout() {
        if (!isUnlocked) return
        if (session.isExpired(preferences.autoLockSeconds)) {
            lockVault(reason = "空闲超时，密码库已自动锁定")
        }
    }

    fun dismissSnackbar() {
        snackbarMessage = null
    }

    fun showMessage(msg: String) {
        snackbarMessage = msg
    }

    fun clearUnlockError() {
        unlockError = null
    }

    class AuthenticationRequest internal constructor(
        val title: String, internal val generation: Long,
        internal val deadline: Long, internal val action: () -> Unit
    )

    var authenticationRequest by mutableStateOf<AuthenticationRequest?>(null)
        private set
    private var authFailures = 0
    private var nextAuthAttempt = 0L

    fun requestAuthentication(title: String, action: () -> Unit) {
        checkAutoLockTimeout()
        if (!isUnlocked || activeCredentials == null || authenticationRequest != null) return
        authenticationRequest = AuthenticationRequest(title, sessionGeneration.get(), System.nanoTime() + 60_000_000_000L, action)
    }

    fun cancelAuthentication(request: AuthenticationRequest) {
        if (authenticationRequest === request) authenticationRequest = null
    }

    fun confirmAuthentication(request: AuthenticationRequest, password: String): String? {
        checkAutoLockTimeout()
        val now = System.nanoTime()
        if (request !== authenticationRequest || request.generation != sessionGeneration.get() ||
            !isUnlocked || now >= request.deadline) {
            cancelAuthentication(request)
            return "授权已失效，请重试"
        }
        if (now < nextAuthAttempt) return "请稍后再试"
        val current = activeCredentials?.masterPassword ?: return "请重新解锁"
        if (!java.security.MessageDigest.isEqual(current.toByteArray(), password.toByteArray())) {
            authFailures++
            nextAuthAttempt = now + authFailures * 1_000_000_000L
            if (authFailures >= 5) lockVault("验证失败次数过多，请重新解锁")
            return "主密码错误"
        }
        authFailures = 0
        authenticationRequest = null
        request.action()
        return null
    }

    private fun clearSensitiveSessionState() {
        authenticationRequest = null
        authFailures = 0
        nextAuthAttempt = 0L
        activeCredentials = null
        latestCommittedVault = null
        vaultData = null
        lastSyncedBaselineVault = null
        lastSyncedEtag = null
        lastKnownLocalDiskSha256 = null
        confirmedServerVersion = null
        awaitingRestoreApproval = false
        auditReport = null
        pendingConflicts = emptyList()
        vaultSyncStatus = null
        entrySyncedVersions = emptyMap()
        integrityReport = null
        dryRunResult = null
        snapshotDiffPreview = null
        pendingEncryptedTotpText = null
        authorizedDevices = emptyList()
        currentDeviceCanManage = null
        generatedPairingBundle = null
        generatedPairingGrantsAdmin = false
        localSyncLogs = emptyList()
        pendingLocalUploadCount = 0
        reconciledExternalAncestors.clear()
        busyOpsByGen.clear()
        isBusy = false
        busyMessage = ""
        // 邮箱取件敏感缓存彻底清空：锁库/切库后绝不残留任何邮件、通道、错误或选中状态
        selectedMailboxUuid = null
        selectedMailboxFolder = MailFolder.INBOX
        mailboxFetchLimit = preferences.mailboxFetchLimit.coerceIn(1, 200)
        mailboxMessagesByUuid = emptyMap()
        mailboxChannelByUuid = emptyMap()
        mailboxErrorByUuid = emptyMap()
        mailboxLastFetchedAtByUuid = emptyMap()
        invalidateMailboxRequests()
        mailboxRoutes = emptyMap()
        lastMailboxImportWarnings = emptyList()
    }

    fun selectVaultFile(file: File) {
        if (isUnlocked || isBusy) lockVault()
        if (updateActiveProfileAndPersist { it.copy(vaultFilePath = file.absolutePath) }) {
            applySelectedProfile()
        }
    }

    fun selectKeyFile(file: File?): Boolean {
        if (isUnlocked || isBusy) lockVault()
        if (!updateActiveProfileAndPersist { it.copy(keyFilePath = file?.absolutePath.orEmpty()) }) return false
        selectedKeyFile = file
        unlockError = null
        return true
    }

    private fun applySelectedProfile() {
        syncConfigGeneration.incrementAndGet()
        advanceSession()
        clearSensitiveSessionState()
        privateDeviceRevoked = false
        currentVaultFile = File(preferences.lastVaultPath)
        selectedKeyFile = preferences.lastKeyFilePath.takeIf { it.isNotBlank() }?.let(::File)
        snapshots = backupManager.listSnapshots()
        unlockError = null
    }

    private fun activateProfile(target: VaultProfile, profiles: List<VaultProfile>): Boolean {
        val next = profileManager.activate(preferences, target, profiles)
        if (isUnlocked || isBusy) lockVault()
        if (!persistPreferences(next)) return false
        applySelectedProfile()
        showMessage("已切换至「${target.name}」，请输入该库主密码解锁")
        return true
    }

    fun switchToVaultProfile(profileId: String) {
        if (profileId == preferences.activeProfileId) return
        val target = vaultProfiles.firstOrNull { it.id == profileId } ?: return
        activateProfile(target, vaultProfiles)
    }

    fun createVaultProfile(name: String, category: VaultCategory, existingFile: File? = null) {
        val target = profileManager.create(name, category, existingFile)
        activateProfile(target, vaultProfiles + target)
    }

    fun renameVaultProfile(profileId: String, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty() || vaultProfiles.none { it.id == profileId }) return
        val updated = vaultProfiles.map { if (it.id == profileId) it.copy(name = clean) else it }
        if (persistPreferences(preferences.copy(vaultProfiles = updated))) {
            showMessage("密码库档案已重命名为「$clean」")
        }
    }

    fun removeVaultProfile(profileId: String) {
        if (vaultProfiles.size <= 1) return showMessage("至少需保留 1 个密码库档案")
        val target = vaultProfiles.firstOrNull { it.id == profileId } ?: return
        val remaining = vaultProfiles.filterNot { it.id == profileId }
        val saved = if (profileId == preferences.activeProfileId) activateProfile(remaining.first(), remaining)
            else persistPreferences(preferences.copy(vaultProfiles = remaining))
        if (saved) showMessage("已移除「${target.name}」，磁盘上的密码库文件完整保留")
    }

    private fun updateActiveProfileAndPersist(transform: (VaultProfile) -> VaultProfile): Boolean =
        persistPreferences(profileManager.activate(preferences, transform(activeProfile), vaultProfiles))

    /**
     * 安全生成全新的独立 .keyx 密钥文件（绝不覆盖已有密钥文件）。
     */
    fun generateUniqueKeyFile(prefix: String = "vaultkeep_key") {
        if (isUnlocked || currentVaultFile.length() > 0) {
            showMessage("现有密码库请使用「更换主密码与密钥文件」，原绑定未变化")
            return
        }
        generateKeyForBinding(prefix) { file, message ->
            if (file != null) selectKeyFile(file)
            showMessage(message)
        }
    }

    fun generateKeyForBinding(prefix: String, onResult: (File?, String) -> Unit) {
        val gen = sessionGeneration.get()
        val selected = selectedKeyFile
        val (file, bytes) = runCatching { KeyFileGenerator.generateUniqueKeyFile(appDataDir, prefix) }
            .getOrElse { return onResult(null, "生成密钥失败") }
        if (platformBridge.isDesktop) {
            bytes.fill(0)
            return onResult(file, "已生成 ${file.name}，请单独离线备份")
        }
        // SAF must confirm the external copy before this Android-only key can be selected.
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        bytes.fill(0)
        saveKeyCopy(file, gen, digest) { ok, msg ->
            val verified = ok && gen == sessionGeneration.get() && selected == selectedKeyFile &&
                runCatching { java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).contentEquals(digest) }.getOrDefault(false)
            if (!verified) file.delete()
            if (gen == sessionGeneration.get()) {
                if (verified) onResult(file, msg) else onResult(null, "未完成密钥备份校验，已取消绑定")
            }
        }
    }

    private fun saveKeyCopy(file: File, gen: Long, digest: ByteArray, result: (Boolean, String) -> Unit) {
        platformBridge.saveBytesToPickedFile(
            kind = com.vaultkeep.app.platform.ExportKind.KEY_FILE,
            protectedFiles = protectedExportFiles() + file,
            title = "备份独立密钥，请单独离线保存",
            defaultFileName = "vaultkeep_key_${System.currentTimeMillis()}.keyx",
            bytesProvider = {
                check(gen == sessionGeneration.get())
                val data = file.readBytes()
                check(data.isNotEmpty() && gen == sessionGeneration.get() &&
                    java.security.MessageDigest.getInstance("SHA-256").digest(data).contentEquals(digest))
                data
            },
            onResult = result
        )
    }

    fun backupCurrentKey() = requestAuthentication("单独备份当前密钥文件，请勿与密码库一同上传") {
        val key = selectedKeyFile ?: return@requestAuthentication
        val gen = sessionGeneration.get()
        val expected = activeCredentials?.keyFileBytes ?: return@requestAuthentication
        platformBridge.saveBytesToPickedFile(
            kind = com.vaultkeep.app.platform.ExportKind.KEY_FILE,
            protectedFiles = protectedExportFiles(),
            title = "备份独立密钥，请单独离线保存",
            defaultFileName = "vaultkeep_key_${System.currentTimeMillis()}.keyx",
            bytesProvider = {
                check(gen == sessionGeneration.get() && isUnlocked && key == selectedKeyFile)
                expected.copyOf()
            },
            onResult = { _, msg -> if (gen == sessionGeneration.get()) showMessage(msg) }
        )
    }

    fun createNewVault(vaultName: String, masterPassword: String) {
        if (preferenceProblem != null) return
        com.vaultkeep.core.crypto.MasterPasswordPolicy.error(masterPassword)?.let {
            unlockError = it
            return
        }
        val keyFileSnapshot = selectedKeyFile
        if (keyFileSnapshot != null && (!keyFileSnapshot.exists() || keyFileSnapshot.length() == 0L)) {
            unlockError = "已选中的密钥文件不存在或为空（0 字节），请重新选择或清除后再创建"
            return
        }
        val gen = advanceSession()
        val initialVaultFile = currentVaultFile
        val targetBackupMgr = backupManager
        beginBusy(gen, "正在使用 Argon2id 创建 KDBX 4.1 加密库...")
        unlockError = null

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val keyBytes = keyFileSnapshot?.let { kf ->
                        val b = kf.readBytes()
                        require(b.isNotEmpty()) { "密钥文件为空（0 字节），拒绝创建" }
                        b
                    }
                    val creds = VaultCredentials(
                        masterPassword = masterPassword,
                        keyFileBytes = keyBytes,
                        keyFileName = keyFileSnapshot?.name
                    )
                    // 路径隔离保护（P0-3）：若目标路径已存在真实密码库，自动分配全新独立文件名，绝不静默覆盖旧库！
                    var targetFile = initialVaultFile
                    if (targetFile.exists() && targetFile.length() > 0L) {
                        val parent = targetFile.parentFile ?: appDataDir
                        val stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
                            .withZone(java.time.ZoneId.systemDefault())
                            .format(java.time.Instant.now())
                        targetFile = File(parent, "vault_$stamp.kdbx")
                        var idx = 1
                        while (targetFile.exists()) {
                            targetFile = File(parent, "vault_${stamp}_$idx.kdbx")
                            idx++
                        }
                    }
                    val fresh = repository.createNewVault(vaultName = vaultName.ifBlank { "我的密码库" })
                    val lock = SyncCoordinator.lockForFile(targetFile)
                    val (reloaded, savedSha, meta) = synchronized(lock) {
                        if (gen != sessionGeneration.get()) {
                            throw IllegalStateException("会话已切换，取消新建写入")
                        }
                        val savedBytes = repository.saveToFile(targetFile, fresh, creds, targetBackupMgr)
                        // 重读一次确保携带原生 Kotpass 树，后续无损写入
                        val r = repository.loadFromFile(targetFile, creds)
                        val storageKey = baselineKeyFor(r.rootGroupUuid, targetFile)
                        val m = baselineStore.recordLocalMutation(r.rootGroupUuid, storageKey = storageKey)
                        Triple(r, targetBackupMgr.sha256Hex(savedBytes), m)
                    }
                    Triple(creds, reloaded, Triple(targetFile, meta, savedSha))
                }
            }
            endBusy(gen)
            if (gen != sessionGeneration.get()) return@launch
            result.onSuccess { (creds, created, fileMetaSha) ->
                val (createdFile, meta, savedSha) = fileMetaSha
                currentVaultFile = createdFile
                activeCredentials = creds
                latestCommittedVault = created
                vaultData = created
                // 新库尚未与服务器同步确认，共同基线必须为 null（P0-1 修复）
                lastSyncedBaselineVault = null
                lastSyncedEtag = null
                lastKnownLocalDiskSha256 = savedSha
                confirmedServerVersion = null
                pendingLocalUploadCount = meta.pendingMutationCount
                awaitingRestoreApproval = false
                pendingConflicts = emptyList()
                isUnlocked = true
                onVaultUnlocked(created, triggerInitialPull = false)
                refreshAuditAndSnapshots()
                updateActiveProfileAndPersist {
                    it.copy(
                        name = vaultName.ifBlank { it.name },
                        vaultFilePath = currentVaultFile.absolutePath,
                        keyFilePath = keyFileSnapshot?.absolutePath.orEmpty()
                    )
                }
                recordUserActivity()
                showMessage("KDBX 4.1 密码库创建成功（文件：${createdFile.name}）")
                scheduleDebouncedAutoUpload()
            }.onFailure { err ->
                unlockError = "创建失败：${err.message}"
            }
        }
    }

    fun unlockVault(masterPassword: String) {
        if (preferenceProblem != null) return
        if (masterPassword.isEmpty()) {
            unlockError = "请输入主密码"
            return
        }
        val targetFile = currentVaultFile
        val keyFileSnapshot = selectedKeyFile
        if (!targetFile.exists()) {
            unlockError = "未找到密码库文件：${targetFile.name}，请先创建或选择已有 .kdbx 文件"
            return
        }
        if (keyFileSnapshot != null && (!keyFileSnapshot.exists() || keyFileSnapshot.length() == 0L)) {
            unlockError = "已绑定的密钥文件（${keyFileSnapshot.name}）已丢失或为空（0 字节），请重新选择"
            return
        }
        val gen = advanceSession()
        val targetBackupMgr = backupManager
        val expectedBinding = SyncBaselineStore.bindingKeyFor(preferences.syncConfig)
        beginBusy(gen, "正在通过 Argon2id 解密 KDBX 密码库...")
        unlockError = null

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val keyBytes = keyFileSnapshot?.let { kf ->
                        val b = kf.readBytes()
                        require(b.isNotEmpty()) { "选中的密钥文件为空（0 字节），拒绝解锁" }
                        b
                    }
                    val creds = VaultCredentials(
                        masterPassword = masterPassword,
                        keyFileBytes = keyBytes,
                        keyFileName = keyFileSnapshot?.name
                    )
                    val (loaded, diskSha) = synchronized(SyncCoordinator.lockForFile(targetFile)) {
                        val rawBytes = targetFile.readBytes()
                        repository.decodeBytes(rawBytes, creds) to targetBackupMgr.sha256Hex(rawBytes)
                    }
                    // 按「库 UUID + 磁盘路径」独立隔离加载持久化的共同基线、待上传计数与冲突队列，并一次性承接旧版布局迁移（B08 修复）
                    val storageKey = baselineKeyFor(loaded.rootGroupUuid, targetFile)
                    val legacyBaseMig = baselineStore.claimLegacyLayoutIfNeeded(loaded.rootGroupUuid, storageKey)
                    conflictStore.claimLegacyStorageIfNeeded(loaded.rootGroupUuid, storageKey, creds)

                    // 若存在旧版明文冲突文件，先认证加密并反向验真后再安全清理旧文件；记录任何迁移或损坏告警供界面明确提示
                    val migrationRes = conflictStore.migrateLegacyPlaintextIfNeeded(
                        vaultUuid = loaded.rootGroupUuid,
                        credentials = creds,
                        storageKey = storageKey
                    )
                    val conflictLoad = conflictStore.loadDetailed(
                        vaultUuid = loaded.rootGroupUuid,
                        vault = loaded,
                        credentials = creds,
                        storageKey = storageKey
                    )
                    val baseLoad = baselineStore.loadBaselineVaultDetailed(
                        vaultUuid = loaded.rootGroupUuid,
                        credentials = creds,
                        codec = repository,
                        expectedBindingKey = expectedBinding,
                        storageKey = storageKey
                    )
                    val notices = buildList {
                        if (legacyBaseMig.migrated && legacyBaseMig.migratedPendingCount > 0) {
                            add("已从旧版同步元数据迁移 ${legacyBaseMig.migratedPendingCount} 条待上传记录")
                        }
                        legacyBaseMig.warning?.let { add(it) }
                        baseLoad.warningMessage?.let { add(it) }
                        if (migrationRes.legacyFilePresent && !migrationRes.legacyFileCleaned) {
                            add("旧版明文冲突文件迁移未完成（${migrationRes.error ?: "请检查权限"}），原文件已保留，请勿将其附入诊断包")
                        }
                        conflictLoad.warningMessage?.let { add(it) }
                    }.takeIf { it.isNotEmpty() }?.joinToString("；")

                    Pair(
                        Triple(creds, loaded, diskSha),
                        Triple(baseLoad, conflictLoad.records, notices)
                    )
                }
            }
            endBusy(gen)
            if (gen != sessionGeneration.get()) return@launch
            result.onSuccess { (sessionTriple, syncTriple) ->
                val (creds, loaded, diskSha) = sessionTriple
                val (baseLoad, loadedConflicts, unlockNotice) = syncTriple
                val persistedBase = baseLoad.baselineVault
                val baseMeta = baseLoad.metadata
                activeCredentials = creds
                latestCommittedVault = loaded
                vaultData = loaded
                lastSyncedBaselineVault = persistedBase
                lastSyncedEtag = if (persistedBase != null) baseMeta.confirmedEtag else null
                lastKnownLocalDiskSha256 = diskSha
                confirmedServerVersion = PrivateSyncClient.parseVersionFromEtag(lastSyncedEtag).takeIf { it > 0L }
                entrySyncedVersions = baseMeta.entrySyncedVersions
                if (lastSyncEpochMillis == null && persistedBase != null && baseMeta.updatedAtEpochMillis > 0L) {
                    lastSyncEpochMillis = baseMeta.updatedAtEpochMillis
                }
                pendingLocalUploadCount = baseMeta.pendingMutationCount
                awaitingRestoreApproval = baseMeta.awaitingRestoreApproval || baseLoad.metadataCorrupted
                pendingConflicts = loadedConflicts
                isUnlocked = true
                if (!unlockNotice.isNullOrBlank()) {
                    showMessage("安全提醒：$unlockNotice")
                }
                onVaultUnlocked(loaded, triggerInitialPull = true)
                refreshAuditAndSnapshots()
                updateActiveProfileAndPersist {
                    it.copy(
                        vaultFilePath = targetFile.absolutePath,
                        keyFilePath = keyFileSnapshot?.absolutePath.orEmpty()
                    )
                }
                recordUserActivity()
            }.onFailure {
                unlockError = "解锁失败：请检查主密码或密钥文件（.keyx）是否正确"
            }
        }
    }

    fun unlockWithBiometric() {
        val generation = sessionGeneration.get()
        platformBridge.authenticateBiometricUnlock(
            vaultPath = currentVaultFile.absolutePath,
            onSuccess = { recoveredPassword -> if (generation == sessionGeneration.get()) unlockVault(recoveredPassword) },
            onError = { err -> if (generation == sessionGeneration.get()) unlockError = err }
        )
    }

    fun toggleBiometricUnlock(enable: Boolean) {
        val path = currentVaultFile.absolutePath
        if (!enable) {
            platformBridge.clearBiometricUnlock(path)
            showMessage("已关闭本机生物识别快速解锁")
            return
        }
        val pwd = activeCredentials?.masterPassword
        if (pwd.isNullOrEmpty()) {
            showMessage("请先解锁密码库后再开启生物识别")
            return
        }
        platformBridge.enrollBiometricUnlock(path, pwd) { _, msg -> showMessage(msg) }
    }

    fun hasBiometricEnrolled(): Boolean =
        platformBridge.hasSavedBiometricUnlock(currentVaultFile.absolutePath)

    fun lockVault(reason: String? = null) {
        // 递增会话代次，使所有在途异步同步/导入回调立即失效
        advanceSession()
        syncConfigGeneration.incrementAndGet()
        debouncedUploadJob?.cancel()
        debouncedUploadJob = null
        stopPrivateEventSocket()
        stopLanSyncServer()
        stopBrowserBridgeServer()
        clearSensitiveSessionState()
        isUnlocked = false
        isBusy = false
        busyMessage = ""
        searchQuery = ""
        searchFocusRequested = false
        InMemorySessionVault.clear()
        InMemorySessionVault.setForegroundResumeHook(null)
        platformBridge.clearClipboardNow()
        if (reason != null) {
            showMessage(reason)
        }
    }

    private fun onVaultUnlocked(loaded: VaultData, triggerInitialPull: Boolean) {
        InMemorySessionVault.update(loaded)
        InMemorySessionVault.refreshActivityDeadline(preferences.autoLockSeconds)
        restoreMailboxCacheForVault(loaded)
        InMemorySessionVault.setAutoSaveHandler { payload ->
            val resp = upsertCredentialFromExternal(
                BridgeSaveRequest(
                    title = payload.title,
                    url = payload.url,
                    username = payload.username,
                    password = payload.password
                ),
                androidPackage = payload.androidPackage,
                sourceLabel = "Android 自动保存", fromAndroid = true
            )
            resp.saved
        }
        InMemorySessionVault.setForegroundResumeHook {
            checkAutoLockTimeout()
            if (isUnlocked) {
                checkRemoteHeadAndPullIfNeeded(silent = true)
            }
        }
        if (platformBridge.isDesktop && preferences.browserBridgeEnabled) {
            startBrowserBridgeServer()
        }
        // 自动将当前库 rootGroupUuid 绑定为方案 B 的远端库 ID（若尚未指定）
        val cfg = preferences.syncConfig
        if (cfg.mode == SyncMode.PRIVATE_SYNC_V1 && cfg.privateSyncAccessToken.isNotBlank()) {
            if (cfg.privateSyncVaultId.isBlank()) {
                updateActiveProfileAndPersist { it.copy(syncConfig = cfg.copy(privateSyncVaultId = loaded.rootGroupUuid)) }
            }
            if (cfg.syncEnabled) {
                if (cfg.realtimePushEnabled) {
                    startPrivateEventSocket()
                } else {
                    privateWsStatusText = "⚪ 实时推送已关闭（仅按定时/手动同步）"
                }
                refreshVaultSyncStatus()
                refreshAuthorizedDevices()
            } else {
                privateWsStatusText = "⚪ 同步总开关已关闭"
            }
        }
        if (triggerInitialPull && !awaitingRestoreApproval &&
            (preferences.syncConfig.autoPullOnUnlock || (preferences.syncConfig.autoSyncOnSave && pendingLocalUploadCount > 0))
        ) {
            checkRemoteHeadAndPullIfNeeded(silent = true)
        }
    }

    // ==================== 方案 B（PRIVATE_SYNC_V1）配对、WebSocket 实时推送与设备吊销 ====================

    private fun buildPrivateSyncClient(cfg: SyncConfig = preferences.syncConfig): PrivateSyncClient? {
        if (cfg.privateSyncUrl.isBlank() || cfg.privateSyncAccessToken.isBlank()) return null
        val vid = cfg.privateSyncVaultId.ifBlank { vaultData?.rootGroupUuid ?: "vault_default" }
        return PrivateSyncClient(
            baseUrl = cfg.privateSyncUrl,
            accessToken = cfg.privateSyncAccessToken,
            vaultId = vid,
            tlsCertSha256Pin = cfg.privateSyncCertPin
        )
    }

    /**
     * 粘贴 `vaultkeep-pair://v1/...` 配对码完成单设备独立授权；
     * 若 downloadToLocal=true（用于新手机/新电脑加入已有库），授权后自动拉取远端 .kdbx 密文到本地等待输入主密码解锁！
     */
    fun redeemPrivatePairingBundle(
        bundleText: String,
        deviceName: String,
        downloadToLocal: Boolean = false,
        onComplete: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        val bundle = runCatching { PrivatePairingCodec.decode(bundleText) }.getOrElse { err ->
            val msg = "配对码解析失败：${err.message}"
            showMessage(msg)
            onComplete(false, msg)
            return
        }

        val platformLabel = if (platformBridge.isDesktop) "Windows" else "Android"
        val cleanName = deviceName.trim().ifBlank { if (platformBridge.isDesktop) "Windows 电脑" else "Android 手机" }
        val gen = sessionGeneration.get()
        val targetBackupMgr = backupManager
        beginBusy(gen, "正在与私人同步服安全配对授权...")

        scope.launch {
            val redeemRes = PrivateSyncClient.redeemInvite(
                baseUrl = bundle.baseUrl,
                tlsCertSha256Pin = bundle.tlsCertSha256Pin,
                inviteCode = bundle.inviteCode,
                deviceName = cleanName,
                platform = platformLabel
            )
            if (gen != sessionGeneration.get()) {
                endBusy(gen)
                return@launch
            }
            redeemRes.onFailure { err ->
                endBusy(gen)
                val msg = err.message ?: "设备配对失败"
                unlockError = msg
                showMessage(msg)
                onComplete(false, msg)
            }.onSuccess { resp ->
                val resolvedVaultId = resp.vaultId.ifBlank { bundle.vaultId }.ifBlank { vaultData?.rootGroupUuid.orEmpty() }
                val newCfg = preferences.syncConfig.copy(
                    mode = SyncMode.PRIVATE_SYNC_V1,
                    privateSyncUrl = bundle.baseUrl,
                    privateSyncCertPin = bundle.tlsCertSha256Pin,
                    privateSyncVaultId = resolvedVaultId,
                    privateSyncDeviceId = resp.deviceId,
                    privateSyncDeviceName = cleanName,
                    privateSyncAccessToken = resp.accessToken,
                    privateSyncServerId = resp.serverId,
                    privateSyncServerName = resp.displayName,
                    syncEnabled = true,
                    autoSyncOnSave = true,
                    autoPullOnUnlock = true
                )
                if (!updateActiveProfileAndPersist { it.copy(syncConfig = newCfg) }) {
                    endBusy(gen)
                    return@launch
                }
                privateDeviceRevoked = false
                currentDeviceCanManage = if (resp.hasRoleInfo) resp.canManage else null

                var downloadNote = ""
                if (downloadToLocal && resolvedVaultId.isNotBlank()) {
                    busyMessage = "配对成功，正在下载加密密码库..."
                    val client = buildPrivateSyncClient(newCfg)
                    val dlRes = client?.download()
                    if (gen != sessionGeneration.get()) {
                        endBusy(gen)
                        return@launch
                    }
                    if (dlRes == null || dlRes.isFailure) {
                        val dlErr = dlRes?.exceptionOrNull()?.message ?: "网络连接失败"
                        downloadNote = "，但拉取远端密文失败（$dlErr），请检查网络后重试"
                    } else {
                        val snapshot = dlRes.getOrNull()
                        if (snapshot != null) {
                            // 路径隔离保护（P0-3）：若同名文件已存在则分配新文件名，不覆盖已有本地库
                            var destFile = File(appDataDir, "synced_${resolvedVaultId.take(8)}.kdbx")
                            var suffix = 1
                            while (destFile.exists() && destFile.length() > 0L) {
                                destFile = File(appDataDir, "synced_${resolvedVaultId.take(8)}_$suffix.kdbx")
                                suffix++
                            }
                            synchronized(SyncCoordinator.lockForFile(destFile)) {
                                targetBackupMgr.atomicWriteKdbx(destFile, snapshot.bytes, createSnapshotBeforeOverwrite = true)
                            }
                            baselineStore.saveConfirmedBaseline(
                                vaultUuid = resolvedVaultId,
                                confirmedKdbxBytes = snapshot.bytes,
                                remoteEtag = snapshot.etag,
                                confirmedRevision = 0L,
                                remoteBindingKey = SyncBaselineStore.bindingKeyFor(newCfg),
                                storageKey = baselineKeyFor(resolvedVaultId, destFile)
                            )
                            selectVaultFile(destFile)
                            lastSyncedEtag = snapshot.etag
                            downloadNote = "并已下载加密密码库（${destFile.name}），请输入主密码解锁！"
                        } else {
                            downloadNote = "（远端尚无密文版本，可直接新建或打开本地库上传）"
                        }
                    }
                }

                endBusy(gen)
                val msg = "设备「$cleanName」已授权接入「${resp.displayName}」$downloadNote"
                lastSyncMessage = msg
                showMessage(msg)

                if (isUnlocked) {
                    startPrivateEventSocket()
                    refreshAuthorizedDevices()
                    syncNow(intent = SyncIntent.MANUAL, direction = SyncDirection.BIDIRECTIONAL)
                }
                onComplete(true, msg)
            }
        }
    }

    fun createNewDevicePairingBundle(deviceHint: String = "新设备", grantManage: Boolean = false) {
        val client = buildPrivateSyncClient() ?: run {
            showMessage("请先完成本机方案 B 设备授权")
            return
        }
        val gen = sessionGeneration.get()
        val expectedBinding = SyncBaselineStore.bindingKeyFor(preferences.syncConfig)
        beginBusy(gen, if (grantManage) "正在签发 10 分钟一次性管理员配对码..." else "正在签发 10 分钟一次性新设备配对码...")
        scope.launch {
            try {
                val res = client.createDeviceInvite(deviceHint = deviceHint, ttlSeconds = 600, grantManage = grantManage)
                if (gen != sessionGeneration.get() || SyncBaselineStore.bindingKeyFor(preferences.syncConfig) != expectedBinding) {
                    return@launch
                }
                res.onSuccess { inv ->
                    generatedPairingBundle = inv.pairingBundle
                    generatedPairingGrantsAdmin = inv.grantManage
                    showMessage(
                        if (inv.grantManage) "已生成一次性管理员设备配对码（10 分钟有效，使用一次后自动失效）"
                        else "已生成一次性新设备配对码（10 分钟有效，使用一次后自动失效）"
                    )
                }.onFailure { err ->
                    if (err is DeviceRevokedException) markDeviceRevoked()
                    showMessage("签发配对码失败：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    /**
     * 刷新整个工作区（workspace）的已授权设备列表（用于设备管理与批量清理，严格对应 `/v1/devices` 全量视图，E01 修复）。
     */
    fun refreshAuthorizedDevices() {
        val cfg = preferences.syncConfig
        val client = buildPrivateSyncClient(cfg) ?: return
        val gen = sessionGeneration.get()
        val expectedBinding = SyncBaselineStore.bindingKeyFor(cfg)
        val expectedDeviceId = cfg.privateSyncDeviceId
        scope.launch {
            val res = client.listDevices()
            if (gen != sessionGeneration.get() ||
                SyncBaselineStore.bindingKeyFor(preferences.syncConfig) != expectedBinding ||
                preferences.syncConfig.privateSyncDeviceId != expectedDeviceId
            ) {
                return@launch
            }
            res.onSuccess { resp ->
                val list = resp.devices.orEmpty()
                authorizedDevices = list
                currentDeviceCanManage = resp.currentDeviceIsAdmin
                    ?: list.firstOrNull { it.isCurrent }?.takeIf { it.hasRoleInfo }?.canManage
            }.onFailure { err ->
                if (err is DeviceRevokedException) markDeviceRevoked()
            }
        }
    }

    /**
     * 刷新当前单库（vaultId）的多设备版本回执状态（仅更新同步中心 `vaultSyncStatus`，绝不覆盖全工作区设备管理列表，E01 修复）。
     */
    fun refreshVaultSyncStatus() {
        val cfg = preferences.syncConfig
        val client = buildPrivateSyncClient(cfg) ?: return
        val gen = sessionGeneration.get()
        val expectedBinding = SyncBaselineStore.bindingKeyFor(cfg)
        val expectedDeviceId = cfg.privateSyncDeviceId
        scope.launch {
            val statusRes = client.fetchVaultSyncStatus()
            if (gen != sessionGeneration.get() ||
                SyncBaselineStore.bindingKeyFor(preferences.syncConfig) != expectedBinding ||
                preferences.syncConfig.privateSyncDeviceId != expectedDeviceId
            ) {
                return@launch
            }
            statusRes.onSuccess { st ->
                vaultSyncStatus = st
            }.onFailure { err ->
                if (err is DeviceRevokedException) markDeviceRevoked()
            }
        }
    }

    fun revokeAuthorizedDevice(targetDeviceId: String) {
        val cfg = preferences.syncConfig
        val client = buildPrivateSyncClient(cfg) ?: return
        val gen = sessionGeneration.get()
        val expectedBinding = SyncBaselineStore.bindingKeyFor(cfg)
        beginBusy(gen, "正在吊销设备授权并切断实时连接...")
        scope.launch {
            try {
                val res = client.revokeDevice(targetDeviceId)
                if (gen != sessionGeneration.get() || SyncBaselineStore.bindingKeyFor(preferences.syncConfig) != expectedBinding) {
                    return@launch
                }
                res.onSuccess {
                    showMessage("已吊销设备 $targetDeviceId 的访问令牌并切断其在线连接")
                    refreshAuthorizedDevices()
                    refreshVaultSyncStatus()
                }.onFailure { err ->
                    if (err is DeviceRevokedException) markDeviceRevoked()
                    showMessage("吊销失败：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    fun renameAuthorizedDevice(targetDeviceId: String, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) {
            showMessage("设备名称不能为空")
            return
        }
        val cfg = preferences.syncConfig
        val client = buildPrivateSyncClient(cfg) ?: return
        val gen = sessionGeneration.get()
        val expectedBinding = SyncBaselineStore.bindingKeyFor(cfg)
        beginBusy(gen, "正在更新设备名称...")
        scope.launch {
            try {
                val res = client.renameDevice(targetDeviceId, clean)
                if (gen != sessionGeneration.get() || SyncBaselineStore.bindingKeyFor(preferences.syncConfig) != expectedBinding) {
                    return@launch
                }
                res.onSuccess {
                    if (targetDeviceId == preferences.syncConfig.privateSyncDeviceId) {
                        updateActiveProfileAndPersist {
                            it.copy(syncConfig = it.syncConfig.copy(privateSyncDeviceName = clean))
                        }
                    }
                    showMessage("设备已重命名为「$clean」")
                    refreshAuthorizedDevices()
                    refreshVaultSyncStatus()
                }.onFailure { err ->
                    if (err is DeviceRevokedException) markDeviceRevoked()
                    showMessage("重命名失败：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    fun setAuthorizedDeviceAdminRole(targetDeviceId: String, makeAdmin: Boolean) {
        val cfg = preferences.syncConfig
        val client = buildPrivateSyncClient(cfg) ?: return
        val gen = sessionGeneration.get()
        val expectedBinding = SyncBaselineStore.bindingKeyFor(cfg)
        beginBusy(gen, if (makeAdmin) "正在授予设备管理员权限..." else "正在取消设备管理员权限...")
        scope.launch {
            try {
                val res = client.setDeviceAdminRole(targetDeviceId, makeAdmin)
                if (gen != sessionGeneration.get() || SyncBaselineStore.bindingKeyFor(preferences.syncConfig) != expectedBinding) {
                    return@launch
                }
                res.onSuccess { updated ->
                    if (targetDeviceId == preferences.syncConfig.privateSyncDeviceId) {
                        currentDeviceCanManage = updated.isAdmin
                        if (!updated.isAdmin) {
                            generatedPairingBundle = null
                            generatedPairingGrantsAdmin = false
                        }
                    }
                    showMessage(
                        if (updated.isAdmin) "已将该设备设为管理员（可签发新设备配对码并管理设备）"
                        else "已取消该设备的管理员权限（保留正常同步读写权限）"
                    )
                    refreshAuthorizedDevices()
                    refreshVaultSyncStatus()
                }.onFailure { err ->
                    if (err is DeviceRevokedException) markDeviceRevoked()
                    showMessage("权限调整失败：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    fun deleteAuthorizedDevice(targetDeviceId: String) {
        val cfg = preferences.syncConfig
        val client = buildPrivateSyncClient(cfg) ?: return
        val gen = sessionGeneration.get()
        val expectedBinding = SyncBaselineStore.bindingKeyFor(cfg)
        beginBusy(gen, "正在永久删除该设备记录...")
        scope.launch {
            try {
                val res = client.deleteDevice(targetDeviceId)
                if (gen != sessionGeneration.get() || SyncBaselineStore.bindingKeyFor(preferences.syncConfig) != expectedBinding) {
                    return@launch
                }
                res.onSuccess {
                    showMessage("已从服务器永久移除设备记录 $targetDeviceId")
                    refreshAuthorizedDevices()
                    refreshVaultSyncStatus()
                }.onFailure { err ->
                    if (err is DeviceRevokedException) markDeviceRevoked()
                    showMessage("删除设备失败：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    fun purgeRevokedAuthorizedDevices(deviceIds: List<String> = emptyList()) {
        val cfg = preferences.syncConfig
        val client = buildPrivateSyncClient(cfg) ?: return
        val gen = sessionGeneration.get()
        val expectedBinding = SyncBaselineStore.bindingKeyFor(cfg)
        val explicitIds = deviceIds.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        beginBusy(gen, "正在批量清理已吊销设备记录...")
        scope.launch {
            try {
                val res = client.purgeRevokedDevices(deviceIds = explicitIds)
                if (gen != sessionGeneration.get() || SyncBaselineStore.bindingKeyFor(preferences.syncConfig) != expectedBinding) {
                    return@launch
                }
                res.onSuccess { count ->
                    showMessage(
                        if (count > 0) "已清理 $count 台已吊销设备记录"
                        else "当前没有可清理的已吊销设备记录"
                    )
                    refreshAuthorizedDevices()
                    refreshVaultSyncStatus()
                }.onFailure { err ->
                    if (err is DeviceRevokedException) markDeviceRevoked()
                    showMessage("批量清理失败：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    fun disconnectPrivateSyncBinding() {
        // C03：先加密落盘清空后的同步配置；落盘失败则保持旧绑定与连接原状，绝不做半截清理
        val cleared = preferences.syncConfig.copy(
            privateSyncAccessToken = "",
            privateSyncDeviceId = "",
            privateSyncServerId = ""
        )
        if (!updateSyncConfig(cleared)) return
        stopPrivateEventSocket()
        privateDeviceRevoked = false
        authorizedDevices = emptyList()
        currentDeviceCanManage = null
        generatedPairingBundle = null
        generatedPairingGrantsAdmin = false
        showMessage("已断开本机与方案 B 服务器的绑定（本地与服务器密文均完好保留）")
    }

    fun startPrivateEventSocket() {
        stopPrivateEventSocket()
        val cfg = preferences.syncConfig
        if (!isUnlocked || cfg.mode != SyncMode.PRIVATE_SYNC_V1 || !cfg.syncEnabled || privateDeviceRevoked) {
            return
        }
        if (!cfg.realtimePushEnabled) {
            privateWsStatusText = "⚪ 实时推送已关闭（仅按定时/手动同步）"
            return
        }
        val client = buildPrivateSyncClient(cfg) ?: return
        val gen = sessionGeneration.get()
        privateWsStatusText = "正在连接实时推送..."

        privateEventSocket = client.openEventSocket(
            onConnected = {
                scope.launch {
                    if (gen != sessionGeneration.get()) return@launch
                    privateWsConnected = true
                    privateWsStatusText = "🟢 实时推送已连接（1-2秒级同步）"
                }
            },
            onVaultUpdated = { evt ->
                scope.launch {
                    if (gen != sessionGeneration.get() || awaitingRestoreApproval) return@launch
                    val curVaultId = preferences.syncConfig.privateSyncVaultId.ifBlank { vaultData?.rootGroupUuid.orEmpty() }
                    if (evt.vaultId == curVaultId && evt.etag != lastSyncedEtag) {
                        lastSyncMessage = "收到服务器实时更新推送，正在自动拉取合并..."
                        syncNow(intent = SyncIntent.AUTOMATIC, direction = SyncDirection.PULL, silentIfNoOp = false)
                    }
                }
            },
            onDeviceRevoked = {
                scope.launch {
                    if (gen != sessionGeneration.get()) return@launch
                    markDeviceRevoked()
                }
            },
            onDisconnected = { reason ->
                scope.launch {
                    if (gen != sessionGeneration.get()) return@launch
                    privateWsConnected = false
                    privateWsStatusText = "🟡 已断开（$reason），将自动重连"
                    scheduleWsReconnect(gen)
                }
            }
        )
    }

    private fun scheduleWsReconnect(expectedGen: Long) {
        wsReconnectJob?.cancel()
        wsReconnectJob = scope.launch {
            delay(8_000L)
            if (expectedGen == sessionGeneration.get() && isUnlocked &&
                preferences.syncConfig.mode == SyncMode.PRIVATE_SYNC_V1 &&
                preferences.syncConfig.syncEnabled &&
                preferences.syncConfig.realtimePushEnabled &&
                !privateDeviceRevoked
            ) {
                startPrivateEventSocket()
            }
        }
    }

    private fun stopPrivateEventSocket() {
        wsReconnectJob?.cancel()
        wsReconnectJob = null
        runCatching { privateEventSocket?.close(1000, "client stop") }
        privateEventSocket = null
        privateWsConnected = false
        privateWsStatusText = "⚪ 未连接"
    }

    private fun markDeviceRevoked() {
        syncConfigGeneration.incrementAndGet()
        privateDeviceRevoked = true
        stopPrivateEventSocket()
        privateWsStatusText = "🔴 本机授权已被服务器吊销"
        lastSyncMessage = "安全警告：本机设备访问令牌已被吊销，请重新授权配对"
        showMessage("安全警告：本机设备授权已被吊销，已停止同步")
    }

    fun setBrowserBridgeEnabled(enabled: Boolean) {
        if (!persistPreferences(preferences.copy(browserBridgeEnabled = enabled))) return
        if (enabled && isUnlocked && platformBridge.isDesktop) {
            startBrowserBridgeServer()
        } else {
            stopBrowserBridgeServer()
            if (!enabled) showMessage("已关闭浏览器插件本地桥接服务")
        }
    }

    fun regenerateBrowserBridgeToken() {
        val fresh = LocalBrowserBridgeServer.generateBridgeToken()
        if (!persistPreferences(preferences.copy(browserBridgeToken = fresh))) return
        if (browserBridgeRunning) {
            startBrowserBridgeServer()
        }
        showMessage("已重新生成浏览器插件配对令牌，请在 Chrome / Edge 扩展中更新令牌")
    }

    fun startBrowserBridgeServer() {
        if (!platformBridge.isDesktop) return
        stopBrowserBridgeServer()
        val token = preferences.browserBridgeToken.ifBlank {
            LocalBrowserBridgeServer.generateBridgeToken().also {
                if (!persistPreferences(preferences.copy(browserBridgeToken = it))) return
            }
        }
        val bridgeGeneration = sessionGeneration.get()
        lateinit var server: LocalBrowserBridgeServer
        server = LocalBrowserBridgeServer(
            port = preferences.browserBridgePort,
            bridgeToken = token,
            getVaultState = {
                checkAutoLockTimeout()
                if (isUnlocked && bridgeGeneration == sessionGeneration.get()) vaultData else null
            },
            onSaveCredential = { req ->
                upsertCredentialFromExternal(req, androidPackage = null, sourceLabel = "浏览器扩展",
                    bridgeGeneration = bridgeGeneration, confirm = server::validSave)
            },
            getSiteRules = { preferences.siteRules },
            onUpdateSiteRule = { rule -> upsertSiteRule(rule) },
            copySecret = { label, value ->
                check(isUnlocked && bridgeGeneration == sessionGeneration.get())
                platformBridge.copyToClipboard(label, value, true, preferences.clipboardClearSeconds)
            }
        )
        runCatching {
            browserBridge.start(server)
        }.onFailure { err ->
            showMessage("浏览器桥接端口 ${preferences.browserBridgePort} 启动失败：${err.message}")
        }
    }

    fun stopBrowserBridgeServer() = browserBridge.stop()

    @Synchronized
    fun upsertCredentialFromExternal(
        req: BridgeSaveRequest,
        androidPackage: String? = null,
        sourceLabel: String = "浏览器",
        fromAndroid: Boolean = false,
        bridgeGeneration: Long? = null,
        confirm: ((VaultData, BridgeSaveRequest) -> Boolean)? = null
    ): BridgeSaveResponse {
        checkAutoLockTimeout()
        val gen = sessionGeneration.get()
        if (!isUnlocked) return BridgeSaveResponse(false, "locked", "密码库处于锁定状态")
        val creds = activeCredentials ?: return BridgeSaveResponse(false, "locked", "凭据不可用")
        val targetFile = currentVaultFile
        val targetBackupMgr = backupManager

        return runCatching {
            val lock = SyncCoordinator.lockForFile(targetFile)
            val outcome = synchronized(lock) {
                if (gen != sessionGeneration.get() || activeCredentials !== creds) {
                    return@synchronized Quad(null, null, null, BridgeSaveResponse(false, "stale", "会话已锁定或切换，取消保存"))
                }
                val currentInMem = latestCommittedVault ?: vaultData
                    ?: return@synchronized Quad(null, null, null, BridgeSaveResponse(false, "locked", "密码库处于锁定状态"))
                val diskReconcile = reconcileDiskBeforeLocalWriteLocked(
                    targetFile = targetFile,
                    expectedVault = currentInMem,
                    expectedDiskSha = lastKnownLocalDiskSha256,
                    creds = creds,
                    backupMgr = targetBackupMgr
                )
                val current = when (diskReconcile) {
                    is LocalDiskReconcileResult.Abort -> {
                        return@synchronized Quad(null, null, null, BridgeSaveResponse(false, "aborted", diskReconcile.reason))
                    }
                    is LocalDiskReconcileResult.Ready -> diskReconcile.effectiveVault
                }
                val now = System.currentTimeMillis()
                val targetHost = LocalBrowserBridgeServer.extractNormalizedHost(req.url)
                val cleanTitle = req.title.trim().ifBlank { targetHost ?: androidPackage ?: "自动保存账号" }
                val cleanUser = req.username.trim()

                val normalizedTotp = req.totpUri.trim().takeIf { it.isNotBlank() }
                    ?.let { TotpEngine.normalizeToUri(it, fallbackIssuer = cleanTitle, fallbackAccount = cleanUser) }

                val matches = if (!fromAndroid) {
                    if (LocalBrowserBridgeServer.saveOrigin(req.url) == null ||
                        (bridgeGeneration != null && (gen != bridgeGeneration || confirm?.invoke(current, req) != true))) {
                        return@synchronized Quad(null, null, null, BridgeSaveResponse(false, "stale", "库或账号已变化，请重新提交"))
                    }
                    LocalBrowserBridgeServer.saveMatches(current, req.url, cleanUser)
                } else current.activeEntries().filter { e ->
                    val eHost = LocalBrowserBridgeServer.extractNormalizedHost(e.url)
                    val ePkg = e.customFields["android_package"]
                    val hostMatches = targetHost != null && eHost != null && eHost == targetHost
                    val pkgMatches = targetHost == null && !androidPackage.isNullOrBlank() && ePkg.equals(androidPackage, ignoreCase = true)
                    (hostMatches || pkgMatches) && e.username.equals(cleanUser, ignoreCase = true)
                }

                // 若已有完全一致的记录，直接幂等返回
                val exactMatch = matches.firstOrNull { e ->
                    e.password == req.password && (normalizedTotp == null || e.totpUri == normalizedTotp)
                }
                if (exactMatch != null) {
                    return@synchronized Quad(
                        null,
                        null,
                        null,
                        BridgeSaveResponse(true, "unchanged", "密码库中已有完全相同的账号密码", exactMatch.uuid)
                    )
                }

                val (updatedVault, action, entryUuid, msg) = if (matches.size == 1) {
                    val existing = matches.single()
                    val newCustom = existing.customFields.toMutableMap()
                    if (normalizedTotp != null) newCustom["otp"] = normalizedTotp
                    if (!androidPackage.isNullOrBlank()) newCustom["android_package"] = androidPackage
                    // F11：仅在密码实际发生变化时刷新/移除改密时间戳，其他字段改动严格保留原值
                    if (req.password != existing.password) {
                        if (req.password.isNotEmpty()) {
                            newCustom[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT] = now.toString()
                        } else {
                            newCustom.remove(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT)
                        }
                    }
                    val updatedEntry = existing.copy(
                        password = req.password,
                        url = req.url.ifBlank { existing.url },
                        customFields = newCustom,
                        lastModifiedEpochMillis = now,
                        history = (listOf(existing.toHistoryItem()) + existing.history).take(20)
                    )
                    Quad(
                        current.copy(
                            entries = current.entries.map { if (it.uuid == existing.uuid) updatedEntry else it },
                            metadata = current.metadata.copy(lastModifiedEpochMillis = now)
                        ),
                        "updated",
                        existing.uuid,
                        "已更新「${existing.title}」的密码（旧密码已留档历史）"
                    )
                } else {
                    // 0 条匹配，或存在多条同站点同用户名候选（歧义场景）：绝不盲目覆盖第一条，新建独立条目保留所有原记录！
                    val isAmbiguous = matches.size > 1
                    val autoGroupName = "浏览器自动保存"
                    val recycleUuids = current.recycleBinGroupUuids()
                    val existingGroup = current.groups.firstOrNull { !it.isRecycleBin && it.uuid !in recycleUuids && it.name == autoGroupName }
                    val (groupsAfter, targetGroupUuid) = if (existingGroup != null) {
                        current.groups to existingGroup.uuid
                    } else {
                        val g = VaultGroup(name = autoGroupName, parentUuid = current.rootGroupUuid, lastModifiedEpochMillis = now)
                        (current.groups + g) to g.uuid
                    }

                    val customFields = linkedMapOf<String, String>()
                    if (normalizedTotp != null) customFields["otp"] = normalizedTotp
                    if (!androidPackage.isNullOrBlank()) customFields["android_package"] = androidPackage
                    // F11：新建条目时仅在密码非空时写入改密时间戳
                    if (req.password.isNotEmpty()) {
                        customFields[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT] = now.toString()
                    }

                    val entryTitle = if (isAmbiguous) "$cleanTitle（自动保存新副本）" else cleanTitle
                    val entryNotes = buildString {
                        if (req.notes.isNotBlank()) append(req.notes.trim())
                        if (isAmbiguous) {
                            if (isNotEmpty()) append("\n")
                            append("检测到 ${matches.size} 条同站点同用户名的已有账号，已独立另存以防误覆盖原账号。")
                        }
                    }
                    val newEntry = VaultEntry(
                        groupUuid = targetGroupUuid,
                        title = entryTitle,
                        username = cleanUser,
                        password = req.password,
                        url = req.url.trim(),
                        notes = entryNotes,
                        tags = listOf("自动保存"),
                        customFields = customFields,
                        createdEpochMillis = now,
                        lastModifiedEpochMillis = now,
                        lastAccessedEpochMillis = now
                    )
                    Quad(
                        current.copy(
                            groups = groupsAfter,
                            entries = current.entries + newEntry,
                            metadata = current.metadata.copy(lastModifiedEpochMillis = now)
                        ),
                        "created",
                        newEntry.uuid,
                        if (isAmbiguous) "检测到多条同名候选账号，已独立另存为「$entryTitle」（未覆盖原有账号）"
                        else "已加密保存「$cleanTitle」"
                    )
                }

                if (gen != sessionGeneration.get() || activeCredentials !== creds) {
                    return@synchronized Quad(null, null, null, BridgeSaveResponse(false, "stale", "会话已锁定"))
                }
                // C14：先预提交同步元数据，再覆盖现网 .kdbx；密文写入失败立即回滚元数据
                val storageKey = baselineKeyFor(updatedVault.rootGroupUuid, targetFile)
                val (prevMeta, meta) = baselineStore.prepareLocalMutation(
                    updatedVault.rootGroupUuid,
                    storageKey = storageKey
                )
                val savedBytes = try {
                    repository.saveToFile(targetFile, updatedVault, creds, targetBackupMgr)
                } catch (writeErr: Exception) {
                    baselineStore.rollbackLocalMutation(storageKey, prevMeta)
                    throw writeErr
                }
                val savedSha = targetBackupMgr.sha256Hex(savedBytes)
                latestCommittedVault = updatedVault
                lastKnownLocalDiskSha256 = savedSha
                Quad(updatedVault, meta, savedSha, BridgeSaveResponse(true, action, msg, entryUuid))
            }

            val (committedVault, committedMeta, _, response) = outcome
            if (committedVault != null && committedMeta != null) {
                scope.launch {
                    if (gen != sessionGeneration.get()) return@launch
                    vaultData = committedVault
                    pendingLocalUploadCount = committedMeta.pendingMutationCount
                    InMemorySessionVault.update(committedVault)
                    InMemorySessionVault.refreshActivityDeadline(preferences.autoLockSeconds)
                    refreshAuditAndSnapshots()
                    showMessage("[$sourceLabel] ${response.message}")
                    scheduleDebouncedAutoUpload()
                }
            }
            response
        }.getOrElse { err ->
            BridgeSaveResponse(false, "error", "写入密码库失败：${err.message}")
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    fun importFromBrowserCsv(csvFile: File, cleanup: () -> Unit = {}) {
        val creds = activeCredentials ?: run { cleanup(); return }
        if (!isUnlocked || vaultData == null) {
            cleanup()
            return
        }
        val gen = sessionGeneration.get()
        val targetFile = currentVaultFile
        val targetBackupMgr = backupManager
        beginBusy(gen, "正在解析并导入 ${csvFile.name} ...")
        scope.launch {
            try {
                val res = mutationMutex.withLock {
                    withContext(Dispatchers.IO) {
                        try {
                            runCatching {
                                synchronized(SyncCoordinator.lockForFile(targetFile)) {
                                    if (gen != sessionGeneration.get() || activeCredentials !== creds) {
                                        throw IllegalStateException("会话已切换或锁定，取消 CSV 导入")
                                    }
                                    val baseInMem = latestCommittedVault ?: vaultData
                                        ?: throw IllegalStateException("密码库已锁定")
                                    val baseVault = when (
                                        val rec = reconcileDiskBeforeLocalWriteLocked(
                                            targetFile = targetFile,
                                            expectedVault = baseInMem,
                                            expectedDiskSha = lastKnownLocalDiskSha256,
                                            creds = creds,
                                            backupMgr = targetBackupMgr
                                        )
                                    ) {
                                        is LocalDiskReconcileResult.Abort -> throw IllegalStateException(rec.reason)
                                        is LocalDiskReconcileResult.Ready -> rec.effectiveVault
                                    }
                                    val summary = BrowserCsvImporter.importFile(csvFile, baseVault)
                                    var pendingCount = pendingLocalUploadCount
                                    var savedSha = lastKnownLocalDiskSha256
                                    if (summary.addedCount > 0 || summary.updatedCount > 0) {
                                        // C14：先预提交同步元数据，再覆盖现网 .kdbx；写入失败立即回滚元数据
                                        val storageKey = baselineKeyFor(summary.updatedVault.rootGroupUuid, targetFile)
                                        val (prevMeta, meta) = baselineStore.prepareLocalMutation(
                                            summary.updatedVault.rootGroupUuid,
                                            storageKey = storageKey
                                        )
                                        val savedBytes = try {
                                            repository.saveToFile(targetFile, summary.updatedVault, creds, targetBackupMgr)
                                        } catch (writeErr: Exception) {
                                            baselineStore.rollbackLocalMutation(storageKey, prevMeta)
                                            throw writeErr
                                        }
                                        savedSha = targetBackupMgr.sha256Hex(savedBytes)
                                        pendingCount = meta.pendingMutationCount
                                        latestCommittedVault = summary.updatedVault
                                        lastKnownLocalDiskSha256 = savedSha
                                    }
                                    Triple(summary, pendingCount, savedSha)
                                }
                            }
                        } finally {
                            runCatching { cleanup() }
                        }
                    }
                }
                if (gen != sessionGeneration.get()) return@launch
                res.onSuccess { (s, pendingCount, savedSha) ->
                    if (savedSha != null) lastKnownLocalDiskSha256 = savedSha
                    vaultData = s.updatedVault
                    if (s.addedCount > 0 || s.updatedCount > 0) pendingLocalUploadCount = pendingCount
                    InMemorySessionVault.update(s.updatedVault)
                    InMemorySessionVault.refreshActivityDeadline(preferences.autoLockSeconds)
                    refreshAuditAndSnapshots()
                    showMessage(
                        "导入完成（${s.detectedFormat}）：新增 ${s.addedCount} 条，更新 ${s.updatedCount} 条，跳过重复 ${s.skippedDuplicateCount} 条"
                    )
                    if (s.addedCount > 0 || s.updatedCount > 0) scheduleDebouncedAutoUpload()
                }.onFailure { err ->
                    showMessage("CSV 导入失败：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    fun filteredEntries(): List<VaultEntry> {
        val vault = vaultData ?: return emptyList()
        val base = when (activeFilter) {
            VaultFilter.ALL -> vault.activeEntries()
            VaultFilter.FAVORITES -> vault.activeEntries().filter { it.isFavorite }
            VaultFilter.RECENT -> vault.activeEntries().sortedByDescending { it.lastModifiedEpochMillis }.take(20)
            VaultFilter.RECYCLE_BIN -> vault.recycleBinEntries()
        }

        val groupFiltered = if (selectedGroupUuid != null && activeFilter != VaultFilter.RECYCLE_BIN) {
            base.filter { it.groupUuid == selectedGroupUuid }
        } else {
            base
        }

        val q = searchQuery.trim().lowercase()
        val searched = if (q.isEmpty()) {
            groupFiltered
        } else {
            groupFiltered.filter(VaultSearch(q)::matches)
        }

        return if (activeFilter == VaultFilter.RECENT) {
            searched
        } else {
            searched.sortedWith(
                compareByDescending<VaultEntry> { it.isFavorite }
                    .thenByDescending { it.lastModifiedEpochMillis }
            )
        }
    }

    /**
     * 保存单个账号（F01 + A04-1 + A04-3 + F11）：
     * - 通过 [onResult] 在主线程精确回调一次最终结果（拦截时保留表单草稿）；
     * - 新建分支对同 UUID 重复提交做幂等判定，绝不重复追加或静默覆盖；
     * - 更新分支在旧表单/同秒外部对账场景下严格三方合并；
     * - 仅在密码实际变化时刷新 `vk_pwd_changed_at`。
     */
    fun saveEntry(
        entry: VaultEntry,
        isNew: Boolean,
        baseSnapshot: VaultEntry? = null,
        onResult: (SaveEntryOutcome) -> Unit = {}
    ) {
        if (!isUnlocked || vaultData == null || activeCredentials == null) {
            onResult(SaveEntryOutcome(SaveEntryStatus.LOCKED_OR_STALE, "密码库已锁定，当前表单草稿已保留"))
            return
        }
        val delivered = AtomicBoolean(false)
        fun deliver(outcome: SaveEntryOutcome) {
            if (delivered.compareAndSet(false, true)) onResult(outcome)
        }
        val outcomeRef = AtomicReference<SaveEntryOutcome?>(null)
        var ancestorUuidToClear: String? = null

        commitVaultTransformWithDiskContext(
            successMessage = if (isNew) "已保存新账号「${entry.title}」" else "已更新「${entry.title}」",
            onAborted = {},
            outcomeRef = outcomeRef,
            onOutcome = { outcome -> deliver(outcome) },
            onCommitted = { ancestorUuidToClear?.let { reconciledExternalAncestors.remove(it) } }
        ) { current, preReconcile, diskChanged ->
            if (isNew) {
                val existingSameId = current.entries.firstOrNull { it.uuid == entry.uuid }
                if (existingSameId != null) {
                    return@commitVaultTransformWithDiskContext if (hasSameUserContentIgnoringInternalMeta(existingSameId, entry)) {
                        // A04-3：幂等重复提交，不重复追加、不落盘、不报错
                        outcomeRef.set(
                            SaveEntryOutcome(SaveEntryStatus.NO_CHANGE, "该账号已保存，已跳过重复新建", existingSameId)
                        )
                        null to null
                    } else {
                        val reason = "该条目 UUID 已存在且内容不同，已阻止重复新建"
                        outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.CONFLICT_NEEDS_REVIEW, reason, existingSameId))
                        null to reason
                    }
                }

                val now = System.currentTimeMillis()
                // F11：新建时仅在密码非空时记录改密时间戳
                val nextCustom = if (entry.password.isNotEmpty()) {
                    entry.customFields + (VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT to now.toString())
                } else {
                    entry.customFields - VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT
                }
                val createdEntry = entry.copy(
                    customFields = nextCustom,
                    createdEpochMillis = now,
                    lastModifiedEpochMillis = now
                )
                outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.SAVED, "已保存新账号「${createdEntry.title}」", createdEntry))
                return@commitVaultTransformWithDiskContext current.copy(
                    entries = current.entries + createdEntry,
                    metadata = current.metadata.copy(lastModifiedEpochMillis = now)
                ) to null
            }

            val existing = current.entries.firstOrNull { it.uuid == entry.uuid }
            if (existing == null) {
                val reason = "目标账号已不存在（可能已被删除），已取消更新"
                outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.CONFLICT_NEEDS_REVIEW, reason))
                return@commitVaultTransformWithDiskContext null to reason
            }

            var conflictReasonOut: String? = null
            val candidate: VaultEntry? = when {
                // a) 旧表单明确携带保存前快照：以快照为祖先做三方合并
                baseSnapshot != null && !hasSameUserContentIgnoringInternalMeta(existing, baseSnapshot) -> {
                    val (merged, reason) = mergeStaleFormEntry(baseSnapshot.toHistoryItem(), existing, entry)
                    if (merged == null) conflictReasonOut = reason ?: "编辑表单与最新版本冲突，已取消保存"
                    merged
                }
                // b) 表单时间戳落后：从历史 / 对账前内存 / 本会话外部祖先中查找共同祖先
                entry.lastModifiedEpochMillis < existing.lastModifiedEpochMillis -> {
                    val ancestor = findStaleAncestorForEntry(existing, preReconcile, entry)
                    if (ancestor == null) {
                        conflictReasonOut = "编辑表单基于旧版本，该账号已被更新，已取消覆盖"
                        null
                    } else {
                        val (merged, reason) = mergeStaleFormEntry(ancestor, existing, entry)
                        if (merged == null) conflictReasonOut = reason ?: "编辑表单与最新版本冲突，已取消保存"
                        merged
                    }
                }
                // c) 磁盘被同库外部写入器修改：与对账前内存版本做三方合并
                diskChanged -> {
                    val preExisting = preReconcile.entries.firstOrNull { it.uuid == entry.uuid }
                    if (preExisting != null && !existing.hasSameContentAs(preExisting)) {
                        val (merged, reason) = mergeStaleFormEntry(preExisting.toHistoryItem(), existing, entry)
                        if (merged == null) conflictReasonOut = reason ?: "磁盘文件与当前表单存在字段冲突，已取消覆盖"
                        merged
                    } else {
                        entry
                    }
                }
                // d) 本会话此前保存已提前采纳外部同秒修改：仍需三方合并而不是直接覆盖
                else -> {
                    val extAnc = findReconciledExternalAncestor(existing, entry)
                    if (extAnc == null) {
                        entry
                    } else {
                        val (merged, reason) = mergeStaleFormEntry(extAnc, existing, entry)
                        if (merged == null) conflictReasonOut = reason ?: "本会话已采纳外部同秒修改，与当前表单存在冲突，已取消覆盖"
                        merged
                    }
                }
            }

            if (candidate == null) {
                val reason = conflictReasonOut ?: "编辑表单与最新版本冲突，已取消保存"
                outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.CONFLICT_NEEDS_REVIEW, reason, existing))
                return@commitVaultTransformWithDiskContext null to reason
            }

            if (hasSameUserContentIgnoringInternalMeta(existing, candidate)) {
                outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.NO_CHANGE, "内容无变化，已跳过重复写入", existing))
                return@commitVaultTransformWithDiskContext null to null
            }

            val now = maxOf(System.currentTimeMillis(), existing.lastModifiedEpochMillis + 1L)
            val nextCustom = candidate.customFields.toMutableMap()
            if (candidate.password != existing.password) {
                // F11：密码真实变化才会刷新改密时间戳
                if (candidate.password.isNotEmpty()) {
                    nextCustom[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT] = now.toString()
                } else {
                    nextCustom.remove(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT)
                }
            } else {
                // 仅改备注/标签/收藏/标题等：严格保持原有改密时间戳不变
                val keptStamp = existing.customFields[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT]
                if (keptStamp != null) {
                    nextCustom[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT] = keptStamp
                } else {
                    nextCustom.remove(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT)
                }
            }
            val updatedEntry = candidate.copy(
                customFields = nextCustom,
                createdEpochMillis = existing.createdEpochMillis,
                lastModifiedEpochMillis = now,
                history = (listOf(existing.toHistoryItem()) + existing.history).take(20)
            )
            ancestorUuidToClear = existing.uuid
            outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.SAVED, "已更新「${updatedEntry.title}」", updatedEntry))
            current.copy(
                entries = current.entries.map { if (it.uuid == existing.uuid) updatedEntry else it },
                metadata = current.metadata.copy(lastModifiedEpochMillis = now)
            ) to null
        }
    }

    /**
     * 用户可见内容一致性比较（忽略 `vk_pwd_changed_at` 等内部元数据，避免无意义冲突/重复新建）。
     */
    private fun hasSameUserContentIgnoringInternalMeta(a: VaultEntry, b: VaultEntry): Boolean {
        return a.title == b.title &&
            a.username == b.username &&
            a.password == b.password &&
            a.url == b.url &&
            a.notes == b.notes &&
            a.tags == b.tags &&
            a.isFavorite == b.isFavorite &&
            a.groupUuid == b.groupUuid &&
            a.expires == b.expires &&
            a.expiryEpochMillis == b.expiryEpochMillis &&
            (a.customFields - VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT) ==
            (b.customFields - VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT)
    }

    private fun historyItemHasSameUserContent(item: EntryHistoryItem, entry: VaultEntry): Boolean {
        return item.title == entry.title &&
            item.username == entry.username &&
            item.password == entry.password &&
            item.url == entry.url &&
            item.notes == entry.notes &&
            item.tags == entry.tags &&
            (item.groupUuid == null || item.groupUuid == entry.groupUuid) &&
            (item.isFavorite == null || item.isFavorite == entry.isFavorite) &&
            (item.expires == null || item.expires == entry.expires) &&
            (item.expiryEpochMillis == null || item.expiryEpochMillis == entry.expiryEpochMillis) &&
            (item.customFields - VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT) ==
            (entry.customFields - VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT)
    }

    /**
     * 旧表单共同祖先查找（A04-1）：历史（同毫秒 → 同秒）→ 对账前内存（同毫秒 → 同秒）→ 本会话外部对账祖先（同毫秒 → 同秒）。
     */
    private fun findStaleAncestorForEntry(
        existing: VaultEntry,
        preReconcile: VaultData,
        submitted: VaultEntry
    ): EntryHistoryItem? {
        val ts = submitted.lastModifiedEpochMillis
        return existing.history.firstOrNull { it.modifiedEpochMillis == ts }
            ?: existing.history.firstOrNull { (it.modifiedEpochMillis / 1000L) == (ts / 1000L) }
            ?: preReconcile.entries.firstOrNull {
                it.uuid == submitted.uuid && (
                    it.lastModifiedEpochMillis == ts ||
                        (it.lastModifiedEpochMillis / 1000L) == (ts / 1000L)
                    )
            }?.toHistoryItem()
            ?: reconciledExternalAncestors[submitted.uuid]?.let { list ->
                synchronized(list) {
                    list.firstOrNull { it.modifiedEpochMillis == ts }
                        ?: list.firstOrNull { (it.modifiedEpochMillis / 1000L) == (ts / 1000L) }
                }
            }
    }

    /**
     * 查找本会话此前对账时留存、与当前条目内容不同且时间戳同毫秒/同秒的外部祖先（A04-1）。
     */
    private fun findReconciledExternalAncestor(existing: VaultEntry, submitted: VaultEntry): EntryHistoryItem? {
        val list = reconciledExternalAncestors[submitted.uuid] ?: return null
        val ts = submitted.lastModifiedEpochMillis
        return synchronized(list) {
            list.firstOrNull {
                (it.modifiedEpochMillis == ts || (it.modifiedEpochMillis / 1000L) == (ts / 1000L)) &&
                    !historyItemHasSameUserContent(it, existing)
            }
        }
    }

    private fun mergeStaleFormEntry(
        ancestor: EntryHistoryItem,
        existing: VaultEntry,
        submitted: VaultEntry
    ): Pair<VaultEntry?, String?> {
        val conflicts = mutableListOf<String>()

        fun <T> mergeField(label: String, ancVal: T, curVal: T, subVal: T): T {
            val subChanged = subVal != ancVal
            val curChanged = curVal != ancVal
            return when {
                !subChanged -> curVal
                !curChanged -> subVal
                subVal == curVal -> curVal
                else -> {
                    conflicts += label
                    curVal
                }
            }
        }

        val mergedTitle = mergeField("标题", ancestor.title, existing.title, submitted.title)
        val mergedUser = mergeField("账号", ancestor.username, existing.username, submitted.username)
        val mergedPass = mergeField("密码", ancestor.password, existing.password, submitted.password)
        val mergedUrl = mergeField("网址", ancestor.url, existing.url, submitted.url)
        val mergedNotes = mergeField("备注", ancestor.notes, existing.notes, submitted.notes)
        val mergedTags = mergeField("标签", ancestor.tags, existing.tags, submitted.tags)
        val ancGroup = ancestor.groupUuid
        val mergedGroup = if (ancGroup != null) {
            mergeField("分组", ancGroup, existing.groupUuid, submitted.groupUuid)
        } else {
            existing.groupUuid
        }
        val ancFavorite = ancestor.isFavorite
        val mergedFavorite = if (ancFavorite != null) {
            mergeField("收藏", ancFavorite, existing.isFavorite, submitted.isFavorite)
        } else {
            existing.isFavorite
        }
        val ancExpires = ancestor.expires
        val mergedExpires = if (ancExpires != null) {
            mergeField("到期开关", ancExpires, existing.expires, submitted.expires)
        } else {
            existing.expires
        }
        val mergedExpiry = if (ancExpires != null) {
            mergeField("到期时间", ancestor.expiryEpochMillis, existing.expiryEpochMillis, submitted.expiryEpochMillis)
        } else {
            existing.expiryEpochMillis
        }

        val allCustomKeys = (ancestor.customFields.keys + existing.customFields.keys + submitted.customFields.keys).distinct()
        val mergedCustom = linkedMapOf<String, String>()
        for (k in allCustomKeys) {
            val ancV = ancestor.customFields[k]
            val curV = existing.customFields[k]
            val subV = submitted.customFields[k]
            if (k == VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT) {
                // F11：改密时间戳属于内部元数据，绝不参与三方合并的冲突检测
                val kept = curV ?: subV
                if (kept != null) mergedCustom[k] = kept
                continue
            }
            val chosen = mergeField(if (k == "otp" || k == "TOTP") "2FA 密钥" else "自定义字段($k)", ancV, curV, subV)
            if (chosen != null) mergedCustom[k] = chosen
        }

        if (conflicts.isNotEmpty()) {
            return null to "该账号在编辑期间已被更新（冲突字段：${conflicts.distinct().joinToString("、")}），已取消保存以防覆盖最新修改"
        }

        return existing.copy(
            groupUuid = mergedGroup,
            title = mergedTitle,
            username = mergedUser,
            password = mergedPass,
            url = mergedUrl,
            notes = mergedNotes,
            tags = mergedTags,
            isFavorite = mergedFavorite,
            expires = mergedExpires,
            expiryEpochMillis = mergedExpiry,
            customFields = mergedCustom
        ) to null
    }

    fun toggleFavorite(entryUuid: String) {
        if (!isUnlocked || vaultData == null) return
        commitVaultTransform(successMessage = null) { current ->
            val now = System.currentTimeMillis()
            current.copy(
                entries = current.entries.map {
                    if (it.uuid == entryUuid) it.copy(isFavorite = !it.isFavorite, lastModifiedEpochMillis = now) else it
                }
            )
        }
    }

    fun moveToRecycleBin(entryUuid: String) {
        val current = vaultData ?: return
        val recycleUuid = current.metadata.recycleBinUuid
        if (recycleUuid == null) {
            permanentlyDeleteEntry(entryUuid)
            return
        }
        commitVaultTransform(successMessage = "已移入回收站") { latest ->
            val now = System.currentTimeMillis()
            val rUuid = latest.metadata.recycleBinUuid ?: recycleUuid
            latest.copy(
                entries = latest.entries.map {
                    if (it.uuid == entryUuid) it.copy(groupUuid = rUuid, lastModifiedEpochMillis = now) else it
                }
            )
        }
    }

    fun restoreFromRecycleBin(entryUuid: String) {
        if (!isUnlocked || vaultData == null) return
        commitVaultTransform(successMessage = "已从回收站恢复") { current ->
            val targetGroup = current.defaultActiveGroupUuid()
            val now = System.currentTimeMillis()
            current.copy(
                entries = current.entries.map {
                    if (it.uuid == entryUuid) it.copy(groupUuid = targetGroup, lastModifiedEpochMillis = now) else it
                }
            )
        }
    }

    fun permanentlyDeleteEntry(entryUuid: String) {
        if (!isUnlocked || vaultData == null) return
        commitVaultTransform(successMessage = "已永久删除（已记录同步删除墓碑）") { current ->
            val now = System.currentTimeMillis()
            current.copy(
                entries = current.entries.filterNot { it.uuid == entryUuid },
                deletedObjects = current.deletedObjects.filterNot { it.uuid == entryUuid } +
                    DeletedObjectRecord(entryUuid, now)
            )
        }
    }

    fun createGroup(name: String) {
        val trimmed = name.trim()
        val current = vaultData
        if (trimmed.isEmpty() || !isUnlocked || current == null) return
        val duplicate = current.groups.any {
            !it.isRecycleBin && it.uuid != current.rootGroupUuid && it.name.equals(trimmed, ignoreCase = true)
        }
        if (duplicate) {
            showMessage("已存在同名分组「$trimmed」")
            return
        }
        commitVaultTransform(successMessage = "已创建分组「$trimmed」") { latest ->
            val newGroup = VaultGroup(
                name = trimmed,
                parentUuid = latest.rootGroupUuid,
                lastModifiedEpochMillis = System.currentTimeMillis()
            )
            latest.copy(groups = latest.groups + newGroup)
        }
    }

    fun renameGroup(groupUuid: String, newName: String): Boolean {
        val trimmed = newName.trim()
        val current = vaultData ?: return false
        if (!isUnlocked) return false
        if (trimmed.isEmpty()) {
            showMessage("分组名称不能为空")
            return false
        }
        val target = current.groups.firstOrNull { it.uuid == groupUuid } ?: return false
        if (target.isRecycleBin || target.uuid == current.rootGroupUuid) {
            showMessage("系统默认分组不支持重命名")
            return false
        }
        val duplicate = current.groups.any {
            it.uuid != groupUuid && !it.isRecycleBin && it.uuid != current.rootGroupUuid &&
                it.name.equals(trimmed, ignoreCase = true)
        }
        if (duplicate) {
            showMessage("已存在同名分组「$trimmed」")
            return false
        }
        if (target.name == trimmed) return true
        commitVaultTransform(successMessage = "已将分组重命名为「$trimmed」") { latest ->
            val now = System.currentTimeMillis()
            latest.copy(
                groups = latest.groups.map { g ->
                    if (g.uuid == groupUuid) g.copy(name = trimmed, lastModifiedEpochMillis = now) else g
                }
            )
        }
        return true
    }

    fun moveGroupOrder(groupUuid: String, moveUp: Boolean) {
        val current = vaultData ?: return
        if (!isUnlocked) return
        val customGroups = current.groups.filter { !it.isRecycleBin && it.uuid != current.rootGroupUuid }
        val customIndex = customGroups.indexOfFirst { it.uuid == groupUuid }
        if (customIndex < 0) return
        val swapCustomIndex = if (moveUp) customIndex - 1 else customIndex + 1
        if (swapCustomIndex !in customGroups.indices) return
        val neighborUuid = customGroups[swapCustomIndex].uuid
        commitVaultTransform(successMessage = "已更新分组顺序") { latest ->
            val list = latest.groups.toMutableList()
            val idxA = list.indexOfFirst { it.uuid == groupUuid }
            val idxB = list.indexOfFirst { it.uuid == neighborUuid }
            if (idxA >= 0 && idxB >= 0) {
                val now = System.currentTimeMillis()
                val tmp = list[idxA].copy(lastModifiedEpochMillis = now)
                list[idxA] = list[idxB].copy(lastModifiedEpochMillis = now)
                list[idxB] = tmp
            }
            latest.copy(groups = list)
        }
    }

    /**
     * 安全删除自定义分组：
     * - 绝不删除组内密码，默认迁移到根分组（或用户指定的其他现存分组）；
     * - 同步将子分组挂载到根分组，并写入 KDBX 4.1 DeletedObjectRecord 墓碑，确保多端同步一致。
     */
    fun deleteGroup(groupUuid: String, targetGroupUuid: String? = null): Boolean {
        val current = vaultData ?: return false
        if (!isUnlocked) return false
        val target = current.groups.firstOrNull { it.uuid == groupUuid } ?: return false
        if (target.isRecycleBin || target.uuid == current.rootGroupUuid) {
            showMessage("系统默认分组不允许删除")
            return false
        }
        val destGroupUuid = targetGroupUuid
            ?.takeIf { candidate ->
                candidate != groupUuid &&
                    current.groups.any { it.uuid == candidate && !it.isRecycleBin }
            }
            ?: current.rootGroupUuid
        val destLabel = if (destGroupUuid == current.rootGroupUuid) {
            "全部分组"
        } else {
            current.groups.firstOrNull { it.uuid == destGroupUuid }?.name ?: "全部分组"
        }
        val movedCount = current.entries.count { it.groupUuid == groupUuid }
        if (selectedGroupUuid == groupUuid) {
            selectedGroupUuid = null
        }
        val msg = if (movedCount > 0) {
            "已删除分组「${target.name}」，组内 $movedCount 条密码已安全移至「$destLabel」"
        } else {
            "已删除分组「${target.name}」"
        }
        commitVaultTransform(successMessage = msg) { latest ->
            val now = System.currentTimeMillis()
            val resolvedDest = targetGroupUuid
                ?.takeIf { candidate ->
                    candidate != groupUuid &&
                        latest.groups.any { it.uuid == candidate && !it.isRecycleBin }
                }
                ?: latest.rootGroupUuid
            val updatedGroups = latest.groups
                .filterNot { it.uuid == groupUuid }
                .map { g ->
                    if (g.parentUuid == groupUuid) {
                        g.copy(parentUuid = latest.rootGroupUuid, lastModifiedEpochMillis = now)
                    } else {
                        g
                    }
                }
            val updatedEntries = latest.entries.map { entry ->
                if (entry.groupUuid == groupUuid) {
                    entry.copy(groupUuid = resolvedDest, lastModifiedEpochMillis = now)
                } else {
                    entry
                }
            }
            val updatedDeleted = latest.deletedObjects.filterNot { it.uuid == groupUuid } +
                DeletedObjectRecord(groupUuid, now)
            latest.copy(
                groups = updatedGroups,
                entries = updatedEntries,
                deletedObjects = updatedDeleted
            )
        }
        return true
    }

    fun formatMailboxExportLine(entry: VaultEntry): String {
        val cfg = EntryExtensions.parseMailboxConfig(entry)
        val email = cfg?.email?.takeIf { it.isNotBlank() } ?: entry.username
        return MailboxImporter.formatExportLine(email, entry.password, cfg)
    }

    fun formatMailboxExportLines(entries: List<VaultEntry>): String =
        MailboxImporter.formatExportBulk(entries)

    fun formatMailboxMaskedExportLines(entries: List<VaultEntry>): String =
        MailboxImporter.formatMaskedExportBulk(entries)

    fun copyMailboxExportLine(entry: VaultEntry) {
        val line = formatMailboxExportLine(entry)
        if (line.isBlank()) {
            showMessage("该邮箱条目缺少可导出内容")
            return
        }
        copySecret("邮箱整行配置", line, isSensitive = true)
    }

    fun copyMailboxExportBulk(entries: List<VaultEntry>) =
        requestAuthentication("复制 ${entries.size} 条明文邮箱配置") { copyVerifiedMailboxes(entries) }

    private fun copyVerifiedMailboxes(entries: List<VaultEntry>) {
        val content = formatMailboxExportLines(entries)
        if (content.isBlank()) {
            showMessage("当前没有可导出的邮箱账户")
            return
        }
        copySecret("${entries.size} 条邮箱配置", content, isSensitive = true)
    }

    fun exportMailboxesToTxtFile(
        entries: List<VaultEntry>,
        filePrefix: String = "vaultkeep_mailboxes"
    ) = requestAuthentication("导出 ${entries.size} 条明文邮箱配置") { writeVerifiedMailboxes(entries, filePrefix) }

    private fun writeVerifiedMailboxes(entries: List<VaultEntry>, filePrefix: String) {
        if (!isUnlocked || vaultData == null) return
        val content = formatMailboxExportLines(entries)
        if (content.isBlank()) {
            showMessage("当前没有可导出的邮箱账户")
            return
        }
        val generation = sessionGeneration.get()
        platformBridge.saveBytesToPickedFile(
            kind = com.vaultkeep.app.platform.ExportKind.TXT,
            protectedFiles = protectedExportFiles(),
            title = "导出邮箱账号配置（含明文凭据，请妥善保管）",
            defaultFileName = "${filePrefix}.txt",
            bytesProvider = {
                check(generation == sessionGeneration.get()) { "密码库已锁定或切换" }
                content.toByteArray(Charsets.UTF_8)
            },
            onResult = { _, msg -> showMessage(msg) }
        )
    }

    fun copySecret(label: String, secret: String, isSensitive: Boolean = true) {
        recordUserActivity()
        try {
            platformBridge.copyToClipboard(label, secret, isSensitive, preferences.clipboardClearSeconds)
        } catch (_: Exception) {
            showMessage("无法访问剪贴板，未完成复制")
            return
        }
        val suffix = if (isSensitive && preferences.clipboardClearSeconds > 0) {
            "（${preferences.clipboardClearSeconds} 秒后自动清理剪贴板）"
        } else {
            ""
        }
        showMessage("已复制 $label$suffix")
    }

    /**
     * 更新同步配置（C01 + C03）：
     * 第一步先加密持久化配置；落盘失败时零副作用返回 false，绝不提前清理 etag/基线/绑定或断开 WebSocket。
     * 持久化成功后才递增配置代次，并按新旧绑定差异安全清理与重连。
     */
    fun updateSyncConfig(config: SyncConfig): Boolean {
        val prevCfg = preferences.syncConfig
        val oldBinding = SyncBaselineStore.bindingKeyFor(prevCfg)
        val newBinding = SyncBaselineStore.bindingKeyFor(config)

        // 第一步：先落盘（含加密）；失败即表面配置未生效，绝不产生任何半截副作用
        if (!updateActiveProfileAndPersist { it.copy(syncConfig = config) }) {
            return false
        }

        syncConfigGeneration.incrementAndGet()

        if (!config.syncEnabled || config.mode == SyncMode.LOCAL_ONLY) {
            debouncedUploadJob?.cancel()
            debouncedUploadJob = null
            stopPrivateEventSocket()
        }
        if (oldBinding != newBinding || prevCfg.privateSyncAccessToken != config.privateSyncAccessToken) {
            privateDeviceRevoked = false
        }
        if (oldBinding != newBinding) {
            lastSyncedEtag = null
            lastSyncedBaselineVault = null
            confirmedServerVersion = null
            entrySyncedVersions = emptyMap()
            vaultData?.let { v ->
                baselineStore.clearRemoteBinding(
                    vaultUuid = v.rootGroupUuid,
                    newBindingKey = newBinding,
                    storageKey = baselineKeyFor(v.rootGroupUuid, currentVaultFile)
                )
            }
        }
        if (isUnlocked && config.mode == SyncMode.PRIVATE_SYNC_V1 && config.syncEnabled &&
            config.privateSyncAccessToken.isNotBlank()
        ) {
            if (config.realtimePushEnabled) {
                startPrivateEventSocket()
            } else {
                stopPrivateEventSocket()
                privateWsStatusText = "⚪ 实时推送已关闭（仅按定时/手动同步）"
            }
            refreshVaultSyncStatus()
            refreshAuthorizedDevices()
        } else {
            stopPrivateEventSocket()
            if (config.mode == SyncMode.PRIVATE_SYNC_V1 && !config.syncEnabled) {
                privateWsStatusText = "⚪ 同步总开关已关闭"
            } else if (config.mode == SyncMode.PRIVATE_SYNC_V1 && !config.realtimePushEnabled) {
                privateWsStatusText = "⚪ 实时推送已关闭（仅按定时/手动同步）"
            }
        }
        return true
    }

    fun syncScheduleSummary(): String {
        val cfg = preferences.syncConfig
        if (cfg.mode == SyncMode.LOCAL_ONLY) return "纯本地离线模式"
        if (!cfg.syncEnabled) return "同步总开关已关闭"
        val parts = mutableListOf<String>()
        if (cfg.mode == SyncMode.PRIVATE_SYNC_V1 && cfg.realtimePushEnabled) {
            parts += "WebSocket 实时推送"
        }
        parts += when (val sec = cfg.foregroundPollSeconds) {
            0 -> "关闭定时轮询"
            in 1..59 -> "每 ${sec} 秒检查"
            else -> if (sec % 3600 == 0) "每 ${sec / 3600} 小时检查"
            else if (sec % 60 == 0) "每 ${sec / 60} 分钟检查"
            else "每 ${sec} 秒检查"
        }
        parts += if (cfg.autoSyncOnSave) {
            val delaySec = cfg.autoUploadDebounceMillis / 1000.0
            val label = if (delaySec == delaySec.toLong().toDouble()) "${delaySec.toLong()}秒" else "${delaySec}秒"
            "保存后 ${label}自动上传"
        } else {
            "仅手动上传"
        }
        return parts.joinToString(" · ")
    }

    fun exportSyncShareCode(): Pair<String, String>? {
        val cfg = preferences.syncConfig
        if (cfg.mode == SyncMode.LOCAL_ONLY) {
            showMessage("请先配置 WebDAV 或自建 2C2G 服务器后再导出多设备配对码")
            return null
        }
        val pin = SyncConfigShareCodec.generatePin()
        return runCatching {
            val code = SyncConfigShareCodec.encode(cfg, pin)
            pin to code
        }.onFailure {
            showMessage("生成配置配对码失败：${it.message}")
        }.getOrNull()
    }

    fun importSyncShareCode(code: String, pin: String): Boolean {
        return runCatching {
            val decoded = SyncConfigShareCodec.decode(code, pin)
            if (!updateSyncConfig(decoded)) return false
            showMessage("已导入配置，未传输密码。请核对地址、填写密码并手动开启同步。")
            true
        }.getOrElse { err ->
            showMessage("导入失败，请核对密钥、配置码有效期和设备时间")
            false
        }
    }

    fun updateAutoLockSeconds(seconds: Int) {
        if (!updateActiveProfileAndPersist { it.copy(autoLockSeconds = seconds) }) return
        if (isUnlocked) {
            InMemorySessionVault.refreshActivityDeadline(seconds)
        }
    }

    fun updateClipboardClearSeconds(seconds: Int) {
        updateActiveProfileAndPersist { it.copy(clipboardClearSeconds = seconds) }
    }

    fun updateWaitNextTotpPeriod(enabled: Boolean) {
        persistPreferences(preferences.copy(waitNextTotpPeriodWhenExpiring = enabled))
    }

    fun updateMinimizeToTrayOnClose(enabled: Boolean) {
        if (!persistPreferences(preferences.copy(minimizeToTrayOnClose = enabled))) return
        showMessage(
            if (enabled) "已开启「关闭窗口时最小化到系统托盘」，右键托盘图标可一键锁定或退出"
            else "已关闭系统托盘常驻，关闭窗口时将直接锁定并退出程序"
        )
    }

    fun updateDesktopShortcuts(showRaw: String, searchRaw: String, lockRaw: String): Boolean {
        val pairs = listOf("唤起窗口" to showRaw.trim(), "快速搜索" to searchRaw.trim(), "一键锁库" to lockRaw.trim())
        val normalized = mutableListOf<String>()
        val seen = linkedSetOf<String>()
        for ((name, raw) in pairs) {
            if (raw.isEmpty()) {
                normalized += ""
                continue
            }
            val parsed = DesktopShortcutSpec.parse(raw)
            if (parsed == null) {
                showMessage("「$name」快捷键格式无效：请使用修饰键（Ctrl/Alt/Shift）+ 字母/数字/F1~F12，如 Ctrl+Shift+V")
                return false
            }
            if (!seen.add(parsed.displayText.lowercase())) {
                showMessage("快捷键「${parsed.displayText}」重复，请为三个功能设置不同的快捷键")
                return false
            }
            normalized += parsed.displayText
        }
        val ok = persistPreferences(
            preferences.copy(
                shortcutShowWindow = normalized[0],
                shortcutQuickSearch = normalized[1],
                shortcutLockVault = normalized[2]
            )
        )
        if (ok) {
            showMessage("已保存全局快捷键并立即生效")
        }
        return ok
    }

    fun updateScreenCaptureProtection(enabled: Boolean) {
        if (!platformBridge.isDesktop && preferences.screenCaptureProtection != enabled) {
            persistPreferences(preferences.copy(screenCaptureProtection = enabled))
        }
    }

    fun updateTheme(pref: ThemePreference) {
        if (persistPreferences(preferences.copy(themeMode = pref.name))) {
            themePreference = pref
        }
    }

    fun testSyncConnection() {
        val cfg = preferences.syncConfig
        val provider = SyncProviderFactory.create(cfg)
        if (provider == null) {
            showMessage("当前处于纯本地离线模式，无需测试远端连接")
            return
        }
        val gen = sessionGeneration.get()
        val expectedBinding = SyncBaselineStore.bindingKeyFor(cfg)
        beginBusy(gen, "正在测试 ${provider.providerName} 连接...")
        scope.launch {
            try {
                val res = provider.testConnection()
                if (gen != sessionGeneration.get() || SyncBaselineStore.bindingKeyFor(preferences.syncConfig) != expectedBinding) {
                    return@launch
                }
                res.onSuccess { msg ->
                    lastSyncMessage = msg
                    showMessage(msg)
                }.onFailure { err ->
                    lastSyncMessage = "连接失败：${err.message}"
                    showMessage("连接失败：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    /**
     * 1.5 秒防抖自动上传：合并连续编辑为一次加密上传，避免频繁写盘与冲突。
     * 若当前处于快照恢复待确认状态（awaitingRestoreApproval），严禁自动推送覆盖远端！
     */
    private fun scheduleDebouncedAutoUpload() {
        if (awaitingRestoreApproval) return
        val cfg = preferences.syncConfig
        val decision = SyncGate.evaluate(
            SyncGateState(
                syncEnabled = cfg.syncEnabled,
                autoUpload = cfg.autoSyncOnSave,
                autoPull = cfg.autoPullOnUnlock,
                configured = cfg.mode != SyncMode.LOCAL_ONLY &&
                    (cfg.mode != SyncMode.PRIVATE_SYNC_V1 || cfg.privateSyncAccessToken.isNotBlank()),
                sameSessionGeneration = true,
                unlocked = isUnlocked,
                revoked = cfg.mode == SyncMode.PRIVATE_SYNC_V1 && privateDeviceRevoked
            ),
            direction = SyncDirection.PUSH,
            intent = SyncIntent.AUTOMATIC
        )
        if (decision != SyncGateDecision.ALLOW) return

        val gen = sessionGeneration.get()
        val debounceMs = cfg.autoUploadDebounceMillis.coerceIn(300L, 60_000L)
        debouncedUploadJob?.cancel()
        debouncedUploadJob = scope.launch {
            delay(debounceMs)
            if (gen != sessionGeneration.get() || awaitingRestoreApproval) return@launch
            syncNow(intent = SyncIntent.AUTOMATIC, direction = SyncDirection.PUSH, silentIfNoOp = true)
        }
    }

    /**
     * 轻量 HEAD 探针（仅约 200 字节）：
     * - 严格遵守快照恢复审批门禁（awaitingRestoreApproval == true 时不自动读写远端）；
     * - 独立评估自动拉取（PULL）与自动续传（PUSH）：即使关闭了「解锁自动拉取」，只要开启了「保存后自动上传」且存在待上传修改，重开后仍可安全自动续传！
     */
    fun checkRemoteHeadAndPullIfNeeded(silent: Boolean = true) {
        if (awaitingRestoreApproval || !isUnlocked || syncInProgress.get()) return
        val cfg = preferences.syncConfig
        val gen = sessionGeneration.get()
        val gateState = SyncGateState(
            syncEnabled = cfg.syncEnabled,
            autoUpload = cfg.autoSyncOnSave,
            autoPull = cfg.autoPullOnUnlock,
            configured = cfg.mode != SyncMode.LOCAL_ONLY && cfg.mode != SyncMode.LAN_DIRECT &&
                (cfg.mode != SyncMode.PRIVATE_SYNC_V1 || cfg.privateSyncAccessToken.isNotBlank()),
            sameSessionGeneration = true,
            unlocked = isUnlocked,
            revoked = cfg.mode == SyncMode.PRIVATE_SYNC_V1 && privateDeviceRevoked
        )
        val pullAllowed = SyncGate.evaluate(gateState, SyncDirection.PULL, SyncIntent.AUTOMATIC) == SyncGateDecision.ALLOW
        val pushAllowed = SyncGate.evaluate(gateState, SyncDirection.PUSH, SyncIntent.AUTOMATIC) == SyncGateDecision.ALLOW &&
            pendingLocalUploadCount > 0

        if (!pullAllowed && !pushAllowed) return

        if (!pullAllowed && pushAllowed) {
            syncNow(intent = SyncIntent.AUTOMATIC, direction = SyncDirection.PUSH, silentIfNoOp = silent)
            return
        }

        val provider = SyncProviderFactory.create(cfg) ?: return
        scope.launch {
            val headRes = provider.headEtag()
            if (gen != sessionGeneration.get() || awaitingRestoreApproval) return@launch
            headRes.onSuccess { remoteEtag ->
                val hasPendingPush = pendingLocalUploadCount > 0 && cfg.autoSyncOnSave
                val remoteChanged = remoteEtag != null && remoteEtag != lastSyncedEtag
                if (remoteChanged || hasPendingPush) {
                    val dir = if (hasPendingPush) SyncDirection.BIDIRECTIONAL else SyncDirection.PULL
                    syncNow(intent = SyncIntent.AUTOMATIC, direction = dir, silentIfNoOp = silent)
                }
            }
        }
    }

    private fun acknowledgeVersion(cfg: SyncConfig, version: Long?, etag: String?) {
        if (cfg.mode != SyncMode.PRIVATE_SYNC_V1 || version == null) return
        val client = buildPrivateSyncClient(cfg) ?: return
        val sessionId = sessionGeneration.get()
        val configId = syncConfigGeneration.get()
        scope.launch {
            if (sessionId != sessionGeneration.get() || configId != syncConfigGeneration.get()) return@launch
            client.ackVersion(version, etag.orEmpty())
            if (sessionId == sessionGeneration.get() && configId == syncConfigGeneration.get()) refreshVaultSyncStatus()
        }
    }

    fun syncNow(
        intent: SyncIntent = SyncIntent.MANUAL,
        direction: SyncDirection = SyncDirection.BIDIRECTIONAL,
        silentIfNoOp: Boolean = false
    ) {
        if (intent == SyncIntent.AUTOMATIC && awaitingRestoreApproval) return
        val cfg = preferences.syncConfig
        val gen = sessionGeneration.get()
        val decision = SyncGate.evaluate(
            SyncGateState(
                syncEnabled = cfg.syncEnabled,
                autoUpload = cfg.autoSyncOnSave,
                autoPull = cfg.autoPullOnUnlock,
                configured = cfg.mode != SyncMode.LOCAL_ONLY &&
                    (cfg.mode != SyncMode.PRIVATE_SYNC_V1 || cfg.privateSyncAccessToken.isNotBlank()),
                sameSessionGeneration = true,
                unlocked = isUnlocked,
                revoked = cfg.mode == SyncMode.PRIVATE_SYNC_V1 && privateDeviceRevoked
            ),
            direction = direction,
            intent = intent
        )
        if (decision != SyncGateDecision.ALLOW) {
            if (intent == SyncIntent.MANUAL) {
                val hint = when (decision) {
                    SyncGateDecision.REVOKED -> "安全拦截：本机设备授权已被吊销，请重新配对后再同步"
                    SyncGateDecision.UNCONFIGURED -> "请先完成同步方式配置或方案 B 设备授权配对"
                    SyncGateDecision.DISABLED -> "当前同步总开关已关闭，请先在设置中打开同步总开关"
                    SyncGateDecision.WAIT_UNLOCK -> "请先解锁密码库"
                    else -> "同步条件暂未满足（$decision）"
                }
                showMessage(hint)
            }
            return
        }

        val creds = activeCredentials ?: return
        val provider = SyncProviderFactory.create(cfg) ?: return
        if (!syncInProgress.compareAndSet(false, true)) return
        // C01：捕获启动瞬间的同步配置代次，任何配置变更都会让本次在途同步立即失效
        val startedConfigGen = syncConfigGeneration.get()

        val allowUpload = if (intent == SyncIntent.MANUAL) {
            direction != SyncDirection.PULL
        } else {
            cfg.autoSyncOnSave && direction != SyncDirection.PULL
        }
        val allowPull = if (intent == SyncIntent.MANUAL) {
            direction != SyncDirection.PUSH
        } else {
            cfg.autoPullOnUnlock
        }

        val startedVaultFile = currentVaultFile
        val startedBackupMgr = backupManager
        val startedCoordinator = SyncCoordinator(repository, startedBackupMgr)
        val startedBindingKey = SyncBaselineStore.bindingKeyFor(cfg)
        val vaultLock = SyncCoordinator.lockForFile(startedVaultFile)
        val snapshotState = synchronized(vaultLock) {
            val v = latestCommittedVault ?: vaultData ?: return@synchronized null
            val storageKey = baselineKeyFor(v.rootGroupUuid, startedVaultFile)
            val meta = baselineStore.loadMetadata(v.rootGroupUuid, storageKey = storageKey)
            Quad(v, storageKey, meta, lastKnownLocalDiskSha256)
        }
        if (snapshotState == null) {
            syncInProgress.set(false)
            return
        }
        val (vault, startedStorageKey, startMeta, startDiskSha) = snapshotState
        val startLocalRevision = startMeta.localRevision
        val startRestoreGeneration = startMeta.restoreGeneration

        if (!silentIfNoOp) {
            beginBusy(gen, "正在执行零知识加密同步与条目级合并...")
        }
        scope.launch {
            try {
                val shouldContinueSync = {
                    val curCfg = preferences.syncConfig
                    gen == sessionGeneration.get() &&
                        activeCredentials === creds && startedConfigGen == syncConfigGeneration.get() &&
                        isUnlocked &&
                        curCfg.syncEnabled &&
                        !(curCfg.mode == SyncMode.PRIVATE_SYNC_V1 && privateDeviceRevoked) &&
                        (intent == SyncIntent.MANUAL || !awaitingRestoreApproval) &&
                        runCatching { currentVaultFile.canonicalPath == startedVaultFile.canonicalPath }.getOrDefault(false) &&
                        SyncBaselineStore.bindingKeyFor(curCfg) == startedBindingKey
                }
                val result = startedCoordinator.sync(
                    localVaultFile = startedVaultFile,
                    currentLocalVault = vault,
                    credentials = creds,
                    provider = provider,
                    allowUpload = allowUpload,
                    allowPull = allowPull,
                    baseVault = lastSyncedBaselineVault,
                    vaultLock = vaultLock,
                    expectedLocalDiskSha256 = startDiskSha,
                    onConflictsPersistedLocally = { cList ->
                        // 合并结果一落盘即同步加密持久化冲突待办，防止后续上传断网或进程中断后丢失待办
                        conflictStore.addConflicts(vault.rootGroupUuid, cList, creds, storageKey = startedStorageKey)
                    },
                    shouldContinue = shouldContinueSync
                )
                // 严格核对会话代次、解锁态、目标库路径及远端绑定，避免旧任务回写到新会话或新目标
                if (!shouldContinueSync()) {
                    return@launch
                }

                lastSyncMessage = result.message
                if (!result.success && result.message.contains("401")) {
                    if (cfg.mode == SyncMode.PRIVATE_SYNC_V1) markDeviceRevoked()
                }
                val merged = result.mergedVault
                val verFromEtag = PrivateSyncClient.parseVersionFromEtag(result.remoteEtag).takeIf { it > 0L }
                localSyncLogs = (listOf(
                    LocalSyncEventRecord(
                        timestampEpochMillis = System.currentTimeMillis(),
                        summary = result.message,
                        version = verFromEtag,
                        success = result.success
                    )
                ) + localSyncLogs).take(30)

                if (result.conflicts.isNotEmpty() && merged != null) {
                    pendingConflicts = conflictStore.addConflicts(
                        merged.rootGroupUuid,
                        result.conflicts,
                        creds,
                        storageKey = startedStorageKey
                    )
                }

                var updatedBaselineMeta = baselineStore.loadMetadata(vault.rootGroupUuid, storageKey = startedStorageKey)
                if (result.success) {
                    lastSyncEpochMillis = System.currentTimeMillis()
                    if (result.remoteEtag != null) lastSyncedEtag = result.remoteEtag
                    // 统一通过 baselineStore.commitSyncResult 提交精确的 confirmedRemoteBytes，绝不重读可并发变化的现网文件！
                    if (merged != null && result.confirmedRemoteBytes != null) {
                        val committed = withContext(Dispatchers.IO) {
                            baselineStore.commitSyncResult(
                                vaultUuid = merged.rootGroupUuid,
                                result = result,
                                startedLocalRevision = startLocalRevision,
                                remoteBindingKey = startedBindingKey,
                                storageKey = startedStorageKey,
                                startedRestoreGeneration = startRestoreGeneration
                            )
                        }
                        if (committed != null) {
                            updatedBaselineMeta = committed
                            entrySyncedVersions = committed.entrySyncedVersions
                            awaitingRestoreApproval = committed.awaitingRestoreApproval
                            lastSyncedBaselineVault = result.confirmedRemoteVault ?: lastSyncedBaselineVault
                            confirmedServerVersion = PrivateSyncClient.parseVersionFromEtag(committed.confirmedEtag).takeIf { it > 0L }
                            pendingLocalUploadCount = if (result.localChangedDuringUpload) {
                                maxOf(committed.pendingMutationCount, 1)
                            } else {
                                committed.pendingMutationCount
                            }
                        }
                        // 方案 B：仅在确有已确认版本时上报本机版本回执并刷新同步中心
                        acknowledgeVersion(cfg, verFromEtag, result.remoteEtag)
                    } else if (intent == SyncIntent.MANUAL && awaitingRestoreApproval && !result.localChangedDuringUpload) {
                        val clearedMeta = withContext(Dispatchers.IO) {
                            baselineStore.setAwaitingRestoreApproval(
                                vaultUuid = vault.rootGroupUuid,
                                awaiting = false,
                                storageKey = startedStorageKey,
                                expectedRestoreGeneration = startRestoreGeneration
                            )
                        }
                        updatedBaselineMeta = clearedMeta
                        awaitingRestoreApproval = clearedMeta.awaitingRestoreApproval
                    }
                }

                if (merged != null) {
                    val concurrentLocalEditOccurred = result.localChangedDuringUpload ||
                        updatedBaselineMeta.localRevision > startLocalRevision
                    val changed = !merged.hasSameSemanticContentAs(vault)
                    if (!concurrentLocalEditOccurred) {
                        val refreshedSha = withContext(Dispatchers.IO) {
                            synchronized(vaultLock) {
                                val sha = startedVaultFile.takeIf { it.exists() && it.length() > 0L }?.readBytes()?.let { startedBackupMgr.sha256Hex(it) }
                                if (gen == sessionGeneration.get()) {
                                    latestCommittedVault = merged
                                    if (sha != null) lastKnownLocalDiskSha256 = sha
                                }
                                sha
                            }
                        }
                        if (gen != sessionGeneration.get()) return@launch
                        if (refreshedSha != null) lastKnownLocalDiskSha256 = refreshedSha
                        vaultData = merged
                        InMemorySessionVault.update(merged)
                        InMemorySessionVault.refreshActivityDeadline(preferences.autoLockSeconds)
                        if (changed) refreshAuditAndSnapshots()
                    } else {
                        // 上传期间本地又有新保存：保留界面与自动填充里的较新版本，同时维持待上传标记继续同步新版
                        pendingLocalUploadCount = maxOf(updatedBaselineMeta.pendingMutationCount, 1)
                    }
                    val conflictSuffix = if (result.conflicts.isNotEmpty()) {
                        "（发现 ${result.conflicts.size} 处多端编辑冲突，请前往冲突中心核对）"
                    } else ""
                    if (!silentIfNoOp || changed || !result.success || result.conflicts.isNotEmpty()) {
                        showMessage(result.message + conflictSuffix)
                    }
                    if (result.success && !awaitingRestoreApproval && (pendingLocalUploadCount > 0 || result.localChangedDuringUpload) && cfg.autoSyncOnSave) {
                        scheduleDebouncedAutoUpload()
                    }
                } else if (!silentIfNoOp || !result.success) {
                    showMessage(result.message)
                }
            } finally {
                syncInProgress.set(false)
                if (!silentIfNoOp) {
                    endBusy(gen)
                }
            }
        }
    }

    fun startLanSyncServer(port: Int = 18443) {
        if (!isUnlocked || !currentVaultFile.exists()) {
            showMessage("请先解锁密码库后再开启局域网直连同步服务")
            return
        }
        stopLanSyncServer()
        val gen = sessionGeneration.get()
        val code = LanTransportCrypto.generatePairingCode()
        val lanVaultFile = currentVaultFile
        val lanBackupMgr = backupManager
        val lanVaultLock = SyncCoordinator.lockForFile(lanVaultFile)
        val receiveChecked: (ByteArray, String?) -> Unit = { bytes, expectedVersionSha ->
            if (gen != sessionGeneration.get()) {
                throw IllegalStateException("接收端已锁定或切换密码库，拒绝写入")
            }
            val creds = activeCredentials ?: throw IllegalStateException("接收端未解锁")
            val cur = latestCommittedVault ?: vaultData ?: throw IllegalStateException("接收端无活跃密码库")
            val decoded = repository.decodeBytes(bytes, creds)
            require(decoded.rootGroupUuid == cur.rootGroupUuid) { "局域网推送库 rootUuid 不匹配" }
            val (writtenSha, meta) = synchronized(lanVaultLock) {
                if (gen != sessionGeneration.get() || activeCredentials !== creds) {
                    throw IllegalStateException("接收端会话已失效，取消写入")
                }
                // 强制校验 X-VaultKeep-If-Match / X-VaultKeep-If-None-Match 版本前置条件，拒绝任何无头盲覆写（C02 修复）
                val fileExists = lanVaultFile.exists() && lanVaultFile.length() > 0L
                when {
                    expectedVersionSha == null -> {
                        throw LanVersionConflictException("缺少版本前置条件头（X-VaultKeep-If-Match），拒绝盲覆写")
                    }
                    expectedVersionSha.isEmpty() -> {
                        if (fileExists) {
                            throw LanVersionConflictException("接收端已存在密码库，拒绝首次创建覆盖，请对端先拉取合并")
                        }
                    }
                    else -> {
                        if (!fileExists) {
                            throw LanVersionConflictException("接收端密码库文件已缺失，与期望版本不匹配")
                        }
                        val curDiskSha = lanBackupMgr.sha256Hex(lanVaultFile.readBytes())
                        if (curDiskSha != expectedVersionSha) {
                            throw LanVersionConflictException("接收端本地密码库已发生变化，拒绝覆盖，请对端重新拉取合并")
                        }
                    }
                }
                // C14：先预提交同步元数据，再原子覆盖现网 .kdbx；密文写入失败立即回滚元数据
                val storageKey = baselineKeyFor(decoded.rootGroupUuid, lanVaultFile)
                val (prevMeta, m) = baselineStore.prepareLocalMutation(
                    decoded.rootGroupUuid,
                    storageKey = storageKey
                )
                try {
                    lanBackupMgr.atomicWriteKdbx(lanVaultFile, bytes, createSnapshotBeforeOverwrite = true)
                } catch (writeErr: Exception) {
                    baselineStore.rollbackLocalMutation(storageKey, prevMeta)
                    throw writeErr
                }
                val newSha = lanBackupMgr.sha256Hex(bytes)
                // 局域网更新属于本地新变更，绝不覆盖私有同步服务器的共同基线！
                latestCommittedVault = decoded
                lastKnownLocalDiskSha256 = newSha
                newSha to m
            }
            scope.launch {
                if (gen != sessionGeneration.get()) return@launch
                lastKnownLocalDiskSha256 = writtenSha
                vaultData = decoded
                pendingLocalUploadCount = meta.pendingMutationCount
                InMemorySessionVault.update(decoded)
                InMemorySessionVault.refreshActivityDeadline(preferences.autoLockSeconds)
                refreshAuditAndSnapshots()
                lastSyncMessage = "已接收来自局域网对端的加密同步更新（如开启云同步将自动上传）"
                showMessage("已收到局域网同步更新，密码库已刷新")
                scheduleDebouncedAutoUpload()
            }
        }
        val server = LanSyncServer(
            port = port,
            pairingCode = code,
            onProvideVaultBytes = {
                if (gen != sessionGeneration.get()) null
                else synchronized(lanVaultLock) {
                    if (gen == sessionGeneration.get()) lanVaultFile.takeIf { it.exists() }?.readBytes() else null
                }
            },
            onReceiveMergedVaultBytes = { bytes -> receiveChecked(bytes, null) },
            onReceiveMergedVaultBytesChecked = receiveChecked
        )
        runCatching {
            val bound = server.start()
            lanSyncServer = server
            lanServerPort = bound
            lanServerPairingCode = code
            lanServerIps = LanTransportCrypto.discoverLocalLanIps()
            lanServerRunning = true
            showMessage("局域网加密同步已开启，5 分钟后关闭")
            scope.launch {
                delay(LanTransportCrypto.LIFETIME_MS)
                if (lanSyncServer === server) stopLanSyncServer()
            }
        }.onFailure { err ->
            showMessage("启动局域网服务失败：${err.message}")
        }
    }

    fun stopLanSyncServer() {
        lanSyncServer?.stop()
        lanSyncServer = null
        lanServerRunning = false
        lanServerPairingCode = ""
    }

    /**
     * 使用平台安全直写流导出加密备份（修复 Android 600ms 延迟竞态）。
     */
    private fun protectedExportFiles() = vaultProfiles.flatMap {
        listOf(it.vaultFilePath, it.keyFilePath)
    }.filter(String::isNotBlank).map(::File) + listOfNotNull(
        currentVaultFile, selectedKeyFile, File(appDataDir, "preferences.json")
    ) + snapshots.map { it.file }

    fun exportEncryptedBackup() {
        val creds = activeCredentials ?: return
        val vault = vaultData ?: return
        val generation = sessionGeneration.get()
        val source = currentVaultFile
        platformBridge.saveBytesToPickedFile(
            kind = com.vaultkeep.app.platform.ExportKind.KDBX,
            protectedFiles = protectedExportFiles(),
            title = "导出加密 KDBX 4.1 备份",
            defaultFileName = "vaultkeep_backup.kdbx",
            bytesProvider = {
                // 优先直接导出已提交且校验过的磁盘密文字节，若不存在则实时编码
                synchronized(SyncCoordinator.lockForFile(source)) {
                    check(generation == sessionGeneration.get()) { "密码库已锁定或切换" }
                    val data = if (source.exists()) source.readBytes() else repository.encodeToBytes(vault, creds)
                    require(repository.decodeBytes(data, creds).rootGroupUuid == vault.rootGroupUuid) { "库文件已变化，请重新解锁" }
                    check(generation == sessionGeneration.get()) { "密码库已锁定或切换" }
                    data
                }
            },
            onResult = { _, msg -> showMessage(msg) }
        )
    }

    fun createManualSnapshot() {
        if (!isUnlocked) return
        val gen = sessionGeneration.get()
        val file = currentVaultFile
        val manager = backupManager
        beginBusy(gen, "正在创建加密快照…")
        scope.launch {
            try {
                val result = runCatching {
                    mutationMutex.withLock {
                        withContext(Dispatchers.IO) {
                            synchronized(SyncCoordinator.lockForFile(file)) {
                                check(gen == sessionGeneration.get())
                                val previous = manager.listSnapshots().firstOrNull()?.file
                                val saved = manager.createSnapshot(file, label = "manual")
                                val message = when (saved) {
                                    null -> "文件不存在或格式无效，未创建快照"
                                    previous -> "文件未变化，已复用最近快照"
                                    else -> "已创建本地历史快照：${saved.name}"
                                }
                                manager.listSnapshots() to message
                            }
                        }
                    }
                }
                if (gen == sessionGeneration.get()) {
                    result.onSuccess { (list, msg) -> snapshots = list; showMessage(msg) }
                        .onFailure { showMessage("快照创建失败，请检查磁盘空间及权限") }
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    /**
     * 安全恢复快照：先完整解密并校验 rootGroupUuid 一致，通过后才原子替换现网文件，失败绝不修改原库！
     * 恢复后会持久化置位 awaitingRestoreApproval=true 并暂停所有自动同步，直至用户显式手动同步确认。
     */
    fun restoreFromSnapshot(snapshot: BackupSnapshotInfo) {
        val creds = activeCredentials ?: return
        val current = latestCommittedVault ?: vaultData ?: return
        val gen = sessionGeneration.get()
        val targetFile = currentVaultFile
        val targetBackupMgr = backupManager
        val expectedRootUuid = current.rootGroupUuid
        debouncedUploadJob?.cancel()
        debouncedUploadJob = null
        beginBusy(gen, "正在解密验真并恢复快照...")
        scope.launch {
            try {
                val res = mutationMutex.withLock {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val (restored, restoredSha, meta) = synchronized(SyncCoordinator.lockForFile(targetFile)) {
                                if (gen != sessionGeneration.get() || activeCredentials !== creds) {
                                    throw IllegalStateException("会话已切换或锁定，已取消恢复")
                                }
                                // 阶段 1（纯只读验真）：在触碰现网文件与同步元数据前先验证快照完整可读且同库
                                require(snapshot.file.exists() && snapshot.file.length() > 0L) { "快照文件不存在或为空" }
                                val snapshotBytes = snapshot.file.readBytes()
                                require(KeyFileGenerator.hasValidKdbxMagic(snapshotBytes)) { "快照文件不是有效的 KDBX 4 密文" }
                                val decoded = repository.decodeBytes(snapshotBytes, creds)
                                require(decoded.rootGroupUuid == expectedRootUuid) {
                                    "该快照属于另一个密码库（rootUuid 不一致），已拦截恢复以保护现网密码库"
                                }
                                // 阶段 1.5（A06-1）：在触碰任何元数据与现网文件之前，先校验现网磁盘文件身份；
                                // 若已被移走/替换为另一密码库/不可解密，此处立即中止，绝不写入恢复挂起门禁。
                                val liveDiskCheck = reconcileDiskBeforeLocalWriteLocked(
                                    targetFile = targetFile,
                                    expectedVault = current,
                                    expectedDiskSha = lastKnownLocalDiskSha256,
                                    creds = creds,
                                    backupMgr = targetBackupMgr
                                )
                                if (liveDiskCheck is LocalDiskReconcileResult.Abort) {
                                    throw IllegalStateException(liveDiskCheck.reason)
                                }
                                // 阶段 2（元数据两阶段预提交，C14 + A06）：先落盘恢复待审批门禁，元数据不可写时绝不替换现网文件！
                                val storageKey = baselineKeyFor(decoded.rootGroupUuid, targetFile)
                                val (prevMeta, holdMeta) = baselineStore.prepareRestoreHold(
                                    vaultUuid = decoded.rootGroupUuid,
                                    storageKey = storageKey
                                )
                                // 阶段 3（现网原子替换）：若替换失败则自动回滚元数据，保证磁盘与状态 100% 一致
                                try {
                                    targetBackupMgr.atomicWriteKdbx(
                                        targetFile,
                                        snapshotBytes,
                                        createSnapshotBeforeOverwrite = true
                                    )
                                } catch (writeErr: Exception) {
                                    baselineStore.rollbackRestoreHold(storageKey, prevMeta)
                                    throw writeErr
                                }
                                val sha = targetBackupMgr.sha256Hex(snapshotBytes)
                                latestCommittedVault = decoded
                                lastKnownLocalDiskSha256 = sha
                                Triple(decoded, sha, holdMeta)
                            }
                            Triple(restored, restoredSha, meta)
                        }
                    }
                }
                if (gen != sessionGeneration.get()) return@launch
                res.onSuccess { (restored, restoredSha, meta) ->
                    debouncedUploadJob?.cancel()
                    debouncedUploadJob = null
                    lastKnownLocalDiskSha256 = restoredSha
                    vaultData = restored
                    // 恢复历史快照时绝不伪造服务器共同基线，并强制等待用户手动审批同步（A06 修复）
                    awaitingRestoreApproval = true
                    pendingLocalUploadCount = meta.pendingMutationCount
                    InMemorySessionVault.update(restored)
                    InMemorySessionVault.refreshActivityDeadline(preferences.autoLockSeconds)
                    refreshAuditAndSnapshots()
                    showMessage("已验证并从快照「${snapshot.file.name}」恢复到本地（已暂停自动同步，请核对无误后手动点击同步）")
                }.onFailure { err ->
                    showMessage("恢复已拦截（原密码库未被改动）：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    private sealed class LocalDiskReconcileResult {
        data class Ready(
            val effectiveVault: VaultData,
            val preReconcileVault: VaultData,
            val diskChanged: Boolean,
            val diskSha: String?
        ) : LocalDiskReconcileResult()

        data class Abort(val reason: String) : LocalDiskReconcileResult()
    }

    /**
     * 任何本地落盘前强制检查磁盘摘要与真实库身份（A04 防误写防线）：
     * - 磁盘未被外部修改时走零开销快路径；
     * - 磁盘已被外部写入器修改时，验证 KDBX 魔数与 `rootGroupUuid`：
     *   - 若被替换为另一密码库或不可解密，直接拦截并保护磁盘文件；
     *   - 若同库被外部修改，先采纳磁盘最新模型再应用本次增量变换，避免覆盖其他写入器改动！
     */
    private fun reconcileDiskBeforeLocalWriteLocked(
        targetFile: File,
        expectedVault: VaultData,
        expectedDiskSha: String?,
        creds: VaultCredentials,
        backupMgr: RollingBackupManager
    ): LocalDiskReconcileResult {
        if (!targetFile.exists() || targetFile.length() == 0L) {
            // A04-2：原密码库文件已被移走/删除时，绝不在旧路径静默重建副本
            if (expectedDiskSha != null) {
                return LocalDiskReconcileResult.Abort("安全拦截：原密码库文件已被移走或删除，已中止写入以防在旧路径静默重建副本")
            }
            return LocalDiskReconcileResult.Ready(expectedVault, expectedVault, diskChanged = false, diskSha = expectedDiskSha)
        }
        val diskBytes = runCatching { targetFile.readBytes() }.getOrElse { err ->
            return LocalDiskReconcileResult.Abort("读取磁盘密码库失败，已中止写入：${err.message}")
        }
        val diskSha = backupMgr.sha256Hex(diskBytes)
        if (expectedDiskSha != null && diskSha == expectedDiskSha) {
            return LocalDiskReconcileResult.Ready(expectedVault, expectedVault, diskChanged = false, diskSha = diskSha)
        }
        if (!KeyFileGenerator.hasValidKdbxMagic(diskBytes)) {
            return LocalDiskReconcileResult.Abort("安全拦截：磁盘上的文件已不是有效的 KDBX 密码库，已中止写入以保护原文件")
        }
        val diskVault = runCatching { repository.decodeBytes(diskBytes, creds) }.getOrElse {
            return LocalDiskReconcileResult.Abort("安全拦截：磁盘上的密码库已被外部修改且当前凭据无法解密，已中止写入以保护磁盘文件")
        }
        if (diskVault.rootGroupUuid != expectedVault.rootGroupUuid) {
            return LocalDiskReconcileResult.Abort("安全拦截：磁盘上的密码库已被替换为另一个库（rootUuid 变更），已中止写入以保护磁盘上的新库")
        }
        // A04-1：采纳磁盘同库外部修改前，先把「被外部改动过的旧内存条目」留档为本会话祖先，
        // 供同一秒内后续保存动作做三方合并，避免旧表单静默覆盖外部写入器的修改。
        val diskById = diskVault.entries.associateBy { it.uuid }
        for (prevEntry in expectedVault.entries) {
            val diskEntry = diskById[prevEntry.uuid]
            if (diskEntry != null && !diskEntry.hasSameContentAs(prevEntry)) {
                val list = reconciledExternalAncestors.computeIfAbsent(prevEntry.uuid) { mutableListOf() }
                val histItem = prevEntry.toHistoryItem()
                synchronized(list) {
                    if (list.none { it == histItem }) {
                        list.add(0, histItem)
                        while (list.size > 10) list.removeAt(list.lastIndex)
                    }
                }
            }
        }
        latestCommittedVault = diskVault
        lastKnownLocalDiskSha256 = diskSha
        return LocalDiskReconcileResult.Ready(diskVault, expectedVault, diskChanged = true, diskSha = diskSha)
    }

    /**
     * 统一单写入序列化管线：
     * - 所有编辑操作按 FIFO 排队进入 mutationMutex，并在文件锁内先执行磁盘对账（防覆盖外部写入/替换库）；
     * - 通过按会话代次隔离的 busyOpsByGen 维护 isBusy，彻底避免切库后新库假忙卡死（A05）；
     * - C14：先 `prepareLocalMutation` 预提交同步元数据，再覆盖现网 `.kdbx`，密文写入失败立即回滚元数据；
     * - F01：通过 [outcomeRef] + [onOutcome] 在主线程精确回调一次结构化保存结果。
     */
    private fun commitVaultTransformWithDiskContext(
        successMessage: String?,
        busyLabel: String = "正在加密落盘...",
        onCommitted: (VaultData) -> Unit = {},
        onAborted: ((String) -> Unit)? = null,
        onFailed: ((Throwable) -> Unit)? = null,
        outcomeRef: AtomicReference<SaveEntryOutcome?>? = null,
        onOutcome: ((SaveEntryOutcome) -> Unit)? = null,
        transform: (current: VaultData, preReconcile: VaultData, diskChanged: Boolean) -> Pair<VaultData?, String?>
    ) {
        val creds = activeCredentials ?: run {
            onOutcome?.invoke(SaveEntryOutcome(SaveEntryStatus.LOCKED_OR_STALE, "密码库已锁定，当前表单草稿已保留"))
            return
        }
        val gen = sessionGeneration.get()
        val targetFile = currentVaultFile
        val targetBackupMgr = backupManager
        recordUserActivity()
        beginBusy(gen, busyLabel)
        scope.launch {
            try {
                val res = mutationMutex.withLock {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            synchronized(SyncCoordinator.lockForFile(targetFile)) {
                                if (gen != sessionGeneration.get() || activeCredentials !== creds) {
                                    return@synchronized Quad(null, null, null, null)
                                }
                                val baseInMem = latestCommittedVault ?: vaultData
                                    ?: return@synchronized Quad(null, null, null, null)
                                val diskRec = reconcileDiskBeforeLocalWriteLocked(
                                    targetFile = targetFile,
                                    expectedVault = baseInMem,
                                    expectedDiskSha = lastKnownLocalDiskSha256,
                                    creds = creds,
                                    backupMgr = targetBackupMgr
                                )
                                val (effectiveBase, preReconcile, diskChanged) = when (diskRec) {
                                    is LocalDiskReconcileResult.Abort -> {
                                        return@synchronized Quad(null, null, null, diskRec.reason)
                                    }
                                    is LocalDiskReconcileResult.Ready -> {
                                        Triple(diskRec.effectiveVault, diskRec.preReconcileVault, diskRec.diskChanged)
                                    }
                                }
                                val (updated, abortReason) = transform(effectiveBase, preReconcile, diskChanged)
                                if (updated == null) {
                                    return@synchronized Quad(null, null, null, abortReason)
                                }
                                // C14 两阶段写入：元数据预提交成功后才允许覆盖现网密文
                                val storageKey = baselineKeyFor(updated.rootGroupUuid, targetFile)
                                val (prevMeta, meta) = baselineStore.prepareLocalMutation(
                                    updated.rootGroupUuid,
                                    storageKey = storageKey
                                )
                                val savedBytes = try {
                                    repository.saveToFile(targetFile, updated, creds, targetBackupMgr)
                                } catch (writeErr: Exception) {
                                    baselineStore.rollbackLocalMutation(storageKey, prevMeta)
                                    throw writeErr
                                }
                                val sha = targetBackupMgr.sha256Hex(savedBytes)
                                latestCommittedVault = updated
                                lastKnownLocalDiskSha256 = sha
                                Quad(updated, sha, meta, null)
                            }
                        }
                    }
                }
                if (gen != sessionGeneration.get()) {
                    onOutcome?.invoke(
                        SaveEntryOutcome(SaveEntryStatus.LOCKED_OR_STALE, "会话已锁定或切换，已取消本次写入")
                    )
                    return@launch
                }
                res.onSuccess { (committedVault, savedSha, meta, abortReason) ->
                    if (committedVault == null || savedSha == null || meta == null) {
                        if (!abortReason.isNullOrBlank()) {
                            onAborted?.invoke(abortReason) ?: showMessage(abortReason)
                            // 磁盘对账拦截统一映射为「文件已被移走/替换」；表单冲突由 transform 自行给出更精确的状态
                            onOutcome?.invoke(
                                outcomeRef?.get()
                                    ?: SaveEntryOutcome(SaveEntryStatus.FILE_MISSING_OR_REPLACED, abortReason)
                            )
                        } else {
                            onOutcome?.invoke(
                                outcomeRef?.get()
                                    ?: SaveEntryOutcome(SaveEntryStatus.NO_CHANGE, "内容无变化，未写入磁盘")
                            )
                        }
                        return@onSuccess
                    }
                    lastKnownLocalDiskSha256 = savedSha
                    vaultData = committedVault
                    pendingLocalUploadCount = meta.pendingMutationCount
                    InMemorySessionVault.update(committedVault)
                    InMemorySessionVault.refreshActivityDeadline(preferences.autoLockSeconds)
                    onCommitted(committedVault)
                    refreshAuditAndSnapshots()
                    if (successMessage != null) showMessage(successMessage)
                    scheduleDebouncedAutoUpload()
                    onOutcome?.invoke(
                        outcomeRef?.get()
                            ?: SaveEntryOutcome(SaveEntryStatus.SAVED, successMessage ?: "已保存")
                    )
                }.onFailure { err ->
                    showMessage("加密保存失败：${err.message}")
                    onFailed?.invoke(err)
                    val errMsg = err.message.orEmpty()
                    onOutcome?.invoke(
                        if (errMsg.contains("同步元数据")) {
                            SaveEntryOutcome(
                                SaveEntryStatus.METADATA_WRITE_FAILED,
                                "同步元数据写入失败，本次未改动密码库：$errMsg"
                            )
                        } else {
                            SaveEntryOutcome(SaveEntryStatus.ERROR, "加密保存失败：$errMsg")
                        }
                    )
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    private fun commitVaultTransformGuarded(
        successMessage: String?,
        busyLabel: String = "正在加密落盘...",
        onCommitted: (VaultData) -> Unit = {},
        onAborted: ((String) -> Unit)? = null,
        transform: (VaultData) -> Pair<VaultData?, String?>
    ) {
        commitVaultTransformWithDiskContext(
            successMessage = successMessage,
            busyLabel = busyLabel,
            onCommitted = onCommitted,
            onAborted = onAborted
        ) { base, _, _ -> transform(base) }
    }

    private fun commitVaultTransform(
        successMessage: String?,
        busyLabel: String = "正在加密落盘...",
        onCommitted: (VaultData) -> Unit = {},
        transform: (VaultData) -> VaultData
    ) {
        commitVaultTransformGuarded(
            successMessage = successMessage,
            busyLabel = busyLabel,
            onCommitted = onCommitted,
            onAborted = null
        ) { base -> transform(base) to null }
    }

    // ==================== 密码冲突处理中心（Feature 2） ====================

    fun isConflictStaleAgainstCurrentEntry(conflict: VaultConflictRecord): Boolean {
        val current = vaultData ?: return false
        val existing = current.entries.firstOrNull { it.uuid == conflict.entryUuid } ?: return true
        return isEntryModifiedAfterConflict(existing, conflict)
    }

    private fun entryMatchesConflictSnapshot(entry: VaultEntry, snap: EntryHistoryItem): Boolean {
        val baseSame = entry.title == snap.title &&
            entry.username == snap.username &&
            entry.password == snap.password &&
            entry.url == snap.url &&
            entry.notes == snap.notes &&
            entry.tags == snap.tags &&
            entry.customFields == snap.customFields
        if (!baseSame) return false
        if (snap.groupUuid != null && entry.groupUuid != snap.groupUuid) return false
        if (snap.isFavorite != null && entry.isFavorite != snap.isFavorite) return false
        if (snap.expires != null && entry.expires != snap.expires) return false
        if (snap.expiryEpochMillis != null && entry.expiryEpochMillis != snap.expiryEpochMillis) return false
        return true
    }

    private fun isEntryModifiedAfterConflict(existing: VaultEntry, conflict: VaultConflictRecord): Boolean {
        val matchesLocal = entryMatchesConflictSnapshot(existing, conflict.localSnapshot)
        val matchesRemote = entryMatchesConflictSnapshot(existing, conflict.remoteSnapshot)
        if (!matchesLocal && !matchesRemote) return true
        val highWater = maxOf(
            conflict.detectedAtEpochMillis,
            conflict.localSnapshot.modifiedEpochMillis,
            conflict.remoteSnapshot.modifiedEpochMillis
        )
        return existing.lastModifiedEpochMillis > highWater
    }

    fun resolveConflict(
        conflict: VaultConflictRecord,
        choice: ConflictResolutionChoice,
        confirmOverwriteNewer: Boolean = false
    ) {
        if (!isUnlocked || vaultData == null) return
        val credsForRemove = activeCredentials
        val targetFileSnapshot = currentVaultFile
        val chosenWillDelete = when (choice) {
            ConflictResolutionChoice.KEEP_LOCAL -> conflict.localSnapshot.isDeleted
            ConflictResolutionChoice.KEEP_REMOTE -> conflict.remoteSnapshot.isDeleted
            ConflictResolutionChoice.KEEP_BOTH -> conflict.localSnapshot.isDeleted && conflict.remoteSnapshot.isDeleted
        }
        val label = when {
            chosenWillDelete -> "已按删除方裁决永久删除「${conflict.title}」并写入同步墓碑"
            choice == ConflictResolutionChoice.KEEP_LOCAL -> "已采用本机版本处理「${conflict.title}」的冲突"
            choice == ConflictResolutionChoice.KEEP_REMOTE -> "已采用远端版本处理「${conflict.title}」的冲突"
            else -> "已保留「${conflict.title}」的有效版本"
        }

        // 先在单写入队列内校验当前最新条目是否在冲突后又有新编辑，防止旧裁决静默覆盖最新修改（B07 / B01 修复）
        commitVaultTransformGuarded(
            successMessage = label,
            onCommitted = { committedVault ->
                val storageKey = baselineKeyFor(committedVault.rootGroupUuid, targetFileSnapshot)
                runCatching {
                    pendingConflicts = conflictStore.remove(
                        vaultUuid = committedVault.rootGroupUuid,
                        conflictId = conflict.id,
                        vault = committedVault,
                        credentials = credsForRemove,
                        storageKey = storageKey
                    )
                }.onFailure { err ->
                    pendingConflicts = conflictStore.load(
                        vaultUuid = committedVault.rootGroupUuid,
                        vault = committedVault,
                        credentials = credsForRemove,
                        storageKey = storageKey
                    )
                    showMessage("账号已保存，但冲突文件保护拦截了移除操作：${err.message}")
                }
            }
        ) { current ->
            val now = System.currentTimeMillis()
            val existing = current.entries.firstOrNull { it.uuid == conflict.entryUuid }

            val staleReason = when {
                existing == null && !chosenWillDelete && !confirmOverwriteNewer ->
                    "该账号在冲突后已被删除或移除，请先核对后二次确认是否按旧冲突记录恢复"
                existing != null && isEntryModifiedAfterConflict(existing, conflict) && !confirmOverwriteNewer ->
                    "该账号在冲突检测后已被新编辑修改，已拦截旧裁决以防覆盖最新内容；请核对最新版本后再二次确认"
                else -> null
            }
            if (staleReason != null) {
                return@commitVaultTransformGuarded null to staleReason
            }

            val knownGroupUuids = current.groups.map { it.uuid }.toSet()
            fun resolveGroupUuid(preferred: String?, fallback: String): String =
                if (!preferred.isNullOrBlank() && preferred in knownGroupUuids) preferred else fallback

            val defaultGroup = existing?.groupUuid ?: current.defaultActiveGroupUuid()

            var nextDeletedObjects = current.deletedObjects
            val updatedEntries: List<VaultEntry> = when (choice) {
                ConflictResolutionChoice.KEEP_LOCAL, ConflictResolutionChoice.KEEP_REMOTE -> {
                    val chosen = if (choice == ConflictResolutionChoice.KEEP_LOCAL) conflict.localSnapshot else conflict.remoteSnapshot
                    val other = if (choice == ConflictResolutionChoice.KEEP_LOCAL) conflict.remoteSnapshot else conflict.localSnapshot
                    if (chosen.isDeleted) {
                        // B01 修复：选择「已删除」一方时执行真实永久删除并写入墓碑，绝不把空密码占位快照写成活跃条目！
                        val deleteTs = maxOf(now, chosen.modifiedEpochMillis, existing?.lastModifiedEpochMillis?.plus(1L) ?: 0L)
                        nextDeletedObjects = current.deletedObjects.filterNot { it.uuid == conflict.entryUuid } +
                            DeletedObjectRecord(conflict.entryUuid, deleteTs)
                        current.entries.filterNot { it.uuid == conflict.entryUuid }
                    } else {
                        val liveTs = maxOf(now, other.modifiedEpochMillis + 1L, existing?.lastModifiedEpochMillis?.plus(1L) ?: 0L)
                        nextDeletedObjects = current.deletedObjects.filterNot { it.uuid == conflict.entryUuid }
                        if (existing != null) {
                            val extraHistory = buildList {
                                add(existing.toHistoryItem())
                                if (!other.isDeleted) add(other)
                            }
                            current.entries.map { e ->
                                if (e.uuid != existing.uuid) e
                                else e.copy(
                                    groupUuid = resolveGroupUuid(chosen.groupUuid, e.groupUuid),
                                    title = chosen.title,
                                    username = chosen.username,
                                    password = chosen.password,
                                    url = chosen.url,
                                    notes = chosen.notes,
                                    tags = chosen.tags,
                                    isFavorite = chosen.isFavorite ?: e.isFavorite,
                                    customFields = chosen.customFields,
                                    expires = chosen.expires ?: e.expires,
                                    expiryEpochMillis = if (chosen.expires != null) chosen.expiryEpochMillis else e.expiryEpochMillis,
                                    lastModifiedEpochMillis = liveTs,
                                    history = (extraHistory + e.history).distinct().take(20)
                                )
                            }
                        } else {
                            current.entries + VaultEntry(
                                uuid = conflict.entryUuid,
                                groupUuid = resolveGroupUuid(chosen.groupUuid, defaultGroup),
                                title = chosen.title,
                                username = chosen.username,
                                password = chosen.password,
                                url = chosen.url,
                                notes = chosen.notes,
                                tags = chosen.tags,
                                isFavorite = chosen.isFavorite ?: false,
                                customFields = chosen.customFields,
                                expires = chosen.expires ?: false,
                                expiryEpochMillis = chosen.expiryEpochMillis,
                                createdEpochMillis = liveTs,
                                lastModifiedEpochMillis = liveTs
                            )
                        }
                    }
                }

                ConflictResolutionChoice.KEEP_BOTH -> {
                    when {
                        conflict.localSnapshot.isDeleted && conflict.remoteSnapshot.isDeleted -> {
                            val deleteTs = maxOf(now, conflict.localSnapshot.modifiedEpochMillis, conflict.remoteSnapshot.modifiedEpochMillis)
                            nextDeletedObjects = current.deletedObjects.filterNot { it.uuid == conflict.entryUuid } +
                                DeletedObjectRecord(conflict.entryUuid, deleteTs)
                            current.entries.filterNot { it.uuid == conflict.entryUuid }
                        }
                        conflict.localSnapshot.isDeleted || conflict.remoteSnapshot.isDeleted -> {
                            // 一方为删除占位快照时只保留真实存活的一方，绝不生成空密码幽灵副本
                            val survivor = if (conflict.localSnapshot.isDeleted) conflict.remoteSnapshot else conflict.localSnapshot
                            val deletedSide = if (conflict.localSnapshot.isDeleted) conflict.localSnapshot else conflict.remoteSnapshot
                            val liveTs = maxOf(now, deletedSide.modifiedEpochMillis + 1L, existing?.lastModifiedEpochMillis?.plus(1L) ?: 0L)
                            nextDeletedObjects = current.deletedObjects.filterNot { it.uuid == conflict.entryUuid }
                            val survivorEntry = VaultEntry(
                                uuid = existing?.uuid ?: conflict.entryUuid,
                                groupUuid = resolveGroupUuid(survivor.groupUuid, defaultGroup),
                                title = survivor.title,
                                username = survivor.username,
                                password = survivor.password,
                                url = survivor.url,
                                notes = survivor.notes,
                                tags = survivor.tags,
                                isFavorite = survivor.isFavorite ?: existing?.isFavorite ?: false,
                                customFields = survivor.customFields,
                                createdEpochMillis = existing?.createdEpochMillis ?: liveTs,
                                lastModifiedEpochMillis = liveTs,
                                expires = survivor.expires ?: existing?.expires ?: false,
                                expiryEpochMillis = if (survivor.expires != null) survivor.expiryEpochMillis else existing?.expiryEpochMillis,
                                history = existing?.history.orEmpty()
                            )
                            if (existing != null) {
                                current.entries.map { if (it.uuid == existing.uuid) survivorEntry else it }
                            } else {
                                current.entries + survivorEntry
                            }
                        }
                        else -> {
                            val localEntry = VaultEntry(
                                uuid = existing?.uuid ?: conflict.entryUuid,
                                groupUuid = resolveGroupUuid(conflict.localSnapshot.groupUuid, defaultGroup),
                                title = conflict.localSnapshot.title,
                                username = conflict.localSnapshot.username,
                                password = conflict.localSnapshot.password,
                                url = conflict.localSnapshot.url,
                                notes = conflict.localSnapshot.notes,
                                tags = conflict.localSnapshot.tags,
                                isFavorite = conflict.localSnapshot.isFavorite ?: existing?.isFavorite ?: false,
                                customFields = conflict.localSnapshot.customFields,
                                createdEpochMillis = existing?.createdEpochMillis ?: now,
                                lastModifiedEpochMillis = now,
                                expires = conflict.localSnapshot.expires ?: existing?.expires ?: false,
                                expiryEpochMillis = if (conflict.localSnapshot.expires != null) conflict.localSnapshot.expiryEpochMillis else existing?.expiryEpochMillis,
                                history = existing?.history.orEmpty()
                            )
                            val remoteCopyEntry = VaultEntry(
                                uuid = UUID.randomUUID().toString(),
                                groupUuid = resolveGroupUuid(conflict.remoteSnapshot.groupUuid, defaultGroup),
                                title = "${conflict.remoteSnapshot.title.ifBlank { conflict.title }}（远端冲突副本）",
                                username = conflict.remoteSnapshot.username,
                                password = conflict.remoteSnapshot.password,
                                url = conflict.remoteSnapshot.url,
                                notes = conflict.remoteSnapshot.notes,
                                tags = (conflict.remoteSnapshot.tags + "冲突副本").distinct(),
                                isFavorite = conflict.remoteSnapshot.isFavorite ?: existing?.isFavorite ?: false,
                                customFields = conflict.remoteSnapshot.customFields,
                                createdEpochMillis = now,
                                lastModifiedEpochMillis = now,
                                expires = conflict.remoteSnapshot.expires ?: existing?.expires ?: false,
                                expiryEpochMillis = if (conflict.remoteSnapshot.expires != null) conflict.remoteSnapshot.expiryEpochMillis else existing?.expiryEpochMillis
                            )
                            val replaced = if (existing != null) {
                                current.entries.map { if (it.uuid == existing.uuid) localEntry else it }
                            } else {
                                current.entries + localEntry
                            }
                            replaced + remoteCopyEntry
                        }
                    }
                }
            }

            current.copy(
                entries = updatedEntries,
                deletedObjects = nextDeletedObjects,
                metadata = current.metadata.copy(lastModifiedEpochMillis = now)
            ) to null
        }
    }

    // ==================== 密码库恢复与体检中心（Feature 3） ====================

    fun runFullBackupIntegrityAudit() {
        val creds = activeCredentials ?: return
        val current = vaultData ?: return
        val gen = sessionGeneration.get()
        val targetFile = currentVaultFile
        val keyFileSnapshot = selectedKeyFile
        val targetBackupMgr = backupManager
        beginBusy(gen, "正在对现网库、密钥文件及全部加密备份执行完整性验真...")
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        val snaps = targetBackupMgr.listSnapshots()
                        VaultRecoveryInspector.inspectVaultAndBackups(
                            liveVaultFile = targetFile,
                            keyFile = keyFileSnapshot,
                            snapshots = snaps,
                            credentials = creds,
                            expectedRootUuid = current.rootGroupUuid,
                            codec = repository
                        )
                    }
                }
                if (gen != sessionGeneration.get()) return@launch
                res.onSuccess { report ->
                    integrityReport = report
                    if (report.liveVaultHealthy && report.keyFileMatched) {
                        updateActiveProfileAndPersist { it.copy(lastRecoveryVerifiedEpochMillis = report.checkedAtEpochMillis) }
                    }
                    val keyNote = if (report.keyFileMatched) "" else "（警告：磁盘密钥文件不匹配或缺失！）"
                    showMessage(
                        "完整性检查完成：主库${report.liveVaultStatus.label}$keyNote，健康备份 ${report.healthySnapshots}/${report.totalSnapshots} 份"
                    )
                }.onFailure { err ->
                    showMessage("备份完整性检查失败：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    fun runRecoveryDryRun(candidateFile: File, masterPassword: String, keyFile: File?) {
        val gen = sessionGeneration.get()
        val current = activeCredentials ?: return
        val expectedRootUuid = vaultData?.rootGroupUuid ?: return
        val live = currentVaultFile
        val bound = selectedKeyFile
        dryRunResult = null
        beginBusy(gen, "正在只读模拟换机恢复预演（不修改现网库）...")
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    VaultRecoveryInspector.dryRunRecovery(
                        candidateFile = candidateFile,
                        masterPassword = masterPassword,
                        keyFile = keyFile,
                        codec = repository
                    )
                }
                if (gen != sessionGeneration.get() || current !== activeCredentials) return@launch
                dryRunResult = res
                if (res.success) {
                    val independent = runCatching {
                        fun separate(a: File, b: File) = a.canonicalFile != b.canonicalFile &&
                            (!b.exists() || !java.nio.file.Files.isSameFile(a.toPath(), b.toPath()))
                        res.rootGroupUuid == expectedRootUuid && separate(candidateFile, live) &&
                            (if (bound == null) keyFile == null else keyFile != null && separate(keyFile, bound))
                    }.getOrDefault(false)
                    if (independent) {
                        if (updateActiveProfileAndPersist { it.copy(lastBackupTrialEpochMillis = System.currentTimeMillis(),
                                backupTrialRootUuid = expectedRootUuid) }) {
                            showMessage("所选副本验证通过，已记录本库换机预演时间")
                        }
                    } else showMessage("文件可解密。请选择本库的独立备份和配套密钥副本以记录换机预演时间")
                } else {
                    showMessage("模拟换机预演失败：${res.errorMessage}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    fun clearDryRunResult() {
        dryRunResult = null
    }

    fun inspectSnapshotDiff(snapshot: BackupSnapshotInfo) {
        val creds = activeCredentials ?: return
        val current = vaultData ?: return
        val gen = sessionGeneration.get()
        beginBusy(gen, "正在只读解密快照并计算与现网库的字段差异...")
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = snapshot.file.readBytes()
                        val decoded = repository.decodeBytes(bytes, creds)
                        require(decoded.rootGroupUuid == current.rootGroupUuid) {
                            "该快照属于另一个密码库（rootUuid 不一致）"
                        }
                        VaultRecoveryInspector.computeSnapshotDiff(snapshot.file.name, current, decoded)
                    }
                }
                if (gen != sessionGeneration.get()) return@launch
                res.onSuccess { diff ->
                    snapshotDiffPreview = snapshot to diff
                }.onFailure { err ->
                    showMessage("无法预览快照差异：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    fun clearSnapshotDiffPreview() {
        snapshotDiffPreview = null
    }

    // ==================== 同步去向与原因诊断（F02） ====================

    /**
     * F02：纯只读诊断当前同步去向与主阻塞原因。
     * 绝不触发网络请求、写盘，也绝不清空 `awaitingRestoreApproval` 恢复挂起门禁。
     */
    fun diagnoseSyncStatus(): SyncDiagnosticReport = SyncDiagnostics(
        cfg = preferences.syncConfig,
        fileName = currentVaultFile.name,
        unlocked = isUnlocked && vaultData != null,
        vaultSyncStatus = vaultSyncStatus,
        privateDeviceRevoked = privateDeviceRevoked,
        conflictCount = pendingConflicts.size,
        pendingUploads = pendingLocalUploadCount,
        restorePending = awaitingRestoreApproval,
        confirmedVersion = confirmedServerVersion
    ).report()

    // ==================== 历史快照单条目/字段级局部恢复（F03） ====================

    /**
     * F03：从历史快照恢复单个条目或指定字段（正常局部编辑管线）。
     * - 仅只读解密快照，绝不替换整个 KDBX、绝不修改其他条目；
     * - 绝不设置 `awaitingRestoreApproval`，不会暂停用户已有同步配置。
     */
    fun recoverSingleEntryFromSnapshot(
        snapshot: BackupSnapshotInfo,
        entryUuid: String,
        mode: SingleEntryRecoveryMode,
        selectedFields: Set<String> = emptySet(),
        onResult: (SaveEntryOutcome) -> Unit = {}
    ) {
        val creds = activeCredentials
        val current = latestCommittedVault ?: vaultData
        if (!isUnlocked || creds == null || current == null) {
            onResult(SaveEntryOutcome(SaveEntryStatus.LOCKED_OR_STALE, "密码库已锁定，请解锁后再执行快照局部恢复"))
            return
        }
        val gen = sessionGeneration.get()
        beginBusy(gen, "正在只读解密快照并恢复单个条目...")
        val delivered = AtomicBoolean(false)
        fun deliver(outcome: SaveEntryOutcome) {
            if (delivered.compareAndSet(false, true)) onResult(outcome)
        }
        scope.launch {
            try {
                val decodedRes = withContext(Dispatchers.IO) {
                    runCatching {
                        require(snapshot.file.exists() && snapshot.file.length() > 0L) { "快照文件不存在或为空" }
                        val bytes = snapshot.file.readBytes()
                        require(KeyFileGenerator.hasValidKdbxMagic(bytes)) { "快照文件不是有效的 KDBX 4 密文" }
                        repository.decodeBytes(bytes, creds)
                    }
                }
                if (gen != sessionGeneration.get()) {
                    deliver(SaveEntryOutcome(SaveEntryStatus.LOCKED_OR_STALE, "会话已锁定或切换，已取消快照局部恢复"))
                    return@launch
                }
                val decoded = decodedRes.getOrElse { err ->
                    deliver(SaveEntryOutcome(SaveEntryStatus.ERROR, "无法读取该快照：${err.message}"))
                    return@launch
                }
                if (decoded.rootGroupUuid != current.rootGroupUuid) {
                    deliver(SaveEntryOutcome(SaveEntryStatus.ERROR, "该快照属于另一个密码库（rootUuid 不一致），已取消恢复"))
                    return@launch
                }
                val snapEntry = decoded.activeEntries().firstOrNull { it.uuid == entryUuid }
                if (snapEntry == null) {
                    deliver(SaveEntryOutcome(SaveEntryStatus.ERROR, "该快照中已不存在此条目，无法恢复"))
                    return@launch
                }

                val outcomeRef = AtomicReference<SaveEntryOutcome?>(null)
                commitVaultTransformWithDiskContext(
                    successMessage = null,
                    busyLabel = "正在把快照中的单个条目写回密码库...",
                    onAborted = {},
                    outcomeRef = outcomeRef,
                    onOutcome = { outcome -> deliver(outcome) }
                ) { base, _, _ ->
                    val now = System.currentTimeMillis()
                    val existing = base.entries.firstOrNull { it.uuid == entryUuid }
                    when (mode) {
                        SingleEntryRecoveryMode.RESTORE_AS_NEW_COPY -> {
                            val restored = SnapshotRecovery.buildSnapshotRecoveryCopy(base, snapEntry, now)
                            outcomeRef.set(
                                SaveEntryOutcome(
                                    SaveEntryStatus.SAVED,
                                    "已将该条目作为新副本恢复到当前密码库（原 UUID 删除墓碑保持不变）",
                                    restored
                                )
                            )
                            base.copy(
                                entries = base.entries + restored,
                                metadata = base.metadata.copy(lastModifiedEpochMillis = now)
                            ) to null
                        }
                        SingleEntryRecoveryMode.OVERWRITE_EXISTING_ENTRY -> {
                            if (existing == null) {
                                val restored = SnapshotRecovery.buildSnapshotRecoveryCopy(base, snapEntry, now)
                                outcomeRef.set(
                                    SaveEntryOutcome(
                                        SaveEntryStatus.SAVED,
                                        "原条目已不存在，已改为新副本恢复到当前密码库",
                                        restored
                                    )
                                )
                                base.copy(
                                    entries = base.entries + restored,
                                    metadata = base.metadata.copy(lastModifiedEpochMillis = now)
                                ) to null
                            } else {
                                val overwritten = SnapshotRecovery.buildSnapshotOverwriteEntry(base, snapEntry, existing, now)
                                if (hasSameUserContentIgnoringInternalMeta(existing, overwritten)) {
                                    outcomeRef.set(
                                        SaveEntryOutcome(SaveEntryStatus.NO_CHANGE, "快照内容与当前条目一致，无需覆盖", existing)
                                    )
                                    null to null
                                } else {
                                    outcomeRef.set(
                                        SaveEntryOutcome(
                                            SaveEntryStatus.SAVED,
                                            "已用快照版本覆盖「${existing.title}」（旧版本已留档历史）",
                                            overwritten
                                        )
                                    )
                                    base.copy(
                                        entries = base.entries.map { if (it.uuid == existing.uuid) overwritten else it },
                                        metadata = base.metadata.copy(lastModifiedEpochMillis = now)
                                    ) to null
                                }
                            }
                        }
                        SingleEntryRecoveryMode.RESTORE_FIELDS_ONLY -> {
                            when {
                                existing == null -> {
                                    val reason = "当前密码库中已不存在该条目，无法按字段恢复"
                                    outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.CONFLICT_NEEDS_REVIEW, reason))
                                    null to reason
                                }
                                selectedFields.isEmpty() -> {
                                    val reason = "请先选择需要从快照恢复的字段"
                                    outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.ERROR, reason))
                                    null to reason
                                }
                                else -> {
                                    val merged = SnapshotRecovery.buildSnapshotFieldRestoreEntry(snapEntry, existing, selectedFields, now)
                                    if (hasSameUserContentIgnoringInternalMeta(existing, merged)) {
                                        outcomeRef.set(
                                            SaveEntryOutcome(SaveEntryStatus.NO_CHANGE, "所选字段与当前条目一致，无需恢复", existing)
                                        )
                                        null to null
                                    } else {
                                        outcomeRef.set(
                                            SaveEntryOutcome(
                                                SaveEntryStatus.SAVED,
                                                "已按所选字段从快照恢复「${existing.title}」（旧版本已留档历史）",
                                                merged
                                            )
                                        )
                                        base.copy(
                                            entries = base.entries.map { if (it.uuid == existing.uuid) merged else it },
                                            metadata = base.metadata.copy(lastModifiedEpochMillis = now)
                                        ) to null
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    // ==================== 2FA 验证器增强（Feature 4） ====================

    fun isTotpPinned(entry: VaultEntry): Boolean =
        TotpManager.isTotpPinned(entry)

    fun toggleTotpPinned(entryUuid: String) {
        if (!isUnlocked || vaultData == null) return
        val currentlyPinned = vaultData?.entries?.firstOrNull { it.uuid == entryUuid }?.let { isTotpPinned(it) } ?: false
        commitVaultTransform(
            successMessage = if (!currentlyPinned) "已置顶该 2FA 验证码" else "已取消置顶"
        ) { current ->
            val now = System.currentTimeMillis()
            val updatedEntries = current.entries.map { e ->
                if (e.uuid != entryUuid) e
                else {
                    val nextFields = e.customFields.toMutableMap()
                    if (nextFields["totp_pinned"] == "true") {
                        nextFields.remove("totp_pinned")
                    } else {
                        nextFields["totp_pinned"] = "true"
                    }
                    e.copy(customFields = nextFields, lastModifiedEpochMillis = now)
                }
            }
            current.copy(entries = updatedEntries, metadata = current.metadata.copy(lastModifiedEpochMillis = now))
        }
    }

    fun filteredTotpEntries(query: String = "", onlyFavorites: Boolean = false): List<VaultEntry> =
        TotpManager.filteredTotpEntries(vaultData, query, onlyFavorites)

    fun exportAllTotpEncrypted(passphrase: String) =
        requestAuthentication("导出全部 2FA 加密备份") { writeVerifiedTotpBackup(passphrase) }

    private fun writeVerifiedTotpBackup(passphrase: String) {
        com.vaultkeep.core.crypto.MasterPasswordPolicy.backupError(passphrase)?.let { return showMessage(it) }
        val vault = vaultData ?: return
        val plainJson = TotpImporter.exportVaultTotpAsJson(vault)
        if (plainJson.isBlank() || plainJson == "[]") {
            showMessage("当前密码库暂无可导出的 2FA 令牌")
            return
        }
        val encrypted = runCatching {
            TotpEncryptedBackupCodec.encryptJson(plainJson, passphrase)
        }.getOrElse { err ->
            showMessage("加密导出失败：${err.message}")
            return
        }
        val generation = sessionGeneration.get()
        platformBridge.saveBytesToPickedFile(
            kind = com.vaultkeep.app.platform.ExportKind.ENCRYPTED_TOTP,
            protectedFiles = protectedExportFiles(),
            title = "导出加密 2FA 备份包（.vk2fa · AES-256-GCM）",
            defaultFileName = "vaultkeep_2fa_encrypted.vk2fa",
            bytesProvider = {
                check(generation == sessionGeneration.get()) { "密码库已锁定或切换" }
                encrypted.toByteArray(Charsets.UTF_8)
            },
            onResult = { _, msg -> showMessage(msg) }
        )
    }

    fun clearPendingEncryptedTotpText() {
        pendingEncryptedTotpText = null
    }

    fun decryptPendingEncryptedTotp(passphrase: String, onResult: (TotpParseResult) -> Unit) {
        val cipherText = pendingEncryptedTotpText ?: return
        val gen = sessionGeneration.get()
        beginBusy(gen, "正在使用 AES-256-GCM 解密 .vk2fa 2FA 备份...")
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        val plainJson = TotpEncryptedBackupCodec.decryptToJson(cipherText, passphrase)
                        val parsed = TotpImporter.parseFlexibleInput(plainJson)
                        require(parsed.tokens.isNotEmpty()) { "解密成功但备份包中未包含有效 2FA 密钥" }
                        parsed.copy(detectedFormat = "VaultKeep 加密 2FA 备份 (.vk2fa)")
                    }
                }
                if (gen != sessionGeneration.get()) return@launch
                res.onSuccess { parsed ->
                    pendingEncryptedTotpText = null
                    onResult(parsed)
                }.onFailure { err ->
                    showMessage("解密 .vk2fa 失败（请检查导出密码）：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    fun verifyTotpMigrationCode(observedCode: String): List<TotpConsistencyMatch> {
        val vault = vaultData ?: return emptyList()
        return TotpImporter.verifyMigratedCodeConsistency(vault, observedCode)
    }

    /**
     * 将类 2fa.fun 即时查看器中的单个 2FA 密钥加密存入当前密码库。
     */
    fun quickSaveTotpEntry(
        title: String,
        accountName: String,
        config: TotpConfig,
        attachToMatchingEntries: Boolean = true,
        password: String = "",
        notes: String = "",
        sourceHint: String = "手动添加"
    ) {
        val cleanTitle = title.trim().ifBlank { config.issuer.ifBlank { accountName.trim() }.ifBlank { "2FA 令牌" } }
        val token = ParsedTotpToken(
            title = cleanTitle,
            accountName = accountName.trim().ifBlank { config.accountName },
            config = config.copy(
                issuer = cleanTitle,
                accountName = accountName.trim().ifBlank { config.accountName }
            ),
            sourceHint = sourceHint.ifBlank { "手动添加" },
            password = password,
            notes = notes
        )
        commitImportedTotpTokens(listOf(token), attachToMatchingEntries = attachToMatchingEntries)
    }

    /**
     * 通用智能解析本地 2FA 文件：
     * - 自动识别 SQLite `PhoneFactor`（Microsoft Authenticator）、二维码图片（Google 迁移码/标准 2FA 二维码）、
     *   以及 JSON / CSV / TXT / URI 文本文件。
     */
    fun parseTotpFromPickedFile(
        file: File,
        includeMicrosoftAccounts: Boolean = true,
        cleanup: () -> Unit = {},
        onResult: (TotpParseResult?, String?) -> Unit
    ) {
        val gen = sessionGeneration.get()
        beginBusy(gen, "正在离线解析 ${file.name} 中的 2FA 密钥...")
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    try {
                        runCatching {
                            val header = ByteArray(16)
                            val readLen = file.inputStream().use { it.read(header) }
                            val isSqlite = readLen >= 15 && String(header, 0, 15, Charsets.US_ASCII) == "SQLite format 3"
                            val isImage = isLikelyImageFile(file, header, readLen)

                            when {
                                isSqlite -> {
                                    val rows = platformBridge.readMicrosoftAuthenticatorSqlite(file).getOrThrow()
                                    TotpImporter.parseMicrosoftAuthenticatorRows(rows, includeMicrosoftAccounts = includeMicrosoftAccounts)
                                }
                                isImage -> {
                                    val pixels = platformBridge.decodeImagePixels(file).getOrThrow()
                                    val qrText = QrCodeCodec.decodeQrFromArgbPixels(
                                        pixels.width,
                                        pixels.height,
                                        pixels.argbPixels
                                    ) ?: throw IllegalArgumentException(
                                        "未能在图片「${file.name}」中识别到清晰的二维码，请确保二维码完整、无遮挡"
                                    )
                                    val parsed = TotpImporter.parseFlexibleInput(qrText)
                                    if (parsed.tokens.isEmpty()) {
                                        throw IllegalArgumentException("二维码已识别，但内容不是有效的 2FA/Google 迁移链接：${qrText.take(64)}")
                                    }
                                    parsed.copy(detectedFormat = "二维码图片 → ${parsed.detectedFormat}")
                                }
                                else -> {
                                    val text = file.readText(Charsets.UTF_8)
                                    if (TotpEncryptedBackupCodec.isEncryptedBackup(text)) {
                                        scope.launch {
                                            if (gen == sessionGeneration.get()) {
                                                pendingEncryptedTotpText = text.trim()
                                            }
                                        }
                                        TotpParseResult(emptyList(), "VaultKeep 加密 2FA 备份 (.vk2fa)")
                                    } else {
                                        TotpImporter.parseFlexibleInput(text)
                                    }
                                }
                            }
                        }
                    } finally {
                        // Android 瞬时缓存目录解析完立即销毁，不残留明文导入副本（P0-5 修复）
                        runCatching { cleanup() }
                    }
                }
                if (gen != sessionGeneration.get()) return@launch
                if (pendingEncryptedTotpText != null) return@launch
                res.onSuccess { parsed ->
                    if (parsed.tokens.isEmpty()) {
                        val hint = parsed.warnings.firstOrNull() ?: "文件中未找到可导入的 2FA 密钥"
                        showMessage(hint)
                        onResult(null, hint)
                    } else {
                        onResult(parsed, null)
                    }
                }.onFailure { err ->
                    val msg = "解析 2FA 文件失败：${err.message}"
                    showMessage(msg)
                    onResult(null, msg)
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    /**
     * 摄像头实时扫码解析 2FA（Google 迁移二维码 / 标准 otpauth:// / 纯 Base32）。
     */
    fun scanQrForTotpFromCamera(onParsed: (TotpParseResult) -> Unit) {
        recordUserActivity()
        platformBridge.scanQrCodeFromCamera("将摄像头对准 Google 迁移二维码或任意 2FA 二维码") { qrText, err ->
            if (!err.isNullOrBlank()) {
                showMessage(err)
                return@scanQrCodeFromCamera
            }
            if (qrText.isNullOrBlank()) return@scanQrCodeFromCamera
            val parsed = TotpImporter.parseFlexibleInput(qrText)
            if (parsed.tokens.isEmpty()) {
                showMessage("摄像头已扫到二维码，但内容不是有效的 2FA 密钥：${qrText.take(48)}")
            } else {
                onParsed(parsed.copy(detectedFormat = "摄像头实时扫码 → ${parsed.detectedFormat}"))
            }
        }
    }

    /**
     * 桌面端屏幕一键识码（纯内存抓屏，不留存任何明文截图）。
     */
    fun scanQrForTotpFromScreen(onParsed: (TotpParseResult) -> Unit) {
        recordUserActivity()
        platformBridge.scanQrCodeFromScreen { qrText, err ->
            if (!err.isNullOrBlank()) {
                showMessage(err)
                return@scanQrCodeFromScreen
            }
            if (qrText.isNullOrBlank()) return@scanQrCodeFromScreen
            val parsed = TotpImporter.parseFlexibleInput(qrText)
            if (parsed.tokens.isEmpty()) {
                showMessage("屏幕已识别二维码，但内容不是有效的 2FA 密钥：${qrText.take(48)}")
            } else {
                onParsed(parsed.copy(detectedFormat = "屏幕一键识码 → ${parsed.detectedFormat}"))
            }
        }
    }

    /**
     * 摄像头实时扫码识别方案 B 一次性配对码（vaultkeep-pair://v1/...）。
     */
    fun scanQrForPairingBundle(onScanned: (String) -> Unit) {
        recordUserActivity()
        platformBridge.scanQrCodeFromCamera("将摄像头对准另一台设备的方案 B 配对二维码") { qrText, err ->
            if (!err.isNullOrBlank()) {
                showMessage(err)
                return@scanQrCodeFromCamera
            }
            if (qrText.isNullOrBlank()) return@scanQrCodeFromCamera
            val trimmed = qrText.trim()
            if (trimmed.startsWith("vaultkeep-pair://v1/")) {
                onScanned(trimmed)
                showMessage("已扫码填入方案 B 配对码，请点击配对按钮完成授权")
            } else {
                showMessage("扫到的二维码不是方案 B 配对码：${trimmed.take(40)}")
            }
        }
    }

    /**
     * 将已预览确认的 2FA 令牌列表加密写入 KDBX 4.1 密码库并自动同步。
     */
    fun commitImportedTotpTokens(
        tokens: List<ParsedTotpToken>,
        attachToMatchingEntries: Boolean = true,
        onDone: () -> Unit = {}
    ) {
        if (!isUnlocked || vaultData == null || tokens.isEmpty()) return
        val creds = activeCredentials ?: return
        val gen = sessionGeneration.get()
        val targetFile = currentVaultFile
        val targetBackupMgr = backupManager
        beginBusy(gen, "正在加密写入 ${tokens.size} 条 2FA 动态密钥...")
        scope.launch {
            try {
                val res = mutationMutex.withLock {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            synchronized(SyncCoordinator.lockForFile(targetFile)) {
                                if (gen != sessionGeneration.get() || activeCredentials !== creds) {
                                    throw IllegalStateException("会话已切换或锁定，取消 2FA 导入")
                                }
                                val baseInMem = latestCommittedVault ?: vaultData
                                    ?: throw IllegalStateException("密码库已锁定")
                                val baseVault = when (
                                    val rec = reconcileDiskBeforeLocalWriteLocked(
                                        targetFile = targetFile,
                                        expectedVault = baseInMem,
                                        expectedDiskSha = lastKnownLocalDiskSha256,
                                        creds = creds,
                                        backupMgr = targetBackupMgr
                                    )
                                ) {
                                    is LocalDiskReconcileResult.Abort -> throw IllegalStateException(rec.reason)
                                    is LocalDiskReconcileResult.Ready -> rec.effectiveVault
                                }
                                val summary = TotpImporter.importTokensIntoVault(
                                    tokens = tokens,
                                    currentVault = baseVault,
                                    attachToMatchingEntries = attachToMatchingEntries
                                )
                                var pendingCount = pendingLocalUploadCount
                                var savedSha = lastKnownLocalDiskSha256
                                if (summary.addedNewCount > 0 || summary.attachedToExistingCount > 0) {
                                    // C14：先预提交同步元数据，再覆盖现网 .kdbx；写入失败立即回滚元数据
                                    val storageKey = baselineKeyFor(summary.updatedVault.rootGroupUuid, targetFile)
                                    val (prevMeta, meta) = baselineStore.prepareLocalMutation(
                                        summary.updatedVault.rootGroupUuid,
                                        storageKey = storageKey
                                    )
                                    val savedBytes = try {
                                        repository.saveToFile(targetFile, summary.updatedVault, creds, targetBackupMgr)
                                    } catch (writeErr: Exception) {
                                        baselineStore.rollbackLocalMutation(storageKey, prevMeta)
                                        throw writeErr
                                    }
                                    savedSha = targetBackupMgr.sha256Hex(savedBytes)
                                    pendingCount = meta.pendingMutationCount
                                    latestCommittedVault = summary.updatedVault
                                    lastKnownLocalDiskSha256 = savedSha
                                }
                                Triple(summary, pendingCount, savedSha)
                            }
                        }
                    }
                }
                if (gen != sessionGeneration.get()) return@launch
                res.onSuccess { (s, pendingCount, savedSha) ->
                    if (savedSha != null) lastKnownLocalDiskSha256 = savedSha
                    vaultData = s.updatedVault
                    if (s.addedNewCount > 0 || s.attachedToExistingCount > 0) {
                        pendingLocalUploadCount = pendingCount
                        InMemorySessionVault.update(s.updatedVault)
                        InMemorySessionVault.refreshActivityDeadline(preferences.autoLockSeconds)
                        refreshAuditAndSnapshots()
                        scheduleDebouncedAutoUpload()
                    }
                    showMessage(
                        "2FA 导入完成：新增 ${s.addedNewCount} 条，关联已有账号 ${s.attachedToExistingCount} 条，跳过重复 ${s.skippedDuplicateCount} 条"
                    )
                    onDone()
                }.onFailure { err ->
                    showMessage("写入 2FA 失败：${err.message}")
                }
            } finally {
                endBusy(gen)
            }
        }
    }

    fun exportAllTotpToFile(asJson: Boolean) =
        requestAuthentication("导出全部 2FA 明文密钥") { writeVerifiedTotp(asJson) }

    private fun writeVerifiedTotp(asJson: Boolean) {
        val vault = vaultData ?: return
        val content = if (asJson) {
            TotpImporter.exportVaultTotpAsJson(vault)
        } else {
            TotpImporter.exportVaultTotpAsUriLines(vault)
        }
        if (content.isBlank() || content == "[]") {
            showMessage("当前密码库暂无可导出的 2FA 令牌")
            return
        }
        val fileName = if (asJson) "vaultkeep_2fa_export.json" else "vaultkeep_2fa_uris.txt"
        val generation = sessionGeneration.get()
        platformBridge.saveBytesToPickedFile(
            kind = if (asJson) com.vaultkeep.app.platform.ExportKind.JSON else com.vaultkeep.app.platform.ExportKind.TXT,
            protectedFiles = protectedExportFiles(),
            title = if (asJson) "导出 2FA JSON（含明文密钥，请妥善保管）" else "导出标准 otpauth:// 列表（含明文密钥）",
            defaultFileName = fileName,
            bytesProvider = {
                check(generation == sessionGeneration.get()) { "密码库已锁定或切换" }
                content.toByteArray(Charsets.UTF_8)
            },
            onResult = { _, msg -> showMessage(msg) }
        )
    }

    private fun isLikelyImageFile(file: File, header: ByteArray, readLen: Int): Boolean {
        val ext = file.extension.lowercase()
        if (ext in setOf("png", "jpg", "jpeg", "bmp", "gif", "webp")) return true
        if (readLen >= 8 && header[0] == 0x89.toByte() && header[1] == 0x50.toByte() && header[2] == 0x4E.toByte() && header[3] == 0x47.toByte()) return true
        if (readLen >= 3 && header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()) return true
        if (readLen >= 2 && header[0] == 0x42.toByte() && header[1] == 0x4D.toByte()) return true
        return false
    }

    // ==================== 单条同步确认、改密助手、恢复码/Passkey、应急列表、站点规则与凭据轮换 ====================

    fun getEntrySyncStatus(entry: VaultEntry): EntrySyncStatusReport {
        val curHash = EntryExtensions.computeContentSha256(entry)
        val stamp = entrySyncedVersions[entry.uuid]
        val serverConfirmed = stamp != null && stamp.contentSha256 == curHash && stamp.confirmedServerVersion > 0L
        val entryVer = if (serverConfirmed) stamp?.confirmedServerVersion else null
        val cfg = preferences.syncConfig
        val syncConfigured = cfg.mode != SyncMode.LOCAL_ONLY && cfg.syncEnabled
        val activeDevices = vaultSyncStatus?.devices.orEmpty().filter { !it.isRevoked }
        val hasDeviceReceipts = activeDevices.isNotEmpty()
        val devices = activeDevices.map { dev ->
            EntryDeviceSyncItem(
                deviceId = dev.deviceId,
                deviceName = dev.name,
                platform = dev.platform,
                isCurrent = dev.isCurrent,
                confirmed = serverConfirmed && entryVer != null && dev.ackedVersion >= entryVer,
                ackedVersion = dev.ackedVersion,
                ackedAtEpochMillis = dev.ackedAt.takeIf { it > 0L } ?: dev.lastSeenAt.takeIf { it > 0L }
            )
        }
        val latestServerVersion = vaultSyncStatus?.currentVersion?.takeIf { it > 0L }
            ?: confirmedServerVersion
            ?: PrivateSyncClient.parseVersionFromEtag(lastSyncedEtag).takeIf { it > 0L }
        val entryConfirmedAt = if (serverConfirmed) {
            stamp?.confirmedAtEpochMillis?.takeIf { it > 0L }
                ?: vaultSyncStatus?.recentVersions?.firstOrNull { it.version == entryVer }?.createdAt?.takeIf { it > 0L }
                ?: vaultSyncStatus?.updatedAt?.takeIf { it > 0L }
        } else {
            null
        }
        val serverUpdatedAt = vaultSyncStatus?.updatedAt?.takeIf { it > 0L } ?: entryConfirmedAt
        val effectiveLastSync = lastSyncEpochMillis ?: serverUpdatedAt ?: entryConfirmedAt
        val shortTimeFmt = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
            .withZone(java.time.ZoneId.systemDefault())
        val confirmedTimeText = entryConfirmedAt?.let { shortTimeFmt.format(java.time.Instant.ofEpochMilli(it)) }
        val localSaved = vaultData?.entries?.any { it.uuid == entry.uuid } == true
        val summary = when {
            serverConfirmed && hasDeviceReceipts -> {
                val confirmedCount = devices.count { it.confirmed }
                val prefix = confirmedTimeText?.let { "已于 $it 同步" } ?: "服务器已同步"
                "$prefix · $confirmedCount/${devices.size} 台设备已确认"
            }
            serverConfirmed -> {
                val prefix = confirmedTimeText?.let { "已于 $it 同步至服务器" } ?: "服务器已确认同步"
                "$prefix，暂未拉取他端回执"
            }
            !syncConfigured -> "纯本地：仅保存在本机，未启用服务器同步"
            localSaved -> "本机已保存待同步到服务器"
            else -> "本机尚未保存该条目"
        }
        return EntrySyncStatusReport(
            localSaved = localSaved,
            syncConfigured = syncConfigured,
            serverConfirmed = serverConfirmed,
            entryConfirmedServerVersion = entryVer,
            latestServerVersion = latestServerVersion,
            hasDeviceReceipts = hasDeviceReceipts,
            devices = devices,
            lastSyncEpochMillis = effectiveLastSync,
            summary = summary,
            entryConfirmedAtEpochMillis = entryConfirmedAt,
            serverUpdatedAtEpochMillis = serverUpdatedAt
        )
    }

    fun startPasswordRotation(entryUuid: String, proposedNewPassword: String, onResult: (SaveEntryOutcome) -> Unit = {}) {
        if (proposedNewPassword.isEmpty()) {
            onResult(SaveEntryOutcome(SaveEntryStatus.ERROR, "新密码不能为空，无法开始安全改密"))
            return
        }
        if (!isUnlocked || vaultData == null || activeCredentials == null) {
            onResult(SaveEntryOutcome(SaveEntryStatus.LOCKED_OR_STALE, "密码库已锁定，无法开始安全改密"))
            return
        }
        val delivered = AtomicBoolean(false)
        fun deliver(outcome: SaveEntryOutcome) {
            if (delivered.compareAndSet(false, true)) onResult(outcome)
        }
        val outcomeRef = AtomicReference<SaveEntryOutcome?>(null)
        commitVaultTransformWithDiskContext(
            successMessage = "已暂存待确认的新旧双版本密码，请先在目标网站完成改密后再确认提交",
            outcomeRef = outcomeRef,
            onOutcome = { deliver(it) }
        ) { current, _, _ ->
            val existing = current.entries.firstOrNull { it.uuid == entryUuid }
            if (existing == null) {
                val reason = "目标账号已不存在，无法开始安全改密"
                outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.CONFLICT_NEEDS_REVIEW, reason))
                return@commitVaultTransformWithDiskContext null to reason
            }
            val now = maxOf(System.currentTimeMillis(), existing.lastModifiedEpochMillis + 1L)
            val rotation = PendingPasswordRotation(
                oldPassword = existing.password,
                newPassword = proposedNewPassword,
                startedAtEpochMillis = now,
                targetUrl = existing.url
            )
            val nextCustom = existing.customFields.toMutableMap()
            nextCustom[VaultEntry.CUSTOM_FIELD_PENDING_ROTATION] =
                EntryExtensions.encodePendingRotation(rotation)
            val updated = existing.copy(
                customFields = nextCustom,
                lastModifiedEpochMillis = now
            )
            outcomeRef.set(
                SaveEntryOutcome(
                    SaveEntryStatus.SAVED,
                    "已安全暂存待改密的新旧双版本（旧密码保持不变）",
                    updated
                )
            )
            current.copy(
                entries = current.entries.map { if (it.uuid == existing.uuid) updated else it },
                metadata = current.metadata.copy(lastModifiedEpochMillis = now)
            ) to null
        }
    }

    fun commitPasswordRotation(entryUuid: String, onResult: (SaveEntryOutcome) -> Unit = {}) {
        if (!isUnlocked || vaultData == null || activeCredentials == null) {
            onResult(SaveEntryOutcome(SaveEntryStatus.LOCKED_OR_STALE, "密码库已锁定，无法确认改密"))
            return
        }
        val delivered = AtomicBoolean(false)
        fun deliver(outcome: SaveEntryOutcome) {
            if (delivered.compareAndSet(false, true)) onResult(outcome)
        }
        val outcomeRef = AtomicReference<SaveEntryOutcome?>(null)
        commitVaultTransformWithDiskContext(
            successMessage = "已确认完成改密并保存新密码",
            outcomeRef = outcomeRef,
            onOutcome = { deliver(it) }
        ) { current, _, _ ->
            val existing = current.entries.firstOrNull { it.uuid == entryUuid }
            if (existing == null) {
                val reason = "目标账号已不存在，无法确认改密"
                outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.CONFLICT_NEEDS_REVIEW, reason))
                return@commitVaultTransformWithDiskContext null to reason
            }
            val pending = EntryExtensions.parsePendingRotation(existing)
            if (pending == null) {
                val reason = "当前条目没有待确认的改密暂存，无法提交"
                outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.ERROR, reason))
                return@commitVaultTransformWithDiskContext null to reason
            }
            val now = maxOf(System.currentTimeMillis(), existing.lastModifiedEpochMillis + 1L)
            val nextCustom = existing.customFields.toMutableMap()
            nextCustom.remove(VaultEntry.CUSTOM_FIELD_PENDING_ROTATION)
            nextCustom[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT] = now.toString()
            val historySnapshot = existing.copy(
                customFields = existing.customFields - VaultEntry.CUSTOM_FIELD_PENDING_ROTATION
            ).toHistoryItem()
            val updated = existing.copy(
                password = pending.newPassword,
                customFields = nextCustom,
                lastModifiedEpochMillis = now,
                history = (listOf(historySnapshot) + existing.history).take(20)
            )
            outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.SAVED, "已确认完成改密并保存新密码", updated))
            current.copy(
                entries = current.entries.map { if (it.uuid == existing.uuid) updated else it },
                metadata = current.metadata.copy(lastModifiedEpochMillis = now)
            ) to null
        }
    }

    fun cancelPasswordRotation(entryUuid: String, onResult: (SaveEntryOutcome) -> Unit = {}) {
        if (!isUnlocked || vaultData == null || activeCredentials == null) {
            onResult(SaveEntryOutcome(SaveEntryStatus.LOCKED_OR_STALE, "密码库已锁定，无法取消改密"))
            return
        }
        val delivered = AtomicBoolean(false)
        fun deliver(outcome: SaveEntryOutcome) {
            if (delivered.compareAndSet(false, true)) onResult(outcome)
        }
        val outcomeRef = AtomicReference<SaveEntryOutcome?>(null)
        commitVaultTransformWithDiskContext(
            successMessage = "已取消改密暂存，原密码保持不变",
            outcomeRef = outcomeRef,
            onOutcome = { deliver(it) }
        ) { current, _, _ ->
            val existing = current.entries.firstOrNull { it.uuid == entryUuid }
            if (existing == null) {
                val reason = "目标账号已不存在，无法取消改密"
                outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.CONFLICT_NEEDS_REVIEW, reason))
                return@commitVaultTransformWithDiskContext null to reason
            }
            val now = maxOf(System.currentTimeMillis(), existing.lastModifiedEpochMillis + 1L)
            val nextCustom = existing.customFields.toMutableMap()
            nextCustom.remove(VaultEntry.CUSTOM_FIELD_PENDING_ROTATION)
            val updated = existing.copy(
                customFields = nextCustom,
                lastModifiedEpochMillis = now
            )
            outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.SAVED, "已取消改密暂存，原密码保持不变", updated))
            current.copy(
                entries = current.entries.map { if (it.uuid == existing.uuid) updated else it },
                metadata = current.metadata.copy(lastModifiedEpochMillis = now)
            ) to null
        }
    }

    fun updateEntryRecoveryCodes(entryUuid: String, codes: List<RecoveryCodeItem>, onResult: (SaveEntryOutcome) -> Unit = {}) {
        if (!isUnlocked || vaultData == null || activeCredentials == null) {
            onResult(SaveEntryOutcome(SaveEntryStatus.LOCKED_OR_STALE, "密码库已锁定，无法更新恢复码"))
            return
        }
        val delivered = AtomicBoolean(false)
        fun deliver(outcome: SaveEntryOutcome) {
            if (delivered.compareAndSet(false, true)) onResult(outcome)
        }
        val outcomeRef = AtomicReference<SaveEntryOutcome?>(null)
        commitVaultTransformWithDiskContext(
            successMessage = "已更新恢复码清单",
            outcomeRef = outcomeRef,
            onOutcome = { deliver(it) }
        ) { current, _, _ ->
            val existing = current.entries.firstOrNull { it.uuid == entryUuid }
            if (existing == null) {
                val reason = "目标账号已不存在，无法更新恢复码"
                outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.CONFLICT_NEEDS_REVIEW, reason))
                return@commitVaultTransformWithDiskContext null to reason
            }
            val now = maxOf(System.currentTimeMillis(), existing.lastModifiedEpochMillis + 1L)
            val nextCustom = existing.customFields.toMutableMap()
            if (codes.isEmpty()) {
                nextCustom.remove(VaultEntry.CUSTOM_FIELD_RECOVERY_CODES)
            } else {
                nextCustom[VaultEntry.CUSTOM_FIELD_RECOVERY_CODES] =
                    EntryExtensions.encodeRecoveryCodes(codes)
            }
            val updated = existing.copy(
                customFields = nextCustom,
                lastModifiedEpochMillis = now
            )
            outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.SAVED, "已更新恢复码清单", updated))
            current.copy(
                entries = current.entries.map { if (it.uuid == existing.uuid) updated else it },
                metadata = current.metadata.copy(lastModifiedEpochMillis = now)
            ) to null
        }
    }

    fun toggleRecoveryCodeUsed(entryUuid: String, code: String, used: Boolean, onResult: (SaveEntryOutcome) -> Unit = {}) {
        if (!isUnlocked) {
            onResult(SaveEntryOutcome(SaveEntryStatus.LOCKED_OR_STALE, "密码库已锁定，无法更新恢复码状态"))
            return
        }
        val entry = vaultData?.entries?.firstOrNull { it.uuid == entryUuid }
        if (entry == null) {
            onResult(SaveEntryOutcome(SaveEntryStatus.ERROR, "目标账号已不存在，无法更新恢复码状态"))
            return
        }
        val items = EntryExtensions.parseRecoveryCodes(entry)
        if (items.none { it.code == code }) {
            onResult(SaveEntryOutcome(SaveEntryStatus.ERROR, "未找到指定的恢复码"))
            return
        }
        val now = System.currentTimeMillis()
        val updatedItems = items.map { item ->
            if (item.code == code) {
                item.copy(
                    used = used,
                    usedAtEpochMillis = if (used) now else null
                )
            } else {
                item
            }
        }
        updateEntryRecoveryCodes(entryUuid, updatedItems, onResult)
    }

    fun updateEntryPasskeys(entryUuid: String, passkeys: List<PasskeyMetadata>, onResult: (SaveEntryOutcome) -> Unit = {}) {
        if (!isUnlocked || vaultData == null || activeCredentials == null) {
            onResult(SaveEntryOutcome(SaveEntryStatus.LOCKED_OR_STALE, "密码库已锁定，无法更新 Passkey 元数据"))
            return
        }
        val delivered = AtomicBoolean(false)
        fun deliver(outcome: SaveEntryOutcome) {
            if (delivered.compareAndSet(false, true)) onResult(outcome)
        }
        val outcomeRef = AtomicReference<SaveEntryOutcome?>(null)
        commitVaultTransformWithDiskContext(
            successMessage = "已更新 Passkey 元数据",
            outcomeRef = outcomeRef,
            onOutcome = { deliver(it) }
        ) { current, _, _ ->
            val existing = current.entries.firstOrNull { it.uuid == entryUuid }
            if (existing == null) {
                val reason = "目标账号已不存在，无法更新 Passkey 元数据"
                outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.CONFLICT_NEEDS_REVIEW, reason))
                return@commitVaultTransformWithDiskContext null to reason
            }
            val now = maxOf(System.currentTimeMillis(), existing.lastModifiedEpochMillis + 1L)
            val nextCustom = existing.customFields.toMutableMap()
            if (passkeys.isEmpty()) {
                nextCustom.remove(VaultEntry.CUSTOM_FIELD_PASSKEYS)
            } else {
                nextCustom[VaultEntry.CUSTOM_FIELD_PASSKEYS] = EntryExtensions.encodePasskeys(passkeys)
            }
            val updated = existing.copy(
                customFields = nextCustom,
                lastModifiedEpochMillis = now
            )
            outcomeRef.set(SaveEntryOutcome(SaveEntryStatus.SAVED, "已更新 Passkey 元数据", updated))
            current.copy(
                entries = current.entries.map { if (it.uuid == existing.uuid) updated else it },
                metadata = current.metadata.copy(lastModifiedEpochMillis = now)
            ) to null
        }
    }

    fun changeMasterCredentials(
        currentPassword: String, newPassword: String, newKeyFile: File?, keepExistingKeyFile: Boolean,
        followOnly: Boolean = false, onResult: (Boolean, String) -> Unit
    ) {
        com.vaultkeep.core.crypto.MasterPasswordPolicy.error(newPassword)?.let {
            onResult(false, it)
            return
        }
        runCredentialChange(currentPassword, newPassword, if (keepExistingKeyFile) selectedKeyFile else newKeyFile,
            keepExistingKeyFile, followOnly, null, null, onResult)
    }

    /** Already re-encrypted locally (including upgrades from 2.2.8). Never rewrite this device's vault. */
    fun repairCredentialSync(
        currentPassword: String, previousPassword: String, previousKeyFile: File?,
        onResult: (Boolean, String) -> Unit
    ) {
        if (previousPassword.isEmpty()) return onResult(false, "请填写换密前的主密码")
        runCredentialChange(currentPassword, currentPassword, selectedKeyFile, true, false,
            previousPassword, previousKeyFile, onResult)
    }

    private class CredentialCommit(
        val vault: VaultData,
        val bytes: ByteArray,
        val metadata: SyncBaselineMetadata,
        val credentials: VaultCredentials
    )

    private fun runCredentialChange(
        currentPassword: String, newPassword: String, targetKeyFile: File?, keepExistingKeyFile: Boolean,
        followOnly: Boolean, previousPassword: String?, previousKeyFile: File?,
        onResult: (Boolean, String) -> Unit
    ) {
        val oldCreds = activeCredentials
        if (!isUnlocked || oldCreds == null) return onResult(false, "请先解锁本机库")
        if (oldCreds.masterPassword != currentPassword) return onResult(false, "本机当前主密码不正确")
        val repair = previousPassword != null
        val cfg = preferences.syncConfig
        val online = cfg.syncEnabled && cfg.mode != SyncMode.LOCAL_ONLY
        if (!online && (repair || followOnly)) return onResult(false, "请先在设置中打开当前库同步总开关")
        if (online && cfg.mode == SyncMode.PRIVATE_SYNC_V1 &&
            (privateDeviceRevoked || cfg.privateSyncAccessToken.isBlank())) {
            return onResult(false, "同步设备未授权，请先检查配对")
        }
        if (online && cfg.mode == SyncMode.LAN_DIRECT) {
            return onResult(false, "局域网直连需先暂停同步，在两台设备分别使用相同的新凭据换密，再恢复直连")
        }
        if (online && awaitingRestoreApproval) return onResult(false, "请先核对并确认快照恢复，再换密")
        val gen = sessionGeneration.get()
        val configGen = syncConfigGeneration.get()
        val targetFile = currentVaultFile
        val targetBackupMgr = backupManager
        val profileId = preferences.activeProfileId
        val lock = SyncCoordinator.lockForFile(targetFile)
        fun current(expected: VaultCredentials) = gen == sessionGeneration.get() &&
            profileId == preferences.activeProfileId && activeCredentials === expected && isUnlocked &&
            configGen == syncConfigGeneration.get() &&
            (!online || (preferences.syncConfig.syncEnabled && !awaitingRestoreApproval &&
                !(cfg.mode == SyncMode.PRIVATE_SYNC_V1 && privateDeviceRevoked)))
        fun readKey(file: File?): ByteArray? = file?.let {
            require(it.canonicalFile != targetFile.canonicalFile && it.isFile && it.length() > 0) { "所选密钥文件无效" }
            it.readBytes().also { data -> require(data.isNotEmpty()) { "密钥文件为空" } }
        }
        if (!syncInProgress.compareAndSet(false, true)) return onResult(false, "正在同步，请稍后重试")
        beginBusy(gen, if (online) "正在核对两端密码库与凭据…" else "正在更换本机凭据…")
        scope.launch {
            var local: CredentialCommit? = null
            val result = try {
                runCatching {
                    mutationMutex.withLock {
                        withContext(Dispatchers.IO) {
                            check(current(oldCreds)) { "会话或同步配置已变化" }
                            val keyBytes = readKey(targetKeyFile)
                            if (keepExistingKeyFile) check(keyBytes.contentEquals(oldCreds.keyFileBytes)) { "本机密钥文件已变化" }
                            val target = if (repair) oldCreds else VaultCredentials(newPassword, keyBytes, targetKeyFile?.name)
                            val plan = if (online) {
                                val provider = checkNotNull(SyncProviderFactory.create(cfg))
                                val previous = when {
                                    followOnly -> null
                                    previousPassword != null -> VaultCredentials(previousPassword, readKey(previousKeyFile), previousKeyFile?.name)
                                    else -> oldCreds
                                }
                                try {
                                    CredentialMigration.prepare(provider, repository, previous, target)
                                } finally {
                                    if (repair) previous?.keyFileBytes?.fill(0)
                                }
                            } else null
                            val committed = synchronized(lock) {
                                check(current(oldCreds)) { "会话或同步配置已变化" }
                                val original = targetFile.readBytes()
                                check(lastKnownLocalDiskSha256 == targetBackupMgr.sha256Hex(original)) {
                                    "本机密码库已被外部更改，请重新解锁并核对"
                                }
                                val disk = repository.decodeBytes(original, oldCreds)
                                check(disk.rootGroupUuid == latestCommittedVault?.rootGroupUuid) { "本机密码库已变化" }
                                val storageKey = baselineKeyFor(disk.rootGroupUuid, targetFile)
                                val meta = baselineStore.loadMetadata(disk.rootGroupUuid, storageKey)
                                if (plan != null) {
                                    check(!meta.awaitingRestoreApproval) { "请先确认快照恢复" }
                                    plan.requireMatching(disk)
                                    if (plan.needsUpload && !original.contentEquals(plan.original.bytes)) {
                                        val remoteBackup = targetBackupMgr.createSnapshotFromBytes(
                                            targetFile, plan.original.bytes, "before_remote_change")
                                        check(remoteBackup?.readBytes().contentEquals(plan.original.bytes)) { "远端原件备份校验失败" }
                                    }
                                }
                                val snapshot = checkNotNull(targetBackupMgr.createSnapshot(targetFile,
                                    if (repair) "before_sync_repair" else "before_master_change"))
                                check(snapshot.readBytes().contentEquals(original)) { "换密前备份校验失败" }
                                if (repair) CredentialCommit(disk, original, meta, oldCreds)
                                else writeRotatedVault(targetFile, targetBackupMgr, targetKeyFile, original, snapshot,
                                    disk, storageKey, oldCreds, target) { current(oldCreds) }
                            }
                            local = committed
                            if (plan == null) return@withContext committed.metadata

                            // No network calls inside a file lock. Recheck the binding, file and key before PUT and after GET.
                            fun unchanged() = synchronized(lock) {
                                current(target) && targetFile.readBytes().contentEquals(committed.bytes) &&
                                    readKey(targetKeyFile).contentEquals(target.keyFileBytes)
                            }
                            val remote = plan.confirm(committed.vault, committed.bytes, ::unchanged)
                            synchronized(lock) {
                                check(unchanged()) { "本机文件或同步配置已变化" }
                                val id = committed.vault.rootGroupUuid
                                baselineStore.saveConfirmedBaseline(
                                    vaultUuid = id, confirmedKdbxBytes = remote.bytes, remoteEtag = remote.etag,
                                    confirmedRevision = committed.metadata.localRevision,
                                    remoteBindingKey = SyncBaselineStore.bindingKeyFor(cfg), storageKey = baselineKeyFor(id, targetFile),
                                    approvedRestoreGeneration = committed.metadata.restoreGeneration, confirmedVault = committed.vault
                                )
                            }
                        }
                    }
                }
            } finally {
                syncInProgress.set(false)
                endBusy(gen)
            }
            val saved = local
            if (saved != null && !repair) runCatching { platformBridge.clearBiometricUnlock(targetFile.absolutePath) }
            if (gen != sessionGeneration.get()) {
                onResult(false, if (saved != null) "请用本机当前凭据重新解锁，核对同步状态" else "会话已锁定或切换")
                return@launch
            }
            if (saved != null && activeCredentials === saved.credentials) {
                vaultData = latestCommittedVault ?: saved.vault
                InMemorySessionVault.update(checkNotNull(vaultData))
                refreshAuditAndSnapshots()
                if (configGen == syncConfigGeneration.get()) {
                    pendingLocalUploadCount = result.getOrNull()?.pendingMutationCount ?: saved.metadata.pendingMutationCount
                    if (online && result.isSuccess) {
                        val confirmed = result.getOrThrow()
                        lastSyncedBaselineVault = saved.vault
                        lastSyncedEtag = confirmed.confirmedEtag
                        entrySyncedVersions = confirmed.entrySyncedVersions
                        lastSyncEpochMillis = System.currentTimeMillis()
                        confirmedServerVersion = PrivateSyncClient.parseVersionFromEtag(confirmed.confirmedEtag).takeIf { it > 0L }
                        acknowledgeVersion(cfg, confirmedServerVersion, confirmed.confirmedEtag)
                    }
                }
            }
            val failure = result.exceptionOrNull()
            val msg = when {
                failure != null && saved != null && !repair ->
                    "本机已换密，远端未确认。请保留新旧凭据，使用「修复换密同步」。${failure.message.orEmpty()}"
                failure != null -> failure.message ?: "操作未完成，请核对密码库和凭据"
                !online -> "本机凭据已更换。请单独备份密钥文件，按需重新启用生物识别"
                repair -> "已验证远端与本机使用相同凭据，换密同步已修复"
                followOnly -> "本机已跟随远端换密，请使用新凭据解锁"
                else -> "本机与远端已换密。请在其他设备选择「跟随其他设备」并使用同一份密钥"
            }
            if (online && configGen == syncConfigGeneration.get()) lastSyncMessage = msg
            showMessage(msg)
            onResult(result.isSuccess, msg)
        }
    }

    /** Called under the vault file lock. A failed local commit must never reach the network upload step. */
    private fun writeRotatedVault(
        targetFile: File, targetBackupMgr: RollingBackupManager, targetKeyFile: File?, original: ByteArray,
        snapshot: File, effectiveBase: VaultData, storageKey: String, oldCreds: VaultCredentials,
        newCreds: VaultCredentials, current: () -> Boolean
    ): CredentialCommit {
        val savedBytes = repository.encodeToBytes(effectiveBase, newCreds)
        val reloaded = repository.decodeBytes(savedBytes, newCreds)
        check(reloaded.hasSameSemanticContentAs(effectiveBase)) { "换密后内容校验失败" }
        val newSha = targetBackupMgr.sha256Hex(savedBytes)
        val id = effectiveBase.rootGroupUuid
        val keyBytes = newCreds.keyFileBytes
        val (prevMeta, meta) = baselineStore.prepareLocalMutation(id, storageKey = storageKey)
        var written = false
        try {
            conflictStore.withRotatedCredentials(id, storageKey, oldCreds, newCreds) {
                check(current()) { "会话已切换或锁定" }
                check(original.contentEquals(targetFile.readBytes())) { "密码库已被外部更改" }
                targetBackupMgr.atomicWriteKdbx(targetFile, savedBytes, false)
                written = true
                check(targetFile.readBytes().contentEquals(savedBytes)) { "密码库落盘校验失败" }
                check(targetKeyFile?.readBytes().contentEquals(keyBytes)) { "密钥文件已变化" }
                synchronized(credentialCommitLock) {
                    check(current()) { "会话已切换或锁定" }
                    check(updateActiveProfileAndPersist {
                        it.copy(keyFilePath = targetKeyFile?.absolutePath.orEmpty(),
                            lastBackupTrialEpochMillis = null, backupTrialRootUuid = "",
                            lastRecoveryVerifiedEpochMillis = null)
                    }) { "无法保存新密钥配置，已取消更换" }
                    activeCredentials = newCreds
                    selectedKeyFile = targetKeyFile
                    latestCommittedVault = reloaded
                    lastKnownLocalDiskSha256 = newSha
                    lastSyncedBaselineVault = null
                    authenticationRequest = null
                }
            }
        } catch (err: Throwable) {
            if (written) {
                try {
                    targetBackupMgr.atomicWriteKdbx(targetFile, original, false)
                    check(targetFile.readBytes().contentEquals(original))
                } catch (rollback: Exception) {
                    err.addSuppressed(rollback)
                    throw IllegalStateException("回滚密码库失败，请使用原凭据恢复快照 ${snapshot.name}", err)
                }
            }
            baselineStore.rollbackLocalMutation(storageKey, prevMeta)
            throw err
        }
        return CredentialCommit(reloaded, savedBytes, meta, newCreds)
    }

    fun listEmergencyCriticalEntries(): List<VaultEntry> {
        val keywordRegex = Regex(
            "google|apple|icloud|microsoft|github|aliyun|aws|cloudflare|bank|alipay|wechat|weixin|qq|mail|gmail|outlook|ssh|root|admin|金融|银行|邮箱|服务器",
            RegexOption.IGNORE_CASE
        )
        fun isCriticalFlag(entry: VaultEntry): Boolean {
            val flag = entry.customFields[VaultEntry.CUSTOM_FIELD_EMERGENCY_CRITICAL]?.trim()?.lowercase()
            return flag == "1" || flag == "true"
        }
        fun emergencyPriority(entry: VaultEntry): Int = when {
            isCriticalFlag(entry) -> 0
            entry.hasTotp -> 1
            entry.isFavorite -> 2
            keywordRegex.containsMatchIn(entry.title) ||
                keywordRegex.containsMatchIn(entry.url) ||
                entry.tags.any { keywordRegex.containsMatchIn(it) } -> 3
            else -> 4
        }
        return vaultData?.activeEntries().orEmpty()
            .sortedWith(
                compareBy<VaultEntry> { emergencyPriority(it) }
                    .thenByDescending { it.lastModifiedEpochMillis }
            )
    }

    fun markEntryEmergencyCritical(entryUuid: String, critical: Boolean) {
        if (!isUnlocked || vaultData == null) return
        commitVaultTransform(
            successMessage = if (critical) "已标记为应急关键账号" else "已取消应急关键标记"
        ) { current ->
            val now = System.currentTimeMillis()
            current.copy(
                entries = current.entries.map { entry ->
                    if (entry.uuid != entryUuid) {
                        entry
                    } else {
                        val nextCustom = entry.customFields.toMutableMap()
                        if (critical) {
                            nextCustom[VaultEntry.CUSTOM_FIELD_EMERGENCY_CRITICAL] = "true"
                        } else {
                            nextCustom.remove(VaultEntry.CUSTOM_FIELD_EMERGENCY_CRITICAL)
                        }
                        entry.copy(customFields = nextCustom, lastModifiedEpochMillis = now)
                    }
                },
                metadata = current.metadata.copy(lastModifiedEpochMillis = now)
            )
        }
    }

    fun upsertSiteRule(rule: SiteRule): Boolean {
        val siteKey = SiteRuleEngine.normalizeSiteKey(rule.siteKey)
        if (siteKey.isEmpty()) return false
        val cleanedLinkedDomains = rule.linkedDomains
            .map { SiteRuleEngine.normalizeSiteKey(it) }
            .filter { it.isNotEmpty() && it != siteKey }
            .distinct()
        val normalized = rule.copy(
            siteKey = siteKey,
            linkedDomains = cleanedLinkedDomains
        )
        val existing = preferences.siteRules
        val index = existing.indexOfFirst { SiteRuleEngine.normalizeSiteKey(it.siteKey) == siteKey }
        val nextRules = if (index >= 0) {
            existing.toMutableList().also { it[index] = normalized }
        } else {
            existing + normalized
        }
        return persistPreferences(preferences.copy(siteRules = nextRules))
    }

    fun deleteSiteRule(siteKey: String): Boolean {
        val key = SiteRuleEngine.normalizeSiteKey(siteKey)
        if (key.isEmpty()) return false
        val filtered = preferences.siteRules.filterNot {
            SiteRuleEngine.normalizeSiteKey(it.siteKey) == key
        }
        return persistPreferences(preferences.copy(siteRules = filtered))
    }

    fun diagnoseAutofillForSite(targetUrl: String, androidPackage: String? = null): AutofillDiagnosticReport {
        val isDesktop = platformBridge.isDesktop
        val connectorLabel = if (isDesktop) "浏览器插件桥接" else "Android 系统自动填充"
        val connectorConnected = if (isDesktop) {
            browserBridgeRunning
        } else {
            platformBridge.isSystemAutofillEnabled()
        }
        return SiteRuleEngine.diagnose(
            unlocked = isUnlocked,
            connectorConnected = connectorConnected,
            connectorLabel = connectorLabel,
            vault = vaultData,
            targetUrl = targetUrl,
            androidPackage = androidPackage,
            rules = preferences.siteRules
        )
    }

    fun ignoredSecurityIssues(): Set<SecurityIssue> {
        val vault = vaultData ?: return emptySet()
        val saved = preferences.ignoredRiskRevisions
        if (!isUnlocked || saved.isEmpty()) return emptySet()
        val reminders = IssueReminders(activeProfile.id, vault)
        return auditReport?.issues.orEmpty().filterTo(mutableSetOf()) { reminders.ignored(it, saved) }
    }

    fun setIssueIgnored(issue: SecurityIssue, ignore: Boolean) {
        val vault = vaultData ?: return
        if (!isUnlocked || issue !in auditReport?.issues.orEmpty()) return
        val saved = preferences.ignoredRiskRevisions
        val updated = IssueReminders(activeProfile.id, vault).update(issue, saved, ignore)
        if (saved != updated) persistPreferences(preferences.copy(ignoredRiskRevisions = updated))
    }

    fun updatePenalizeStalePasswords(enabled: Boolean) {
        persistPreferences(preferences.copy(penalizeStalePasswords = enabled))
        refreshAuditAndSnapshots()
    }

    fun backgroundSyncStateSummary(): Pair<String, Boolean> {
        if (!isUnlocked) return "等待解锁" to false
        val cfg = preferences.syncConfig
        if (cfg.mode == SyncMode.LOCAL_ONLY) return "纯本地离线" to true
        if (!cfg.syncEnabled) return "同步已暂停" to false
        if (privateDeviceRevoked) return "本机授权已吊销" to false
        if (awaitingRestoreApproval) return "恢复待人工确认" to false
        if (pendingConflicts.isNotEmpty()) return "有 ${pendingConflicts.size} 条冲突待裁决" to false
        val msg = lastSyncMessage
        if (msg != null && (msg.contains("失败") || msg.contains("异常"))) {
            return "离线或同步异常" to false
        }
        if (pendingLocalUploadCount > 0) return "待上传 $pendingLocalUploadCount 条" to false
        return "已同步" to true
    }

    fun loadSnapshotEntriesForRecovery(snapshot: BackupSnapshotInfo, onResult: (List<VaultEntry>?, String?) -> Unit) {
        val creds = activeCredentials
        val current = latestCommittedVault ?: vaultData
        if (creds == null || current == null) {
            onResult(null, "请先解锁密码库后再从快照恢复单个条目")
            return
        }
        val expectedRootUuid = current.rootGroupUuid
        val gen = sessionGeneration.get()
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    require(snapshot.file.exists() && snapshot.file.length() > 0L) { "快照文件不存在或为空" }
                    val snapshotBytes = snapshot.file.readBytes()
                    require(KeyFileGenerator.hasValidKdbxMagic(snapshotBytes)) { "快照文件不是有效的 KDBX 4 密文" }
                    val decoded = repository.decodeBytes(snapshotBytes, creds)
                    require(decoded.rootGroupUuid == expectedRootUuid) {
                        "该快照属于另一个密码库（rootUuid 不一致），已拦截恢复以保护现网密码库"
                    }
                    decoded.activeEntries()
                }
            }
            if (gen != sessionGeneration.get()) {
                onResult(null, "会话已锁定或切换，已取消读取快照")
                return@launch
            }
            res.onSuccess { entries -> onResult(entries, null) }
                .onFailure { err -> onResult(null, err.message ?: "读取快照失败") }
        }
    }

    // ==================== 邮箱取件：配置、导入与严格按需拉取 ====================

    fun updateMailboxProxyUrl(proxyUrl: String): Boolean {
        val value = proxyUrl.trim()
        val mode = MailRouteMode.of(value)
        if (mode == MailRouteMode.CUSTOM && !runCatching {
                val uri = java.net.URI(if ("://" in value) value else "http://$value")
                uri.scheme.lowercase() in setOf("http", "socks5", "socks") && !uri.host.isNullOrBlank() &&
                    uri.port in 1..65535 && uri.userInfo == null && uri.path in listOf("", "/") &&
                    uri.query == null && uri.fragment == null
            }.getOrDefault(false)) {
            showMessage("请输入 HTTP 或 SOCKS5 代理地址和端口，请勿包含凭据")
            return false
        }
        if (!persistPreferences(preferences.copy(mailboxProxyUrl = value))) return false
        invalidateMailboxRequests()
        showMessage("取件网络已保存 · ${mode.label}")
        return true
    }

    /** 自定义每次拉取的邮件数量（1..200），并持久化记住用户习惯。 */
    fun updateMailboxFetchLimit(limit: Int): Boolean {
        val safe = limit.coerceIn(1, 200)
        if (!persistPreferences(preferences.copy(mailboxFetchLimit = safe))) return false
        mailboxFetchLimit = safe
        return true
    }

    /**
     * 批量导入邮箱账户：按小写邮箱在现有活跃邮箱条目上去重，命中则更新配置（保留历史），
     * 否则新建条目；全程复用 [commitVaultTransform] 原子写 KDBX 并触发正常同步防抖。
     */
    fun importMailboxBulk(
        rawText: String,
        onDone: (importedCount: Int, updatedCount: Int, warnings: List<String>) -> Unit = { _, _, _ -> }
    ) {
        val result = MailboxImporter.parseBulk(rawText)
        lastMailboxImportWarnings = result.warnings
        if (result.accounts.isEmpty()) {
            showMessage("未识别到可导入的邮箱账户，请按“邮箱----密码----Client ID----Refresh Token”或“邮箱----App专用密码”格式填写")
            onDone(0, 0, result.warnings)
            return
        }
        if (!isUnlocked || vaultData == null) {
            showMessage("请先解锁密码库后再导入邮箱账户")
            onDone(0, 0, result.warnings)
            return
        }

        val imported = intArrayOf(0)
        val updated = intArrayOf(0)
        val firstTouchedUuid = arrayOfNulls<String>(1)
        val updatedIds = mutableSetOf<String>()

        commitVaultTransform(
            successMessage = null,
            busyLabel = "正在加密导入邮箱账户...",
            onCommitted = {
                if (updatedIds.isNotEmpty()) removeMailboxCache(updatedIds)
                showMessage("邮箱导入完成：新增 ${imported[0]} 个，更新 ${updated[0]} 个")
                if (selectedMailboxUuid == null) selectedMailboxUuid = firstTouchedUuid[0]
                onDone(imported[0], updated[0], result.warnings)
            }
        ) { current ->
            val now = System.currentTimeMillis()
            val entries = current.entries.toMutableList()
            val existingByEmail = current.activeEntries()
                .filter { it.isMailboxAccount }
                .mapNotNull { entry ->
                    val email = (EntryExtensions.parseMailboxConfig(entry)?.email ?: entry.username).trim()
                    email.takeIf { it.isNotEmpty() }?.lowercase()?.let { it to entry }
                }
                .toMap()

            result.accounts.forEach { parsed ->
                val key = parsed.email.trim().lowercase()
                val encoded = EntryExtensions.encodeMailboxConfig(parsed.config)
                val existing = existingByEmail[key]
                if (existing != null) {
                    val next = existing.copy(
                        password = if (parsed.password.isNotEmpty()) parsed.password else existing.password,
                        customFields = existing.customFields.toMutableMap().apply {
                            put(VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG, encoded)
                        },
                        lastModifiedEpochMillis = now,
                        history = (listOf(existing.toHistoryItem()) + existing.history).take(20)
                    )
                    val idx = entries.indexOfFirst { it.uuid == existing.uuid }
                    if (idx >= 0) entries[idx] = next else entries += next
                    updated[0]++
                    updatedIds += existing.uuid
                    if (firstTouchedUuid[0] == null) firstTouchedUuid[0] = existing.uuid
                } else {
                    val created = VaultEntry(
                        groupUuid = current.defaultActiveGroupUuid(),
                        title = parsed.email,
                        username = parsed.email,
                        password = parsed.password,
                        tags = listOf("邮箱取件", parsed.config.provider.displayName),
                        customFields = mapOf(VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG to encoded)
                    )
                    entries += created
                    imported[0]++
                    if (firstTouchedUuid[0] == null) firstTouchedUuid[0] = created.uuid
                }
            }
            current.copy(
                entries = entries,
                metadata = current.metadata.copy(lastModifiedEpochMillis = now)
            )
        }
    }

    /** 手动新增或编辑单个邮箱配置（Outlook OAuth2 / iCloud App 专用密码 / 自定义 IMAP / 别名过滤）。 */
    fun saveManualMailbox(
        email: String,
        password: String,
        provider: MailboxProvider,
        authType: MailboxAuthType,
        clientId: String = "",
        refreshToken: String = "",
        imapHost: String = "",
        imapPort: Int = 993,
        preferredProtocol: String = "AUTO",
        aliasFilter: String = "",
        existingUuid: String? = null,
        onDone: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        val cleanEmail = email.trim()
        if (cleanEmail.isEmpty() || !cleanEmail.contains("@")) {
            val msg = "请填写有效的邮箱地址"
            showMessage(msg)
            onDone(false, msg)
            return
        }
        if (!isUnlocked || vaultData == null) {
            val msg = "请先解锁密码库后再保存邮箱配置"
            showMessage(msg)
            onDone(false, msg)
            return
        }
        val host = imapHost.trim().ifBlank {
            when (provider) {
                MailboxProvider.ICLOUD -> "imap.mail.me.com"
                MailboxProvider.OUTLOOK, MailboxProvider.HOTMAIL -> "outlook.office365.com"
                MailboxProvider.GENERIC_IMAP -> ""
            }
        }
        if (authType == MailboxAuthType.IMAP_PASSWORD && host.isBlank()) {
            val msg = "请填写 IMAP 主机地址"
            showMessage(msg)
            onDone(false, msg)
            return
        }
        val config = MailboxAccountConfig(
            provider = provider,
            authType = authType,
            email = cleanEmail,
            clientId = clientId.trim(),
            refreshToken = refreshToken.trim(),
            imapHost = host,
            imapPort = imapPort.coerceIn(1, 65535),
            preferredProtocol = preferredProtocol.ifBlank { "AUTO" },
            aliasFilter = aliasFilter.trim()
        )
        val encoded = EntryExtensions.encodeMailboxConfig(config)

        commitVaultTransform(
            successMessage = null,
            busyLabel = "正在加密保存邮箱配置...",
            onCommitted = { committed ->
                val msg = if (existingUuid == null) "已新增邮箱 $cleanEmail" else "已更新邮箱 $cleanEmail"
                if (existingUuid != null) removeMailboxCache(setOf(existingUuid))
                showMessage(msg)
                if (selectedMailboxUuid == null || selectedMailboxUuid == existingUuid) {
                    selectedMailboxUuid = committed.activeEntries()
                        .firstOrNull { it.isMailboxAccount && it.username.equals(cleanEmail, ignoreCase = true) }?.uuid
                }
                onDone(true, msg)
            }
        ) { current ->
            val now = System.currentTimeMillis()
            val entries = current.entries.toMutableList()
            val existing = existingUuid?.let { uuid -> entries.firstOrNull { it.uuid == uuid } }
            if (existing != null) {
                val next = existing.copy(
                    title = cleanEmail,
                    username = cleanEmail,
                    password = password,
                    tags = listOf("邮箱取件", provider.displayName),
                    customFields = existing.customFields.toMutableMap().apply {
                        put(VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG, encoded)
                    },
                    lastModifiedEpochMillis = now,
                    history = (listOf(existing.toHistoryItem()) + existing.history).take(20)
                )
                val idx = entries.indexOfFirst { it.uuid == existing.uuid }
                if (idx >= 0) entries[idx] = next else entries += next
            } else {
                entries += VaultEntry(
                    groupUuid = current.defaultActiveGroupUuid(),
                    title = cleanEmail,
                    username = cleanEmail,
                    password = password,
                    tags = listOf("邮箱取件", provider.displayName),
                    customFields = mapOf(VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG to encoded)
                )
            }
            current.copy(
                entries = entries,
                metadata = current.metadata.copy(lastModifiedEpochMillis = now)
            )
        }
    }

    fun deleteMailboxEntry(entryUuid: String) {
        if (!isUnlocked) return
        removeMailboxCache(setOf(entryUuid))
        if (selectedMailboxUuid == entryUuid) selectedMailboxUuid = null
        moveToRecycleBin(entryUuid)
    }

    private fun invalidateMailboxRequests(ids: Set<String>? = null) {
        mailboxBatch?.cancel()
        mailboxBatch = null
        mailboxBatchStatus = ""
        mailboxRequests.invalidate(ids)
        fetchingMailboxUuids = if (ids == null) emptySet() else fetchingMailboxUuids - ids
        fetchingMailboxUuid = fetchingMailboxUuids.lastOrNull()
    }

    fun clearMailboxCache(entryUuid: String? = null) {
        if (!isUnlocked) return
        if (removeMailboxCache(entryUuid?.let { setOf(it) })) {
            showMessage(if (entryUuid == null) "已清空此密码库的邮件缓存" else "已清空当前邮箱缓存")
        }
    }

    private fun removeMailboxCache(ids: Set<String>?): Boolean {
        invalidateMailboxRequests(ids)
        mailboxMessagesByUuid = if (ids == null) emptyMap() else mailboxMessagesByUuid - ids
        mailboxErrorByUuid = if (ids == null) emptyMap() else mailboxErrorByUuid - ids
        mailboxChannelByUuid = if (ids == null) emptyMap() else mailboxChannelByUuid - ids
        mailboxLastFetchedAtByUuid = if (ids == null) emptyMap() else mailboxLastFetchedAtByUuid - ids
        mailboxRoutes = if (ids == null) emptyMap() else mailboxRoutes - ids
        return flushMailboxCache()
    }

    fun rememberMailboxLayout(accountsWidth: Int, listPercent: Int): Boolean =
        persistPreferences(preferences.copy(
            mailboxAccountsWidth = accountsWidth.coerceIn(250, 540),
            mailboxListPercent = listPercent.coerceIn(25, 75)
        ))

    fun updateMailboxCacheDays(days: Int): Boolean {
        if (!isUnlocked || days !in 0..365) return false
        if (!persistPreferences(preferences.copy(mailboxCacheDays = days))) return false
        if (days > 0) {
            val cutoff = System.currentTimeMillis() - days * 86_400_000L
            mailboxMessagesByUuid = mailboxMessagesByUuid.mapValues { (uuid, messages) ->
                messages.filter { (if (it.cachedAtEpochMillis > 0) it.cachedAtEpochMillis else mailboxLastFetchedAtByUuid[uuid] ?: 0L) > cutoff }
            }
            val expired = mailboxLastFetchedAtByUuid.filterValues { it <= cutoff }.keys
            if (!removeMailboxCache(expired)) return false
        } else if (!flushMailboxCache()) return false
        showMessage(if (days == 0) "邮件仅保留至锁库" else "加密缓存保留 $days 天")
        return true
    }

    // A profile may be rebound to another vault, or a different file with the same root UUID.
    private fun activeMailboxCacheKey(): String =
        preferences.activeProfileId.ifBlank { "vp_default" } + "_" + baselineKeyFor(checkNotNull(vaultData).rootGroupUuid)

    private fun buildCurrentMailboxCacheSnapshot(): MailboxCacheSnapshot {
        val days = preferences.mailboxCacheDays
        if (days <= 0) return MailboxCacheSnapshot()
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        val map = LinkedHashMap<String, MailboxCachedAccount>()
        for (entry in mailboxEntries) {
            val uuid = entry.uuid
            val fetchedAt = mailboxLastFetchedAtByUuid[uuid] ?: continue
            if (fetchedAt <= cutoff) continue
            map[uuid] = MailboxCachedAccount(
                messages = mailboxMessagesByUuid[uuid].orEmpty().filter {
                    (it.cachedAtEpochMillis.takeIf { stamp -> stamp > 0 } ?: fetchedAt) > cutoff
                }.take(400),
                channel = mailboxChannelByUuid[uuid].orEmpty(),
                lastFetchedAtEpochMillis = fetchedAt,
                route = mailboxRoutes[uuid].orEmpty(),
                email = entry.username
            )
        }
        return MailboxCacheSnapshot(map)
    }

    // Explicit cleanup must finish before a subsequent lock/unlock can restore the cache.
    private fun flushMailboxCache(): Boolean {
        val key = activeMailboxCacheKey()
        val ok = mailboxCacheStore.saveLatest(key, mailboxCacheStore.reserve(key), buildCurrentMailboxCacheSnapshot())
        if (!ok) showMessage("邮件缓存更新失败，请检查本机加密密钥和存储权限")
        return ok
    }

    private fun restoreMailboxCacheForVault(loaded: VaultData) {
        invalidateMailboxRequests()
        val active = loaded.activeEntries().filter { it.isMailboxAccount }.associateBy { it.uuid }
        val key = activeMailboxCacheKey()
        val cached = mailboxCacheStore.load(key, active.keys, preferences.mailboxCacheDays)
            .byMailboxUuid.filter { (id, account) -> account.email.equals(active[id]?.username, true) }
        mailboxMessagesByUuid = cached.mapValues { it.value.messages }
        mailboxChannelByUuid = cached.mapValues { it.value.channel }
        mailboxRoutes = cached.mapValues { it.value.route }
        mailboxLastFetchedAtByUuid = cached.mapValues { it.value.lastFetchedAtEpochMillis }
        mailboxErrorByUuid = emptyMap()
        selectedMailboxUuid = cached.maxByOrNull { it.value.lastFetchedAtEpochMillis }?.key
    }

    fun fetchMailboxMessages(
        entryUuid: String,
        folder: MailFolder = selectedMailboxFolder,
        limit: Int = mailboxFetchLimit
    ) {
        recordUserActivity()
        startMailboxRequest(entryUuid, folder, limit)
    }

    fun fetchMailboxBody(uuid: String, message: MailMessage) {
        if (message.bodyLoaded || mailboxMessagesByUuid[uuid]?.contains(message) != true) return
        recordUserActivity()
        startMailboxRequest(uuid, message.folder, 1, message)
    }

    fun fetchMailboxGroup(ids: List<String>) {
        if (!isUnlocked || mailboxBatch?.isActive == true) return
        recordUserActivity()
        val gen = sessionGeneration.get()
        val folder = selectedMailboxFolder
        val limit = mailboxFetchLimit
        val queue = ids.distinct().associateWith { mailboxRequests[it] }
        mailboxBatch = scope.launch {
            var finished = 0
            var failed = 0
            for ((id, previous) in queue) {
                if (!isUnlocked || sessionGeneration.get() != gen) return@launch
                mailboxBatchStatus = "分组刷新 ${finished + 1}/${queue.size}"
                if (mailboxRequests[id] == previous && id !in fetchingMailboxUuids) {
                    startMailboxRequest(id, folder, limit)?.join()
                }
                if (id in mailboxErrorByUuid) failed++
                finished++
            }
            mailboxBatchStatus = ""
            showMessage("分组刷新结束 · $finished 个邮箱，失败 $failed 个")
        }
    }

    private fun startMailboxRequest(
        entryUuid: String, folder: MailFolder, limit: Int, detail: MailMessage? = null
    ): Job? {
        if (!isUnlocked) return null
        val gen = sessionGeneration.get()
        val entry = mailboxEntries.firstOrNull { it.uuid == entryUuid } ?: return null
        val config = EntryExtensions.parseMailboxConfig(entry) ?: return null
        val proxyUrl = preferences.mailboxProxyUrl
        val cacheKey = activeMailboxCacheKey()
        val ticket = mailboxRequests.start(entryUuid)
        fun current() = sessionGeneration.get() == gen && mailboxRequests[entryUuid] == ticket
        fun matches(e: VaultEntry) = e.uuid == entryUuid && e.password == entry.password &&
            EntryExtensions.parseMailboxConfig(e) == config
        val previous = mailboxMessagesByUuid[entryUuid].orEmpty()
        val hasGraph = mailboxChannelByUuid[entryUuid] == "Microsoft Graph API"
        val cutoff = System.currentTimeMillis() - preferences.mailboxCacheDays * 86_400_000L
        val known = previous.filter { preferences.mailboxCacheDays == 0 || it.cachedAtEpochMillis > cutoff }
        val plan = MailReadPlan(summaries = detail == null,
            known = if (hasGraph) known else known.filter { it.id.startsWith("imap:") }, detail = detail)
        fetchingMailboxUuids = fetchingMailboxUuids + entryUuid
        fetchingMailboxUuid = entryUuid
        mailboxErrorByUuid = mailboxErrorByUuid - entryUuid
        return scope.launch {
            try {
                val fetched = withContext(Dispatchers.IO) {
                    mailboxFetcherFactory().fetchMessages(config, entry.password, folder, limit, proxyUrl, plan)
                }
                if (!current() || !isUnlocked || activeMailboxCacheKey() != cacheKey || mailboxEntries.none(::matches)) return@launch
                mailboxRoutes = mailboxRoutes + (entryUuid to fetched.route)
                val body = detail?.let { target -> fetched.messages.firstOrNull { it.key == target.key && it.bodyLoaded } }
                if (!fetched.success || (detail != null && body == null)) {
                    val msg = fetched.errorMessage ?: "无法读取正文，请刷新邮件列表"
                    mailboxErrorByUuid = mailboxErrorByUuid + (entryUuid to msg)
                    showMessage(msg)
                    return@launch
                }
                val now = System.currentTimeMillis()
                val merged = if (detail != null && body != null) {
                    previous.map { if (it.key == detail.key) body.copy(cachedAtEpochMillis = now) else it }
                } else {
                    mailboxRequests.merge(known, fetched.messages, folder, now)
                }
                mailboxMessagesByUuid = mailboxMessagesByUuid + (entryUuid to merged)
                mailboxChannelByUuid = mailboxChannelByUuid + (entryUuid to fetched.usedChannel)
                if (detail == null) mailboxLastFetchedAtByUuid = mailboxLastFetchedAtByUuid + (entryUuid to now)
                val snapshot = buildCurrentMailboxCacheSnapshot()
                val version = mailboxCacheStore.reserve(cacheKey)
                val saved = withContext(Dispatchers.IO) { mailboxCacheStore.saveLatest(cacheKey, version, snapshot) }
                if (!current() || !isUnlocked || activeMailboxCacheKey() != cacheKey) return@launch
                if (!saved) showMessage("邮件已读取，本机加密缓存写入失败")
                val rotated = fetched.updatedRefreshToken
                if (!rotated.isNullOrBlank() && rotated != config.refreshToken) {
                    // Compare the original credentials after reconciling disk changes under mutationMutex.
                    commitVaultTransformGuarded(successMessage = null) { vault ->
                        val target = vault.activeEntries().firstOrNull(::matches)
                        if (!current() || target == null) return@commitVaultTransformGuarded null to null
                        val stamp = System.currentTimeMillis()
                        val updated = target.copy(
                            customFields = target.customFields + (VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG to
                                EntryExtensions.encodeMailboxConfig(config.copy(refreshToken = rotated))),
                            lastModifiedEpochMillis = stamp
                        )
                        vault.copy(
                            entries = vault.entries.map { if (it.uuid == entryUuid) updated else it },
                            metadata = vault.metadata.copy(lastModifiedEpochMillis = stamp)
                        ) to null
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                if (current()) {
                    mailboxErrorByUuid = mailboxErrorByUuid + (entryUuid to "邮箱取件失败，请检查网络和账户配置")
                }
            } finally {
                if (current()) {
                    fetchingMailboxUuids = fetchingMailboxUuids - entryUuid
                    fetchingMailboxUuid = fetchingMailboxUuids.lastOrNull()
                }
            }
        }
    }

    /** 复制邮箱验证码，复用统一的敏感剪贴板定时清理通道。 */
    fun copyMailboxVerificationCode(code: String) {
        copySecret("邮箱验证码", code, isSensitive = true)
    }

    /** 密码库中使用该邮箱注册的非邮箱类活跃账号，供邮件详情一键跳转。 */
    fun linkedVaultEntriesForEmail(email: String): List<VaultEntry> {
        val vault = vaultData ?: return emptyList()
        return vault.activeEntries().filter { entry ->
            !entry.isMailboxAccount && entry.username.equals(email, ignoreCase = true)
        }
    }

    private fun refreshAuditAndSnapshots() {
        auditReport = vaultData?.let {
            SecurityAuditor.analyze(it, penalizeStalePasswords = preferences.penalizeStalePasswords)
        }
        snapshots = backupManager.listSnapshots()
    }

    private fun persistPreferences(newPrefs: AppPreferences): Boolean = synchronized(credentialCommitLock) {
        if (preferenceProblem != null || !prefsStore.save(newPrefs)) {
            showMessage("配置保存失败，已保留原设置。请检查本机密钥、磁盘空间与写入权限。")
            return false
        }
        preferences = newPrefs
        return true
    }
}
