package com.vaultkeep.app.autofill

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.vaultkeep.app.platform.InMemorySessionVault
import com.vaultkeep.app.security.BiometricKeystoreManager
import com.vaultkeep.app.theme.ThemePreference
import com.vaultkeep.app.theme.VaultKeepTheme
import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.sync.SyncCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Android 锁屏 / 冷启动原地指纹解锁弹窗（透明浮层覆盖在浏览器或 App 登录框之上，无需手动切回 VaultKeep 主界面）：
 * - MODE_FILL：指纹或主密码解锁后直接返回匹配凭据 + SaveInfo 供系统立即填充；
 * - MODE_SAVE：通过内存一次性令牌安全取出待保存账号密码（Intent 零明文），解锁后原子写入 KDBX 4.1 并触发同步。
 */
class AutofillAuthActivity : FragmentActivity() {

    companion object {
        const val EXTRA_MODE = "vk_autofill_mode"
        const val MODE_FILL = "fill"
        const val MODE_SAVE = "save"

        const val EXTRA_WEB_DOMAIN = "vk_web_domain"
        const val EXTRA_PACKAGE_NAME = "vk_package_name"
        const val EXTRA_USERNAME_IDS = "vk_username_ids"
        const val EXTRA_PASSWORD_IDS = "vk_password_ids"
        const val EXTRA_SAVE_NONCE = "vk_save_nonce"
        const val EXTRA_TARGET_LABEL = "vk_target_label"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var biometricManager: BiometricKeystoreManager

    private var mode: String = MODE_FILL
    private var saveNonce: String? = null
    private var vaultHint: ActiveVaultHint? = null
    private var webDomain: String? = null
    private var targetPackageName: String? = null
    private var usernameIds: List<AutofillId> = emptyList()
    private var passwordIds: List<AutofillId> = emptyList()
    private var targetLabel: String = ""

    private var isBusy by mutableStateOf(false)
    private var statusMessage by mutableStateOf<String?>(null)
    private var errorMessage by mutableStateOf<String?>(null)
    private var biometricReady by mutableStateOf(false)
    private var finishedNormally = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 严格禁止截屏/录屏及最近任务缩略图泄露
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )

        biometricManager = BiometricKeystoreManager(this)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_FILL
        saveNonce = intent.getStringExtra(EXTRA_SAVE_NONCE)
        webDomain = intent.getStringExtra(EXTRA_WEB_DOMAIN)
        targetPackageName = intent.getStringExtra(EXTRA_PACKAGE_NAME)
        targetLabel = intent.getStringExtra(EXTRA_TARGET_LABEL)
            ?: webDomain?.removePrefix("www.")
            ?: targetPackageName?.substringAfterLast('.')
            ?: "当前登录框"
        usernameIds = readAutofillIds(EXTRA_USERNAME_IDS)
        passwordIds = readAutofillIds(EXTRA_PASSWORD_IDS)

        val hint = AutofillResponseHelper.resolveActiveVaultHint(this)
        if (hint == null) {
            Toast.makeText(this, "未找到 VaultKeep 密码库，请先打开 App 创建或导入", Toast.LENGTH_LONG).show()
            cancelAndFinish()
            return
        }
        vaultHint = hint
        if (hint.missingKeyFileName != null) {
            Toast.makeText(this, "已绑定的密钥文件（${hint.missingKeyFileName}）已丢失，请先打开 VaultKeep 重新绑定", Toast.LENGTH_LONG).show()
            cancelAndFinish()
            return
        }
        biometricReady = biometricManager.isBiometricAvailable() && biometricManager.hasEnrolledKey(hint.vaultFile.absolutePath)

        setContent {
            VaultKeepTheme(preference = ThemePreference.SYSTEM) {
                var masterPassword by remember { mutableStateOf("") }
                var showPassword by remember { mutableStateOf(false) }

                // 若已开启指纹快速解锁，弹出页面瞬间自动唤起系统生物识别验证，真正实现「点一下 + 按指纹」一步到位
                LaunchedEffect(biometricReady) {
                    if (biometricReady) {
                        triggerBiometricUnlock()
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f))
                        .padding(20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = MaterialTheme.colorScheme.surface,
                        tonalElevation = 6.dp,
                        modifier = Modifier.widthIn(min = 290.dp, max = 440.dp).fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = if (biometricReady) Icons.Default.Fingerprint else Icons.Default.Lock,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(28.dp)
                                )
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = if (mode == MODE_SAVE) "解锁 VaultKeep 并加密保存" else "解锁 VaultKeep 并自动填充",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "目标站点/应用：$targetLabel · 库：${hint.vaultFile.name}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            if (hint.keyFile != null) {
                                Text(
                                    text = "已自动加载绑定密钥文件：${hint.keyFile.name}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }

                            if (isBusy) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier.padding(vertical = 8.dp)
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                                    Text(statusMessage ?: "正在通过 Argon2id 解密密码库...", style = MaterialTheme.typography.bodyMedium)
                                }
                            } else {
                                if (biometricReady) {
                                    Button(
                                        onClick = { triggerBiometricUnlock() },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Icon(Icons.Default.Fingerprint, contentDescription = null)
                                        Spacer(Modifier.width(8.dp))
                                        Text(if (mode == MODE_SAVE) "验证指纹并保存密码" else "验证指纹并自动填充")
                                    }
                                }

                                OutlinedTextField(
                                    value = masterPassword,
                                    onValueChange = {
                                        masterPassword = it
                                        errorMessage = null
                                    },
                                    label = { Text(if (biometricReady) "或输入主密码解锁" else "输入 VaultKeep 主密码") },
                                    singleLine = true,
                                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        IconButton(onClick = { showPassword = !showPassword }) {
                                            Icon(
                                                imageVector = if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                                contentDescription = "切换密码可见性"
                                            )
                                        }
                                    },
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = {
                                        if (masterPassword.isNotEmpty()) unlockWithMasterPassword(masterPassword)
                                    }),
                                    modifier = Modifier.fillMaxWidth()
                                )

                                errorMessage?.let { err ->
                                    Text(
                                        text = err,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    TextButton(onClick = { cancelAndFinish() }) {
                                        Text("取消")
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    OutlinedButton(
                                        enabled = masterPassword.isNotEmpty(),
                                        onClick = { unlockWithMasterPassword(masterPassword) }
                                    ) {
                                        Text(if (mode == MODE_SAVE) "解锁并保存" else "解锁并填充")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun triggerBiometricUnlock() {
        val hint = vaultHint ?: return
        errorMessage = null
        biometricManager.authenticate(
            vaultPath = hint.vaultFile.absolutePath,
            onSuccess = { recoveredPassword ->
                unlockWithMasterPassword(recoveredPassword)
            },
            onError = { err ->
                // 用户点「改用主密码」或取消指纹时留在当前浮层，可直接输入主密码，无需退出重试
                errorMessage = err
            }
        )
    }

    private fun unlockWithMasterPassword(masterPassword: String) {
        val hint = vaultHint ?: return
        if (isBusy) return
        isBusy = true
        errorMessage = null
        statusMessage = if (mode == MODE_SAVE) "正在解密并写入密码库..." else "正在通过 Argon2id 解密并匹配账号..."

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val keyBytes = hint.keyFile?.let { kf ->
                        require(kf.exists() && kf.length() > 0L) { "绑定的密钥文件不存在或为空（0 字节）" }
                        kf.readBytes()
                    }
                    val creds = VaultCredentials(
                        masterPassword = masterPassword,
                        keyFileBytes = keyBytes,
                        keyFileName = hint.keyFile?.name
                    )
                    val repo = KdbxVaultRepository()
                    val dataDir = AutofillResponseHelper.appDataDir(this@AutofillAuthActivity)
                    val backupDir = if (hint.profileId == "vp_default") File(dataDir, "backups") else File(dataDir, "backups/${hint.profileId}")
                    val backupMgr = RollingBackupManager(backupDir, maxSnapshots = 20)

                    val (finalVault, finalSha, toastMsg, fillResponse) = if (mode == MODE_SAVE) {
                        val nonce = saveNonce?.takeIf { it.isNotBlank() }
                            ?: throw IllegalStateException("待保存请求已过期、已处理或目标密码库已切换，请重新提交登录表单")
                        // 1) 只读 peek：确认请求仍在有效期内且目标库/密钥未被切换，绝不提前销毁令牌（输错主密码可重试）
                        PendingAutofillSaveStore.peek(
                            nonce = nonce,
                            expectedVaultFile = hint.vaultFile,
                            expectedKeyFile = hint.keyFile
                        ) ?: throw IllegalStateException("待保存请求已过期、已处理或目标密码库已切换，请重新提交登录表单")

                        // 2) 在文件锁内先只读解密校验主密码（密码错误直接抛出、令牌保持 PENDING 可重试），
                        //    验密通过后原子抢占 PENDING -> COMMITTING 并复用已解密模型一次性落盘，避免双倍 Argon2 开销
                        val lock = SyncCoordinator.lockForFile(hint.vaultFile)
                        val saveOutcome = synchronized(lock) {
                            val verifiedVault = repo.loadFromFile(hint.vaultFile, creds)
                            val claimed = PendingAutofillSaveStore.claimForCommit(
                                nonce = nonce,
                                vaultFilePath = hint.vaultFile.absolutePath,
                                keyFilePath = hint.keyFile?.absolutePath
                            ) ?: return@synchronized null
                            try {
                                val outcome = AutofillVaultSaver.upsertAndPersistLocked(
                                    context = applicationContext,
                                    hint = hint,
                                    credentials = creds,
                                    payload = claimed.payload,
                                    preloadedVault = verifiedVault
                                )
                                PendingAutofillSaveStore.finalizeCommit(nonce, claimed.claimToken)
                                outcome
                            } catch (err: Throwable) {
                                PendingAutofillSaveStore.releaseClaim(nonce, claimed.claimToken)
                                throw err
                            }
                        } ?: throw IllegalStateException("该保存请求已处理或已过期，请重新提交登录表单")

                        val updated = saveOutcome.updatedVault
                            ?: throw IllegalStateException("写入 KDBX 密码库失败")
                        val sha = saveOutcome.diskSha256 ?: backupMgr.sha256Hex(hint.vaultFile.readBytes())
                        Quad(updated, sha, saveOutcome.actionLabel, null)
                    } else {
                        val (loaded, diskSha) = synchronized(SyncCoordinator.lockForFile(hint.vaultFile)) {
                            val rawBytes = hint.vaultFile.readBytes()
                            repo.decodeBytes(rawBytes, creds) to backupMgr.sha256Hex(rawBytes)
                        }
                        InMemorySessionVault.update(loaded)
                        val (fillResp, matchCount) = AutofillResponseHelper.buildUnlockedFillResponse(
                            context = this@AutofillAuthActivity,
                            webDomain = webDomain,
                            packageName = targetPackageName,
                            usernameIds = usernameIds,
                            passwordIds = passwordIds
                        )
                        val msg = if (matchCount == 0) {
                            "VaultKeep 已解锁（此站点暂无保存记录，提交登录后可自动保存）"
                        } else {
                            null
                        }
                        Quad(loaded, diskSha, msg, fillResp)
                    }

                    // 统一激活内存会话：若主界面控制器在线则直接以最新 finalVault 无缝接管，避免解锁与保存竞态；
                    // 若为被杀后台冷启动则挂载自带空闲自动锁定的兜底保存处理器
                    InMemorySessionVault.update(finalVault)
                    val adoptedByMainController = InMemorySessionVault.notifyExternalUnlock(
                        InMemorySessionVault.ExternalUnlockEvent(
                            vaultFilePath = hint.vaultFile.absolutePath,
                            vault = finalVault,
                            credentials = creds,
                            diskSha256 = finalSha
                        )
                    )
                    if (!adoptedByMainController) {
                        val appCtx = applicationContext
                        InMemorySessionVault.setAutoSaveHandler { payload ->
                            runCatching {
                                InMemorySessionVault.scheduleColdSessionAutoLock(hint.autoLockSeconds)
                                AutofillVaultSaver.upsertAndPersistLocked(appCtx, hint, creds, payload).saved
                            }.getOrDefault(false)
                        }
                        InMemorySessionVault.scheduleColdSessionAutoLock(hint.autoLockSeconds)
                    }

                    toastMsg to fillResponse
                }
            }

            isBusy = false
            result.onSuccess { (toastMsg, fillResponse) ->
                finishedNormally = true
                if (!toastMsg.isNullOrBlank()) {
                    Toast.makeText(this@AutofillAuthActivity, toastMsg, Toast.LENGTH_SHORT).show()
                }
                if (mode == MODE_FILL) {
                    val replyIntent = Intent().apply {
                        if (fillResponse != null) {
                            putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, fillResponse)
                        }
                    }
                    setResult(Activity.RESULT_OK, replyIntent)
                } else {
                    setResult(Activity.RESULT_OK)
                }
                finish()
            }.onFailure { err ->
                errorMessage = "解锁或写入失败：${err.message ?: "请检查主密码或密钥文件"}"
            }
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun cancelAndFinish() {
        PendingAutofillSaveStore.discard(saveNonce)
        setResult(Activity.RESULT_CANCELED)
        finish()
    }

    override fun onDestroy() {
        if (!finishedNormally && !isChangingConfigurations) {
            PendingAutofillSaveStore.discard(saveNonce)
        }
        scope.cancel()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun readAutofillIds(extraKey: String): List<AutofillId> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(extraKey, AutofillId::class.java).orEmpty()
        } else {
            intent.getParcelableArrayListExtra<AutofillId>(extraKey).orEmpty()
        }
    }
}
