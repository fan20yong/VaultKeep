package com.vaultkeep.core.autofill

import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import kotlinx.serialization.Serializable
import java.net.URI

private const val ANDROID_SCHEME_PREFIX = "androidapp://"
private const val DEFAULT_HTTPS_PORT = 443
private const val DEFAULT_HTTP_PORT = 80

/**
 * 网站规则（按规范化站点键持久化，Android 包名使用 `androidapp://包名` 形式）：
 * - [neverPromptSave]：提交表单后不提示保存新账号；
 * - [manualFillOnly]：不自动弹出填充面板，仅允许用户手动选择；
 * - [disableAutofill]：彻底禁止该站点/应用的自动填充（匹配结果直接为空）；
 * - [preferredEntryUuid]：多账号场景下置顶的默认账号；
 * - [linkedDomains]：与本站点互相可见的关联域名（如 `github.com` ↔ `gist.github.com`）。
 */
@Serializable
data class SiteRule(
    val siteKey: String,
    val neverPromptSave: Boolean = false,
    val manualFillOnly: Boolean = false,
    val disableAutofill: Boolean = false,
    val preferredEntryUuid: String = "",
    val linkedDomains: List<String> = emptyList(),
    val updatedAtEpochMillis: Long = System.currentTimeMillis()
)

/** 单项自动填充诊断结果：`passed = false` 表示该项阻碍了自动填充或被安全防线拦截。 */
@Serializable
data class AutofillDiagnosticCheck(
    val passed: Boolean,
    val label: String,
    val detail: String = ""
)

/** 自动填充诊断报告（纯数据，可直接序列化跨进程传给 Android / Desktop / BridgeServer 三端 UI）。 */
@Serializable
data class AutofillDiagnosticReport(
    val targetSite: String,
    val normalizedHost: String,
    val matchedEntryUuids: List<String>,
    val activeRule: SiteRule? = null,
    val checks: List<AutofillDiagnosticCheck>,
    val summary: String
)

/**
 * 站点规则与自动填充诊断引擎（纯 Kotlin 实现，三端 100% 共享）：
 * 负责域名规范化、规则匹配、关联域可见性、安全匹配（HTTPS 不可降级 / 显式端口不可跨端口）
 * 以及「为什么没有填充」的逐项精准诊断。
 */
object SiteRuleEngine {

    private val SCHEME_TOKEN = Regex("^[a-zA-Z][a-zA-Z0-9+.\\-]*$")
    private val IPV4_LITERAL = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    private data class ParsedSite(
        val scheme: String,
        val host: String,
        val explicitPort: Int?,
        val effectivePort: Int
    )

    // ---------------------------------------------------------------------------------------------
    // 站点键规范化
    // ---------------------------------------------------------------------------------------------

    /**
     * 生成规范化站点键：
     * - 传入了 [androidPackage] → 直接返回 `androidapp://包名`；
     * - 输入本身是 `androidapp://包名` → 保留该形式；
     * - 否则提取主机名，去掉前导 `www.` 并转小写（如 `https://WWW.GitHub.com/login` → `github.com`）。
     */
    fun normalizeSiteKey(rawUrlOrDomain: String, androidPackage: String? = null): String {
        val pkg = androidPackage?.trim().orEmpty()
        if (pkg.isNotEmpty()) return ANDROID_SCHEME_PREFIX + pkg.lowercase()
        val raw = rawUrlOrDomain.trim()
        if (raw.isEmpty()) return ""
        if (raw.lowercase().startsWith(ANDROID_SCHEME_PREFIX)) {
            val tail = raw.substring(ANDROID_SCHEME_PREFIX.length).trim().trimEnd('/').lowercase()
            return if (tail.isEmpty()) "" else ANDROID_SCHEME_PREFIX + tail
        }
        // 拒绝 javascript: / data: / file: / chrome: 等伪协议，避免把伪协议前缀误当成域名
        val (explicitScheme, _) = splitScheme(raw)
        if (explicitScheme != null && explicitScheme != "http" && explicitScheme != "https") return ""
        return extractHost(raw) ?: ""
    }

    // ---------------------------------------------------------------------------------------------
    // 规则匹配与关联域
    // ---------------------------------------------------------------------------------------------

    /** 查找当前目标站点/应用命中的第一条规则（先按 `siteKey`，再按 `linkedDomains`）。 */
    fun findRuleFor(targetUrl: String, androidPackage: String?, rules: List<SiteRule>): SiteRule? {
        if (rules.isEmpty()) return null
        val key = normalizeSiteKey(targetUrl, androidPackage)
        if (key.isEmpty()) return null
        return rules.firstOrNull { rule ->
            val ruleKey = normalizeSiteKey(rule.siteKey)
            if (ruleKey.isNotEmpty() && ruleKey == key) return@firstOrNull true
            rule.linkedDomains.any { normalizeSiteKey(it) == key }
        }
    }

    /**
     * 收集「当前主机 + 所有与之双向关联的 linkedDomains」：
     * 例如 `github.com` 的规则里写了 `gist.github.com`，则两者互相可见；
     * 反之若目标主机本身出现在某规则的 linkedDomains 中，该规则的 siteKey 也会被纳入可见集合。
     */
    fun effectiveHostsFor(targetUrl: String, rules: List<SiteRule>): Set<String> {
        val key = normalizeSiteKey(targetUrl)
        if (key.isEmpty()) return emptySet()
        return effectiveHostsForKey(key, rules)
    }

    private fun effectiveHostsForKey(key: String, rules: List<SiteRule>): Set<String> {
        val result = LinkedHashSet<String>()
        result += key
        for (rule in rules) {
            val ruleKey = normalizeSiteKey(rule.siteKey)
            val linked = rule.linkedDomains
                .map { normalizeSiteKey(it) }
                .filter { it.isNotEmpty() }
            if (ruleKey == key || linked.contains(key)) {
                if (ruleKey.isNotEmpty()) result += ruleKey
                result += linked
            }
        }
        return result
    }

    // ---------------------------------------------------------------------------------------------
    // 条目匹配
    // ---------------------------------------------------------------------------------------------

    /**
     * 按站点规则匹配可自动填充的条目：
     * 1. 命中 `rule.disableAutofill == true` 时直接返回空列表（规则优先于任何匹配）；
     * 2. 否则支持当前站点及其关联域名（[effectiveHostsFor]）的条目；
     * 3. 安全防线：HTTPS 条目绝不被明文 HTTP 页面降级匹配（回环地址除外），
     *    `strictSchemeAndPort = true` 时显式端口必须完全一致，且不做跨端口复用；
     * 4. 排序：`preferredEntryUuid` 置顶 → 收藏优先 → 最近修改优先。
     */
    fun matchEntriesWithRules(
        vault: VaultData,
        targetUrl: String,
        androidPackage: String?,
        rules: List<SiteRule>,
        strictSchemeAndPort: Boolean = true
    ): List<VaultEntry> {
        val rule = findRuleFor(targetUrl, androidPackage, rules)
        if (rule?.disableAutofill == true) return emptyList()
        return matchEntries(
            vault = vault,
            targetUrl = targetUrl,
            androidPackage = androidPackage,
            rules = rules,
            strictSchemeAndPort = strictSchemeAndPort
        )
    }

    /**
     * 内部匹配（刻意**不检查** `disableAutofill`，由调用方决定是否拦截）：
     * 诊断场景需要知道「即使有账号也被规则禁用」的真相，而不是简单返回空。
     */
    private fun matchEntries(
        vault: VaultData,
        targetUrl: String,
        androidPackage: String?,
        rules: List<SiteRule>,
        strictSchemeAndPort: Boolean
    ): List<VaultEntry> {
        val rule = findRuleFor(targetUrl, androidPackage, rules)
        val pageKey = normalizeSiteKey(targetUrl, androidPackage)
        val page = if (pageKey.startsWith(ANDROID_SCHEME_PREFIX)) null else parseSite(targetUrl)
        val active = vault.activeEntries()

        val matched = if (page == null) {
            if (pageKey.isEmpty()) {
                emptyList()
            } else {
                // 兼容三种存储习惯：`androidapp://包名`、裸包名、以及 customFields["android_package"]
                val barePackage = pageKey.removePrefix(ANDROID_SCHEME_PREFIX)
                active.filter { entry ->
                    val entryKey = normalizeSiteKey(entry.url)
                    val customPkg = entry.customFields["android_package"]?.trim()?.lowercase().orEmpty()
                    entryKey == pageKey ||
                        (barePackage.isNotEmpty() && (entryKey == barePackage || customPkg == barePackage))
                }
            }
        } else {
            val reachableHosts = effectiveHostsForKey(page.host, rules)
            active.filter { entry ->
                val entrySite = parseSite(entry.url)
                val urlMatched = entrySite != null && entrySite.host in reachableHosts &&
                    siteMatches(entrySite, page, strictSchemeAndPort)
                if (urlMatched) return@filter true
                val assoc = entry.customFields["associated_domains"].orEmpty()
                if (assoc.isBlank()) return@filter false
                assoc.split(",", " ", ";", "\n").any { dom ->
                    val domSite = parseSite(dom)
                    domSite != null && domSite.host in reachableHosts && siteMatches(domSite, page, strictSchemeAndPort)
                }
            }
        }
        return sortMatches(matched, rule?.preferredEntryUuid)
    }

    // ---------------------------------------------------------------------------------------------
    // 诊断
    // ---------------------------------------------------------------------------------------------

    /**
     * 生成逐项自动填充诊断报告：解锁状态、连接状态、规则限制、匹配数量，
     * 并在「直接匹配为 0 但库中存在同主域名账号」时自动定位端口、协议、子域/关联域等失败原因。
     */
    fun diagnose(
        unlocked: Boolean,
        connectorConnected: Boolean,
        connectorLabel: String,
        vault: VaultData?,
        targetUrl: String,
        androidPackage: String?,
        rules: List<SiteRule>
    ): AutofillDiagnosticReport {
        val normalizedHost = normalizeSiteKey(targetUrl, androidPackage)
        val rule = findRuleFor(targetUrl, androidPackage, rules)
        val checks = mutableListOf<AutofillDiagnosticCheck>()

        checks += AutofillDiagnosticCheck(
            passed = unlocked,
            label = if (unlocked) "密匣已解锁" else "密匣已锁定",
            detail = if (unlocked) "密匣处于解锁状态，可读取账号凭据" else "请先解锁密匣，锁定状态下绝不读取任何凭据"
        )
        checks += AutofillDiagnosticCheck(
            passed = connectorConnected,
            label = if (connectorConnected) "${connectorLabel}已连接" else "${connectorLabel}未连接",
            detail = if (connectorConnected) {
                "浏览器扩展/桥接服务连接正常，可接收填充请求"
            } else {
                "请确认${connectorLabel}已启动并与密匣完成配对"
            }
        )

        if (rule != null) {
            if (rule.disableAutofill) {
                checks += AutofillDiagnosticCheck(
                    passed = false,
                    label = "已配置禁止此网站/应用自动填充",
                    detail = "网站规则已禁止填充，请在规则设置中关闭「禁止自动填充」后再试"
                )
            }
            if (rule.manualFillOnly) {
                checks += AutofillDiagnosticCheck(
                    passed = true,
                    label = "已设置为仅手动填充",
                    detail = "该站点不会自动弹出填充面板，需在浏览器中手动选择账号"
                )
            }
            if (rule.neverPromptSave) {
                checks += AutofillDiagnosticCheck(
                    passed = true,
                    label = "已设置为不提示保存新账号",
                    detail = "在该站点提交表单后不会弹出保存密码提示"
                )
            }
        }

        val matches = if (vault == null) {
            emptyList()
        } else {
            matchEntries(
                vault = vault,
                targetUrl = targetUrl,
                androidPackage = androidPackage,
                rules = rules,
                strictSchemeAndPort = true
            )
        }
        val blockedByRule = rule?.disableAutofill == true
        checks += AutofillDiagnosticCheck(
            passed = matches.isNotEmpty() && !blockedByRule,
            label = if (matches.isNotEmpty()) "找到 ${matches.size} 个匹配账号" else "未找到直接匹配账号",
            detail = when {
                matches.isEmpty() -> "当前密匣中没有与 $normalizedHost 匹配的账号"
                blockedByRule -> "已匹配到「${matches.take(3).joinToString("、") { it.title }}」等 ${matches.size} 个账号，但网站规则禁止了自动填充"
                else -> "匹配账号：${matches.take(3).joinToString("、") { it.title }}"
            }
        )

        val forensicChecks = if (vault != null && matches.isEmpty() && !blockedByRule) {
            buildFailureDiagnostics(vault, targetUrl, rules)
        } else {
            emptyList()
        }
        checks += forensicChecks

        return AutofillDiagnosticReport(
            targetSite = targetUrl.trim(),
            normalizedHost = normalizedHost,
            matchedEntryUuids = matches.map { it.uuid },
            activeRule = rule,
            checks = checks,
            summary = buildSummary(unlocked, connectorConnected, connectorLabel, rule, matches)
        )
    }

    /** 直接匹配为 0 时的精细失败原因定位（端口 / 协议降级 / 子域与关联域）。 */
    private fun buildFailureDiagnostics(
        vault: VaultData,
        targetUrl: String,
        rules: List<SiteRule>
    ): List<AutofillDiagnosticCheck> {
        val page = parseSite(targetUrl) ?: return emptyList()
        val checks = mutableListOf<AutofillDiagnosticCheck>()
        val parsedEntries = vault.activeEntries().mapNotNull { entry ->
            parseSite(entry.url)?.let { entry to it }
        }
        val sameHost = parsedEntries.filter { it.second.host == page.host }

        val downgraded = sameHost.filter {
            it.second.scheme == "https" && page.scheme == "http" && !isLoopbackHost(page.host)
        }
        if (downgraded.isNotEmpty()) {
            val titles = downgraded.take(3).joinToString("、") { it.first.title }
            checks += AutofillDiagnosticCheck(
                passed = false,
                label = "保存为 HTTPS，当前页面为不安全 HTTP，已安全拦截",
                detail = "「$titles」保存的安全地址要求 HTTPS，当前页面是明文 HTTP，为防止凭据被窃取已阻止自动填充"
            )
        }
        val downgradedUuids = downgraded.map { it.first.uuid }.toSet()
        val portMismatch = sameHost.filter {
            it.first.uuid !in downgradedUuids && it.second.effectivePort != page.effectivePort
        }
        if (portMismatch.isNotEmpty()) {
            val sample = portMismatch.first()
            checks += AutofillDiagnosticCheck(
                passed = false,
                label = "当前页面端口与保存地址不同",
                detail = "「${sample.first.title}」保存端口为 ${sample.second.effectivePort}，当前页面端口为 ${page.effectivePort}，端口不同不视为同一站点"
            )
        }

        val pageBase = baseDomain(page.host)
        val reachableHosts = effectiveHostsForKey(page.host, rules)
        val subdomainOnly = parsedEntries.filter { (_, site) ->
            site.host != page.host &&
                site.host !in reachableHosts &&
                pageBase.isNotEmpty() &&
                baseDomain(site.host) == pageBase
        }
        if (subdomainOnly.isNotEmpty()) {
            val hosts = subdomainOnly.map { it.second.host }.distinct().take(3).joinToString("、")
            checks += AutofillDiagnosticCheck(
                passed = false,
                label = "仅子域/关联域存在账号",
                detail = "「$hosts」与当前站点同属 $pageBase，可在网站规则中添加关联域名后启用匹配"
            )
        }

        if (checks.isEmpty()) {
            checks += AutofillDiagnosticCheck(
                passed = false,
                label = "库中暂无该站点账号",
                detail = "当前密匣中没有与 ${page.host} 相关的账号，可先新增一条后再尝试自动填充"
            )
        }
        return checks
    }

    private fun buildSummary(
        unlocked: Boolean,
        connectorConnected: Boolean,
        connectorLabel: String,
        rule: SiteRule?,
        matches: List<VaultEntry>
    ): String {
        if (!unlocked) return "自动填充不可用：密匣已锁定，请先解锁后再试"
        if (!connectorConnected) return "自动填充不可用：${connectorLabel}未连接"
        if (rule?.disableAutofill == true) return "自动填充已被网站规则禁用，可在规则设置中解除限制"
        if (matches.isNotEmpty()) {
            val preferred = rule?.preferredEntryUuid?.trim().orEmpty()
            val preferredTitle = if (preferred.isEmpty()) {
                null
            } else {
                matches.firstOrNull { it.uuid == preferred }?.title
            }
            return if (preferredTitle != null) {
                "可以自动填充：找到 ${matches.size} 个匹配账号，默认优先「$preferredTitle」"
            } else {
                "可以自动填充：找到 ${matches.size} 个匹配账号"
            }
        }
        return "未找到可填充账号，请查看上方诊断项定位原因"
    }

    // ---------------------------------------------------------------------------------------------
    // 站点解析与安全匹配
    // ---------------------------------------------------------------------------------------------

    private fun extractHost(raw: String): String? {
        val candidate = if (raw.contains("://")) raw else "https://${raw.removePrefix("//")}"
        val uri = runCatching { URI(candidate.trim()) }.getOrNull() ?: return null
        return normalizeHostValue(uri.host)
            ?: normalizeHostValue(hostFromAuthority(uri.rawAuthority))
    }

    private fun normalizeHostValue(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val host = raw.trim()
            .lowercase()
            .removePrefix("[")
            .removeSuffix("]")
            .removePrefix("www.")
            .trimEnd('.')
        return host.takeIf { it.isNotBlank() }
    }

    private fun isLoopbackHost(host: String): Boolean =
        host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1" ||
            host == "127.0.0.1" || host.startsWith("127.")

    private fun defaultPortFor(scheme: String): Int =
        if (scheme == "http") DEFAULT_HTTP_PORT else DEFAULT_HTTPS_PORT

    /**
     * 区分「显式 scheme」与「主机名:端口」两种冒号写法：
     * `javascript:alert(1)` → scheme=javascript；`nas.local:8443/x` → 无 scheme（8443 视为端口）。
     */
    private fun splitScheme(rawUrl: String): Pair<String?, String> {
        val idx = rawUrl.indexOf(':')
        if (idx <= 0) return null to rawUrl
        val candidate = rawUrl.substring(0, idx)
        if (!SCHEME_TOKEN.matches(candidate)) return null to rawUrl
        val rest = rawUrl.substring(idx + 1)
        if (rest.isEmpty() || rest.first().isDigit()) return null to rawUrl
        return candidate.lowercase() to rest
    }

    /** 严格解析站点：仅接受 http/https，拒绝 `javascript:`/`data:`/`file:`/`chrome:` 等伪协议。 */
    private fun parseSite(rawUrl: String, defaultScheme: String = "https"): ParsedSite? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return null
        val (explicitScheme, remainder) = splitScheme(trimmed)
        val scheme = (explicitScheme ?: defaultScheme).lowercase()
        if (scheme != "http" && scheme != "https") return null
        val normalized = if (explicitScheme != null) trimmed else "$scheme://$remainder"
        return runCatching {
            val uri = URI(normalized)
            val host = normalizeHostValue(uri.host)
                ?: normalizeHostValue(hostFromAuthority(uri.rawAuthority))
                ?: return null
            val explicitPort = uri.port.takeIf { it in 1..65535 } ?: portFromAuthority(uri.rawAuthority)
            ParsedSite(
                scheme = scheme,
                host = host,
                explicitPort = explicitPort,
                effectivePort = explicitPort ?: defaultPortFor(scheme)
            )
        }.getOrNull()
    }

    private fun hostFromAuthority(authority: String?): String? {
        if (authority.isNullOrBlank()) return null
        val hostPort = authority.substringAfterLast('@')
        return if (hostPort.startsWith("[")) {
            hostPort.substringBefore(']') + "]"
        } else {
            hostPort.substringBefore(':')
        }
    }

    private fun portFromAuthority(authority: String?): Int? {
        if (authority.isNullOrBlank()) return null
        val hostPort = authority.substringAfterLast('@')
        if (!hostPort.contains(':')) return null
        return hostPort.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 }
    }

    /**
     * 同站判定（主机关系已由调用方用 reachableHosts 预过滤：精确主机或用户显式授权的关联域名）：
     * - HTTPS 条目绝不被非回环的 HTTP 页面匹配（禁止协议降级，任何模式下都不可突破）；
     * - `strict = true` 时：条目显式写了端口 → 页面有效端口必须完全相同；
     *   条目未写端口 → 页面必须停留在该 scheme 的默认端口（443/80），禁止跨端口复用凭据；
     * - `strict = false` 时仅放宽端口约束（如局域网多端口部署），协议降级防线依然生效。
     */
    private fun siteMatches(entry: ParsedSite, page: ParsedSite, strict: Boolean): Boolean {
        if (entry.scheme == "https" && page.scheme == "http" && !isLoopbackHost(page.host)) return false
        if (!strict) return true
        val requiredPort = entry.explicitPort ?: defaultPortFor(page.scheme)
        return page.effectivePort == requiredPort
    }

    private fun sortMatches(entries: List<VaultEntry>, preferredEntryUuid: String?): List<VaultEntry> {
        if (entries.isEmpty()) return emptyList()
        val preferred = preferredEntryUuid?.trim().orEmpty()
        return entries.sortedWith(
            compareByDescending<VaultEntry> { preferred.isNotEmpty() && it.uuid == preferred }
                .thenByDescending { it.isFavorite }
                .thenByDescending { it.lastModifiedEpochMillis }
                .thenBy { it.title.lowercase() }
        )
    }

    /** 粗略主域名（取末两级标签），仅用于诊断提示，绝不用于放行匹配。 */
    private fun baseDomain(host: String): String {
        if (host.isBlank()) return ""
        if (IPV4_LITERAL.matches(host)) return host
        val parts = host.split('.').filter { it.isNotEmpty() }
        return if (parts.size <= 2) host else parts.takeLast(2).joinToString(".")
    }
}
