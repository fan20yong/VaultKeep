package com.vaultkeep.app.state

import com.vaultkeep.core.model.SyncConfig
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.sync.VaultSyncStatusResponse

internal class SyncDiagnostics(
    private val cfg: SyncConfig,
    private val fileName: String,
    private val unlocked: Boolean,
    private val vaultSyncStatus: VaultSyncStatusResponse?,
    private val privateDeviceRevoked: Boolean,
    private val conflictCount: Int,
    private val pendingUploads: Int,
    private val restorePending: Boolean,
    private val confirmedVersion: Long?
) {
    fun report(): SyncDiagnosticReport {
        val devices = vaultSyncStatus?.devices.orEmpty()
        val hasDeviceReceipts = devices.any { !it.isRevoked && (it.ackedVersion > 0L || it.ackedEtag.isNotBlank()) }
        val serverLatestVersion = vaultSyncStatus?.let { st -> st.currentVersion.takeIf { it > 0L } }
        val targetSummary = describeSyncTarget(cfg)

        fun build(
            primaryReason: String,
            detail: String,
            actionHint: String,
            blocked: Boolean
        ): SyncDiagnosticReport = SyncDiagnosticReport(
            primaryReason = primaryReason,
            detail = detail,
            actionHint = actionHint,
            targetSummary = targetSummary,
            isBlocked = blocked,
            pendingUploadCount = pendingUploads,
            pendingConflictCount = conflictCount,
            awaitingRestoreApproval = restorePending,
            currentConfirmedVersion = confirmedVersion,
            serverLatestVersion = serverLatestVersion,
            hasDeviceReceipts = hasDeviceReceipts
        )

        if (!unlocked) {
            return build(
                primaryReason = "密码库尚未解锁",
                detail = "解锁前不会进行任何自动同步，本地草稿与密文均保持原状",
                actionHint = "请输入主密码解锁后再查看同步状态",
                blocked = true
            )
        }
        if (cfg.mode == SyncMode.LOCAL_ONLY) {
            return build(
                primaryReason = "当前为纯本地离线模式",
                detail = "密码库仅保存在本机加密文件，不会与任何远端交换密文",
                actionHint = "如需多设备同步，请前往「设置」切换同步模式",
                blocked = true
            )
        }
        if (!cfg.syncEnabled) {
            return build(
                primaryReason = "同步总开关已关闭",
                detail = "所有自动上传、自动拉取与实时推送均已停用",
                actionHint = "请在「设置 → 多设备同步」打开同步总开关",
                blocked = true
            )
        }
        if (cfg.mode == SyncMode.PRIVATE_SYNC_V1 && privateDeviceRevoked) {
            return build(
                primaryReason = "本机设备授权已被吊销",
                detail = "服务器已撤销本机访问令牌，实时连接与同步均被安全切断",
                actionHint = "请使用新的一次性配对码重新授权本机",
                blocked = true
            )
        }
        if (cfg.mode == SyncMode.PRIVATE_SYNC_V1 && cfg.privateSyncAccessToken.isBlank()) {
            return build(
                primaryReason = "尚未完成私人同步服设备配对",
                detail = "当前缺少本机独立访问令牌，无法安全访问远端密码库",
                actionHint = "请前往「设置」粘贴一次性配对码或扫码完成授权",
                blocked = true
            )
        }
        if (restorePending) {
            return build(
                primaryReason = "快照恢复待人工确认，自动同步已暂停",
                detail = "恢复快照后必须人工核对内容，避免自动上传把旧状态覆盖远端",
                actionHint = "请核对当前密码库内容无误后，手动点击「立即同步」确认覆盖或合并远端",
                blocked = true
            )
        }
        if (conflictCount > 0) {
            return build(
                primaryReason = "存在 ${conflictCount} 条多端编辑冲突待处理",
                detail = "冲突条目已加密留档，未裁决前不会继续盲目覆盖任一端",
                actionHint = "请前往「冲突中心」逐条确认保留版本",
                blocked = true
            )
        }
        if (pendingUploads > 0 && !cfg.autoSyncOnSave) {
            return build(
                primaryReason = "有 $pendingUploads 条本地修改待手动上传",
                detail = "本地密文已保存，但远端尚未收到这些修改",
                actionHint = "当前关闭了保存后自动上传，请点击「立即同步」推送到远端",
                blocked = false
            )
        }
        if (pendingUploads > 0) {
            return build(
                primaryReason = "有 $pendingUploads 条本地修改待上传",
                detail = "本地密文已保存，正在等待防抖窗口结束后自动上传",
                actionHint = "保存后将自动防抖上传，也可点击「立即同步」立刻推送",
                blocked = false
            )
        }
        return build(
            primaryReason = "同步配置正常",
            detail = if (hasDeviceReceipts) {
                val updatedAt = vaultSyncStatus?.updatedAt?.takeIf { it > 0L }
                if (updatedAt != null) {
                    val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
                        .withZone(java.time.ZoneId.systemDefault())
                    "已拉取到设备回执，服务器最新同步时间 ${fmt.format(java.time.Instant.ofEpochMilli(updatedAt))}"
                } else {
                    "已拉取到设备回执，服务器同步状态正常"
                }
            } else {
                "尚未拉取到其他设备回执（不代表他端已收到，可手动刷新或同步）"
            },
            actionHint = "可随时点击「立即同步」手动校对远端",
            blocked = false
        )
    }

    private fun describeSyncTarget(cfg: SyncConfig): String = when (cfg.mode) {
        SyncMode.LOCAL_ONLY -> "纯本地（${fileName}）"
        SyncMode.PRIVATE_SYNC_V1 -> {
            val name = cfg.privateSyncServerName.trim()
            val url = maskSyncTargetUrl(cfg.privateSyncUrl)
            when {
                name.isNotEmpty() && url.isNotEmpty() -> "私人同步服「$name」（$url）"
                name.isNotEmpty() -> "私人同步服「$name」"
                url.isNotEmpty() -> "私人同步服（$url）"
                else -> "私人同步服（尚未配置地址）"
            }
        }
        SyncMode.LOCAL_FOLDER ->
            if (cfg.localFolderPath.isBlank()) "本机同步文件夹（尚未选择目录）"
            else "本机同步文件夹：${cfg.localFolderPath}"
        SyncMode.WEBDAV, SyncMode.SELF_HOSTED_SERVER ->
            if (cfg.webDavUrl.isBlank()) "${cfg.mode.displayName}（尚未填写 URL）"
            else "${cfg.mode.displayName}：${maskSyncTargetUrl(cfg.webDavUrl)}"
        SyncMode.LAN_DIRECT ->
            if (cfg.lanPeerHost.isBlank()) "局域网直连（尚未配对对端）"
            else "局域网直连：${cfg.lanPeerHost}:${cfg.lanPeerPort}"
    }

    /**
     * 同步目标脱敏：去除查询串/锚点，并隐藏 URL 中的账号信息，避免把凭据写进诊断文案。
     */
    private fun maskSyncTargetUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        val scheme = trimmed.substringBefore("://", "")
        val rest = if (scheme.isNotEmpty()) trimmed.substringAfter("://") else trimmed
        val sanitized = rest.substringBefore('?').substringBefore('#')
        val atIndex = sanitized.indexOf('@')
        val cleaned = if (atIndex >= 0) "***@" + sanitized.substring(atIndex + 1) else sanitized
        return if (scheme.isNotEmpty()) "$scheme://$cleaned" else cleaned
    }
}
