package com.vaultkeep.core.audit

import com.vaultkeep.core.crypto.PasswordGenerator
import com.vaultkeep.core.mail.MailboxAuthType
import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.PasswordStrengthLevel
import com.vaultkeep.core.model.SecurityAuditReport
import com.vaultkeep.core.model.SecurityIssue
import com.vaultkeep.core.model.SecurityIssueType
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry

/**
 * 密码健康体检中心：检测弱密码、重复密码、空密码与长期未编辑/待核对条目。
 * 依据 NIST SP 800-63B-4，过期时间戳默认仅作为参考提示（F11），不参与 healthScore 扣分；
 * 用户可显式开启 [analyze] 的 `penalizeStalePasswords` 偏好，将「超 180 天未改密」纳入扣分。
 */
object SecurityAuditor {
    private const val STALE_THRESHOLD_MILLIS = 180L * 24 * 60 * 60 * 1000 // 180 天
    private const val DAY_MILLIS = 24L * 60 * 60 * 1000
    private const val STALE_PENALTY = 10

    private fun isMicrosoftOAuth2Mailbox(entry: VaultEntry): Boolean {
        if (!entry.isMailboxAccount) return false
        val config = EntryExtensions.parseMailboxConfig(entry) ?: return false
        return config.authType == MailboxAuthType.MICROSOFT_OAUTH2
    }

    /**
     * @param penalizeStalePasswords 默认 `false`：保持 v1.9.0 与 NIST SP 800-63B-4 行为（超期仅提示、不扣分）；
     *        置 `true` 时，触发 `OLD_PASSWORD` 的条目额外扣 [STALE_PENALTY] 分（单条下限 10 分），并在 detail 中标注策略来源。
     */
    fun analyze(
        vault: VaultData,
        nowEpochMillis: Long = System.currentTimeMillis(),
        penalizeStalePasswords: Boolean = false
    ): SecurityAuditReport {
        val active = vault.activeEntries()
        if (active.isEmpty()) {
            return SecurityAuditReport(
                totalActiveEntries = 0,
                healthScore = 100,
                weakCount = 0,
                reusedCount = 0,
                oldCount = 0,
                issues = emptyList()
            )
        }

        val issues = mutableListOf<SecurityIssue>()
        val passwordGroups = active.filter { it.password.isNotEmpty() }.groupBy { it.password }

        var weakCount = 0
        var reusedCount = 0
        var oldCount = 0
        var scoreSum = 0
        var scoredEntriesCount = 0

        for (entry in active) {
            // 纯 2FA 动态验证器条目（仅含 TOTP 密钥、未填登录密码）不计为空密码风险；
            // 微软 OAuth2 邮箱条目仅依赖 refresh_token 取件，登录密码可合法留空，同样不误报 EMPTY_PASSWORD。
            if (entry.password.isEmpty() && (entry.hasTotp || isMicrosoftOAuth2Mailbox(entry))) {
                continue
            }
            scoredEntriesCount++
            if (entry.password.isEmpty()) {
                weakCount++
                issues += SecurityIssue(
                    entryUuid = entry.uuid,
                    entryTitle = entry.title,
                    username = entry.username,
                    type = SecurityIssueType.EMPTY_PASSWORD,
                    detail = "该账号未设置密码"
                )
                continue
            }

            val strength = PasswordGenerator.evaluateStrength(entry.password)
            var entryScore = strength.level.scoreWeight

            if (strength.level == PasswordStrengthLevel.VERY_WEAK || strength.level == PasswordStrengthLevel.WEAK) {
                weakCount++
                issues += SecurityIssue(
                    entryUuid = entry.uuid,
                    entryTitle = entry.title,
                    username = entry.username,
                    type = SecurityIssueType.WEAK_PASSWORD,
                    detail = "强度：${strength.level.label}（${strength.entropyBits} bits）${
                        if (strength.hints.isNotEmpty()) " - ${strength.hints.first()}" else ""
                    }"
                )
            }

            val duplicates = passwordGroups[entry.password].orEmpty()
            if (duplicates.size > 1) {
                reusedCount++
                entryScore = (entryScore - 25).coerceAtLeast(10)
                val otherTitles = duplicates.filter { it.uuid != entry.uuid }.take(3).joinToString("、") { it.title }
                issues += SecurityIssue(
                    entryUuid = entry.uuid,
                    entryTitle = entry.title,
                    username = entry.username,
                    type = SecurityIssueType.REUSED_PASSWORD,
                    detail = "与「$otherTitles」等 ${duplicates.size} 个账号共用了同一密码"
                )
            }

            // 过期提示默认仅供参考，绝不扣减 healthScore（NIST SP 800-63B-4 / F11）；
            // 仅当用户显式开启 penalizeStalePasswords 偏好时，才按策略额外扣分。
            val passwordChangedAt = entry.passwordChangedAtEpochMillis
            if (passwordChangedAt != null) {
                val sinceChange = nowEpochMillis - passwordChangedAt
                if (sinceChange > STALE_THRESHOLD_MILLIS) {
                    oldCount++
                    val days = (sinceChange / DAY_MILLIS).toInt()
                    if (penalizeStalePasswords) {
                        entryScore = (entryScore - STALE_PENALTY).coerceAtLeast(10)
                    }
                    issues += SecurityIssue(
                        entryUuid = entry.uuid,
                        entryTitle = entry.title,
                        username = entry.username,
                        type = SecurityIssueType.OLD_PASSWORD,
                        detail = if (penalizeStalePasswords) {
                            "距上次确认改密已超过 ${days} 天（已开启超期扣分策略，已计入风险扣分）"
                        } else {
                            "距上次确认改密已超过 ${days} 天（可供参考，不计入默认风险扣分）"
                        }
                    )
                }
            } else {
                val sinceEdit = nowEpochMillis - entry.lastModifiedEpochMillis
                if (sinceEdit > STALE_THRESHOLD_MILLIS) {
                    oldCount++
                    val days = (sinceEdit / DAY_MILLIS).toInt()
                    if (penalizeStalePasswords) {
                        entryScore = (entryScore - STALE_PENALTY).coerceAtLeast(10)
                    }
                    issues += SecurityIssue(
                        entryUuid = entry.uuid,
                        entryTitle = entry.title,
                        username = entry.username,
                        type = SecurityIssueType.OLD_PASSWORD,
                        detail = if (penalizeStalePasswords) {
                            "条目超过 ${days} 天未编辑，上次改密时间未知（已开启超期扣分策略，已计入风险扣分）"
                        } else {
                            "条目超过 ${days} 天未编辑（上次改密时间未知，不计入默认风险扣分）"
                        }
                    )
                }
            }

            scoreSum += entryScore
        }

        val healthScore = if (scoredEntriesCount == 0) {
            100
        } else {
            (scoreSum.toDouble() / scoredEntriesCount).toInt().coerceIn(0, 100)
        }
        return SecurityAuditReport(
            totalActiveEntries = active.size,
            healthScore = healthScore,
            weakCount = weakCount,
            reusedCount = reusedCount,
            oldCount = oldCount,
            issues = issues.sortedBy { it.type.ordinal }
        )
    }
}
