package com.vaultkeep.app.autofill

import android.app.PendingIntent
import android.app.assist.AssistStructure
import android.content.Intent
import android.os.Build
import android.os.CancellationSignal
import android.service.autofill.AutofillService
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.Presentations
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import android.text.InputType
import android.view.View
import android.view.autofill.AutofillId
import android.widget.RemoteViews
import com.vaultkeep.app.platform.InMemorySessionVault
import com.vaultkeep.app.security.BiometricKeystoreManager
import com.vaultkeep.core.autofill.SiteRuleEngine
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android 系统级自动填充与自动保存服务（v1.6 支持锁屏/被杀后台原地指纹解锁）：
 * 1. 已解锁态：直接按精确站点/应用包名返回匹配凭据与 SaveInfo；
 * 2. 锁定态或被系统杀后台冷启动时：
 *    - 在登录框直接弹出「🔐 点击指纹解锁 VaultKeep 并自动填充/保存」（零敏感数据泄露），点击后原地唤起指纹弹窗，无需先手动切回 App；
 *    - 用户跳过填充直接输入新密码提交时，在 Android 9+（API 28+）通过 SaveCallback.onSuccess(IntentSender) 原地唤起指纹解锁并加密保存，
 *      且待保存密码仅存于进程内存一次性随机令牌，绝不写入 Intent Extras。
 */
class VaultAutofillService : AutofillService() {

    companion object {
        private val pendingRequestSeq = AtomicInteger(1000)
    }

    private data class ParsedForm(
        val webDomain: String?,
        val packageName: String?,
        val usernameIds: MutableList<AutofillId> = mutableListOf(),
        val passwordIds: MutableList<AutofillId> = mutableListOf(),
        val usernameValues: MutableList<String> = mutableListOf(),
        val passwordValues: MutableList<String> = mutableListOf()
    )

    override fun onFillRequest(
        request: FillRequest,
        cancellationSignal: CancellationSignal,
        callback: FillCallback
    ) {
        val structure = request.fillContexts.lastOrNull()?.structure
        if (structure == null) {
            callback.onSuccess(null)
            return
        }

        val parsed = parseStructure(structure)
        if (parsed.usernameIds.isEmpty() && parsed.passwordIds.isEmpty()) {
            callback.onSuccess(null)
            return
        }

        // 1. 已解锁态：直接返回匹配条目与 SaveInfo
        if (InMemorySessionVault.isUnlocked()) {
            val (fillResponse, _) = AutofillResponseHelper.buildUnlockedFillResponse(
                context = this,
                webDomain = parsed.webDomain,
                packageName = parsed.packageName,
                usernameIds = parsed.usernameIds,
                passwordIds = parsed.passwordIds
            )
            callback.onSuccess(fillResponse)
            return
        }

        // 2. 锁定态或被杀后台冷启动：不暴露任何密库条目，改为返回系统原生「点击指纹解锁 VaultKeep 并自动填充/保存」认证入口
        // 严格尊重用户「禁止此站点/应用自动填充」规则：即使处于锁定态也直接静默放行，不弹出解锁提示
        val targetUrl = parsed.webDomain?.let { "https://$it" }.orEmpty()
        val effectivePackage = if (parsed.webDomain.isNullOrBlank()) parsed.packageName else null
        val siteRules = AutofillResponseHelper.loadSiteRules(this)
        val siteRule = SiteRuleEngine.findRuleFor(targetUrl, effectivePackage, siteRules)
        if (siteRule?.disableAutofill == true) {
            callback.onSuccess(null)
            return
        }

        val hint = AutofillResponseHelper.resolveActiveVaultHint(this)
        if (hint == null) {
            callback.onSuccess(null)
            return
        }

        val allIds = (parsed.usernameIds + parsed.passwordIds).distinct().toTypedArray()
        if (allIds.isEmpty()) {
            callback.onSuccess(null)
            return
        }

        val canBiometric = BiometricKeystoreManager.isBiometricAvailable(this) &&
            BiometricKeystoreManager.hasEnrolledKey(this, hint.vaultFile.absolutePath)
        val promptLabel = if (canBiometric) {
            "🔐 点击指纹解锁 VaultKeep 并自动填充/保存"
        } else {
            "🔓 点击解锁 VaultKeep 并自动填充/保存"
        }

        val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, promptLabel)
        }

        val authIntent = Intent(this, AutofillAuthActivity::class.java).apply {
            putExtra(AutofillAuthActivity.EXTRA_MODE, AutofillAuthActivity.MODE_FILL)
            putExtra(AutofillAuthActivity.EXTRA_WEB_DOMAIN, parsed.webDomain)
            putExtra(AutofillAuthActivity.EXTRA_PACKAGE_NAME, parsed.packageName)
            putParcelableArrayListExtra(AutofillAuthActivity.EXTRA_USERNAME_IDS, ArrayList(parsed.usernameIds))
            putParcelableArrayListExtra(AutofillAuthActivity.EXTRA_PASSWORD_IDS, ArrayList(parsed.passwordIds))
        }

        val piFlags = PendingIntent.FLAG_CANCEL_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pendingIntent = PendingIntent.getActivity(
            this,
            pendingRequestSeq.incrementAndGet(),
            authIntent,
            piFlags
        )

        val responseBuilder = FillResponse.Builder()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val presentations = Presentations.Builder()
                .setMenuPresentation(presentation)
                .build()
            responseBuilder.setAuthentication(allIds, pendingIntent.intentSender, presentations)
        } else {
            @Suppress("DEPRECATION")
            responseBuilder.setAuthentication(allIds, pendingIntent.intentSender, presentation)
        }

        // 同时注册 SaveInfo：即使锁屏时用户跳过填充直接输入新账号密码登录，系统也能在提交后唤起原地指纹解锁保存
        AutofillResponseHelper.buildSaveInfo(parsed.usernameIds, parsed.passwordIds)?.let { saveInfo ->
            responseBuilder.setSaveInfo(saveInfo)
        }

        callback.onSuccess(responseBuilder.build())
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        val structure = request.fillContexts.lastOrNull()?.structure
        if (structure == null) {
            callback.onSuccess()
            return
        }

        val parsed = parseStructure(structure)
        val password = parsed.passwordValues.firstOrNull { it.isNotBlank() }
        val username = parsed.usernameValues.firstOrNull { it.isNotBlank() }.orEmpty()

        if (password.isNullOrBlank()) {
            callback.onSuccess()
            return
        }

        val domain = parsed.webDomain?.trim()?.takeIf { it.isNotBlank() }
        val appPkg = parsed.packageName?.trim()?.takeIf { it.isNotBlank() && it != packageName }
        val url = when {
            domain != null -> "https://$domain"
            appPkg != null -> "androidapp://$appPkg"
            else -> ""
        }
        val title = domain?.removePrefix("www.") ?: appPkg?.substringAfterLast('.') ?: "Android 自动保存"
        val payload = InMemorySessionVault.AutoSavePayload(
            title = title,
            url = url,
            androidPackage = appPkg,
            username = username,
            password = password
        )

        // 1. 已解锁态：直接静默加密落盘
        if (InMemorySessionVault.isUnlocked()) {
            val saved = InMemorySessionVault.submitAutoSave(payload)
            if (saved) {
                callback.onSuccess()
            } else {
                callback.onFailure("写入 VaultKeep 密码库失败，请手动检查是否已解锁")
            }
            return
        }

        // 2. 锁定态或被杀后台冷启动：通过进程内存一次性令牌 + API 28+ SaveCallback.onSuccess(IntentSender) 原地指纹解锁并保存
        val hint = AutofillResponseHelper.resolveActiveVaultHint(this)
        if (hint == null) {
            callback.onFailure("尚未创建 VaultKeep 密码库，请先打开 App 创建或导入")
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val nonce = PendingAutofillSaveStore.put(
                payload = payload,
                targetVaultFile = hint.vaultFile,
                targetKeyFile = hint.keyFile
            )
            val saveAuthIntent = Intent(this, AutofillAuthActivity::class.java).apply {
                putExtra(AutofillAuthActivity.EXTRA_MODE, AutofillAuthActivity.MODE_SAVE)
                putExtra(AutofillAuthActivity.EXTRA_SAVE_NONCE, nonce)
                putExtra(AutofillAuthActivity.EXTRA_TARGET_LABEL, title)
            }
            val piFlags = PendingIntent.FLAG_CANCEL_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_IMMUTABLE else 0
            val pendingIntent = PendingIntent.getActivity(
                this,
                pendingRequestSeq.incrementAndGet(),
                saveAuthIntent,
                piFlags
            )
            callback.onSuccess(pendingIntent.intentSender)
        } else {
            callback.onFailure("请先点击登录框中的「解锁 VaultKeep」后再自动保存密码")
        }
    }

    private fun parseStructure(structure: AssistStructure): ParsedForm {
        val pkgName = structure.activityComponent?.packageName
        val userIds = mutableListOf<AutofillId>()
        val passIds = mutableListOf<AutofillId>()
        val userVals = mutableListOf<String>()
        val passVals = mutableListOf<String>()
        // webDomain 与「真正承载账号/密码的节点」的祖先链绑定，而不是盲取整棵树里第一个出现的 webDomain
        var passwordNodeDomain: String? = null
        var usernameNodeDomain: String? = null
        var fallbackDomain: String? = null

        fun traverse(node: AssistStructure.ViewNode, inheritedDomain: String?) {
            val nodeDomain = node.webDomain?.takeIf { it.isNotBlank() } ?: inheritedDomain
            if (fallbackDomain == null && !nodeDomain.isNullOrBlank()) {
                fallbackDomain = nodeDomain
            }

            val autofillId = node.autofillId
            if (autofillId != null && node.autofillType == View.AUTOFILL_TYPE_TEXT) {
                val hints = node.autofillHints?.map { it.lowercase() }.orEmpty()
                val idEntry = node.idEntry?.lowercase().orEmpty()
                val hintText = node.hint?.lowercase().orEmpty()
                val inputVariation = node.inputType and InputType.TYPE_MASK_VARIATION
                val currentText = node.autofillValue?.takeIf { it.isText }?.textValue?.toString()
                    ?: node.text?.toString()

                val isPassword = hints.any { it.contains("password") } ||
                    inputVariation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    inputVariation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                    inputVariation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    idEntry.contains("pass") ||
                    hintText.contains("密码") ||
                    hintText.contains("password")

                // 注册/改密/确认密码框必须排除在登录自动填充之外，绝不把旧登录密码填进新密码框
                val isNewOrConfirmPassword = isPassword && isNewOrConfirmPasswordField(node, hints, idEntry, hintText)

                val isUsername = !isPassword && (
                    hints.any { it.contains("username") || it.contains("email") || it.contains("phone") } ||
                        inputVariation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                        inputVariation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                        idEntry.contains("user") ||
                        idEntry.contains("email") ||
                        idEntry.contains("account") ||
                        idEntry.contains("login") ||
                        hintText.contains("账号") ||
                        hintText.contains("用户名") ||
                        hintText.contains("邮箱") ||
                        hintText.contains("手机")
                    )

                if (isNewOrConfirmPassword) {
                    // 新密码/确认密码框：既不填充也不作为保存来源，避免污染既有登录凭据
                } else if (isPassword) {
                    passIds += autofillId
                    if (!currentText.isNullOrBlank()) passVals += currentText
                    if (passwordNodeDomain == null && !nodeDomain.isNullOrBlank()) passwordNodeDomain = nodeDomain
                } else if (isUsername) {
                    userIds += autofillId
                    if (!currentText.isNullOrBlank()) userVals += currentText
                    if (usernameNodeDomain == null && !nodeDomain.isNullOrBlank()) usernameNodeDomain = nodeDomain
                }
            }

            for (i in 0 until node.childCount) {
                traverse(node.getChildAt(i), nodeDomain)
            }
        }

        for (i in 0 until structure.windowNodeCount) {
            traverse(structure.getWindowNodeAt(i).rootViewNode, null)
        }

        return ParsedForm(
            webDomain = passwordNodeDomain ?: usernameNodeDomain ?: fallbackDomain,
            packageName = pkgName,
            usernameIds = userIds,
            passwordIds = passIds,
            usernameValues = userVals,
            passwordValues = passVals
        )
    }

    /**
     * 判断是否为「新密码 / 确认密码 / 重复密码」类字段：
     * 覆盖 autofillHints（newPassword / new-password）、idEntry/hint/text（new_password、confirmpassword、
     * repeat_password、新密码、确认密码、重复密码等）以及 WebView 的 htmlInfo 属性。
     */
    private fun isNewOrConfirmPasswordField(
        node: AssistStructure.ViewNode,
        hints: List<String>,
        idEntry: String,
        hintText: String
    ): Boolean {
        fun matchesToken(raw: String): Boolean {
            val s = raw.lowercase()
                .replace('-', '_')
                .replace(' ', '_')
            return s.contains("new_password") || s.contains("newpassword") ||
                s.contains("confirm_password") || s.contains("confirmpassword") ||
                s.contains("repeat_password") || s.contains("repeatpassword") ||
                s.contains("password_confirm") || s.contains("passwordconfirm") ||
                s.contains("password_repeat") || s.contains("passwordrepeat") ||
                s.contains("新密码") || s.contains("确认密码") || s.contains("重复密码") ||
                s.contains("再次输入密码") || s.contains("重新输入密码")
        }

        if (hints.any { matchesToken(it) }) return true
        if (matchesToken(idEntry) || matchesToken(hintText)) return true
        val contentDesc = node.contentDescription?.toString().orEmpty()
        if (contentDesc.isNotBlank() && matchesToken(contentDesc)) return true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attributes = node.htmlInfo?.attributes.orEmpty()
            if (attributes.any { pair -> !pair.second.isNullOrBlank() && matchesToken(pair.second) }) return true
        }
        return false
    }
}
