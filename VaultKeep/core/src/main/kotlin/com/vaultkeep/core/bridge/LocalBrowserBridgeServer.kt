package com.vaultkeep.core.bridge

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.vaultkeep.core.model.EntryExtensions

import com.vaultkeep.core.autofill.SiteRule
import com.vaultkeep.core.autofill.SiteRuleEngine
import com.vaultkeep.core.crypto.TotpEngine
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

@Serializable
data class BridgeStatusResponse(
    val unlocked: Boolean,
    val vaultName: String,
    val entryCount: Int,
    val protocolVersion: Int = 3,
    val appVersion: String = com.vaultkeep.core.VaultVersion.NAME
)

@Serializable
data class BridgeCandidatesRequest(
    val url: String
)

/**
 * 候选条目仅含脱敏账号与元信息，绝不批量下发明文密码！
 */
@Serializable
data class BridgeCandidateItem(
    val uuid: String,
    val title: String,
    val maskedUsername: String,
    val url: String,
    val hasTotp: Boolean
)

@Serializable
data class BridgeCandidatesResponse(
    val candidates: List<BridgeCandidateItem>,
    /** 站点规则：只允许手动填充（禁用快捷键直填），仍保留候选列表。 */
    val manualFillOnly: Boolean = false,
    /** 站点规则：禁止该站点自动填充，candidates 必为空。 */
    val disableAutofill: Boolean = false,
    /** 站点规则：永不提示保存（登录抓取后不弹保存条）。 */
    val neverPromptSave: Boolean = false
)

@Serializable
data class SiteRulesListResponse(
    val rules: List<SiteRule> = emptyList()
)

@Serializable
data class BridgeSiteRuleUpdateResponse(
    val ok: Boolean,
    val rule: SiteRule? = null
)

@Serializable
data class BridgeRevealRequest(
    val uuid: String,
    val url: String,
    val field: String = ""
)

@Serializable
data class BridgeRevealedCredential(
    val uuid: String,
    val title: String,
    val username: String,
    val password: String,
    val url: String,
    val totpCode: String? = null,
    val totpRemainingSeconds: Int? = null
)

@Serializable
data class BridgeDuplicateCheckRequest(
    val url: String,
    val username: String,
    val password: String
)

@Serializable
data class BridgeDuplicateCheckResponse(
    val status: String,
    val saveTicket: String = "",
    val vaultName: String = ""
)

@Serializable
data class BridgeSaveRequest(
    val title: String = "",
    val url: String,
    val username: String,
    val password: String,
    val notes: String = "",
    val totpUri: String = "",
    val saveTicket: String = ""
)

@Serializable
data class BridgeSaveResponse(
    val saved: Boolean,
    val action: String, // "created" | "updated" | "unchanged"
    val message: String,
    val entryUuid: String? = null
)

@Serializable
data class BridgeErrorResponse(
    val error: String
)

/**
 * 面向 Chrome / Edge 扩展的本机回环两段式安全桥接服务（Protocol v3）：
 * - 严格仅绑定 `127.0.0.1` 回环地址，局域网与外网完全不可访问；
 * - 强校验 `Origin`（仅放行浏览器扩展，拦截任意普通网页脚本）；
 * - 强校验 `X-VaultKeep-Bridge-Token` 32 位随机配对令牌；
 * - 两段式取值防批量泄露：
 *   1. `POST /api/candidates` 仅返回候选 UUID + 标题 + 脱敏账号（零明文密码）；
 *   2. `POST /api/reveal` 仅在用户显式点击某一条且再次核对当前页面域名匹配后，返回该单条凭据与实时 2FA；
 *   3. `POST /api/check-duplicate` 服务端本地比对，扩展端不接触任何已有密码；
 *   4. 旧版批量明文接口 `/api/match` 已禁用（返回 410 Gone），禁止降级批量返回密码。
 * - 站点自动填充规则（v2.0）：
 *   `POST /api/diagnose` 诊断报告 / `GET|POST /api/site-rules` 读写规则，
 *   均与其余接口共享同源校验与 Bridge Token 校验，绝不对外开放。
 */
class LocalBrowserBridgeServer(
    private val port: Int = DEFAULT_PORT,
    val bridgeToken: String,
    private val getVaultState: () -> VaultData?,
    private val onSaveCredential: (BridgeSaveRequest) -> BridgeSaveResponse,
    private val getSiteRules: () -> List<SiteRule> = { emptyList() },
    private val onUpdateSiteRule: ((SiteRule) -> Boolean)? = null,
    private val copySecret: ((String, String) -> Unit)? = null
) {
    companion object {
        const val DEFAULT_PORT = 19443

        fun generateBridgeToken(): String {
            val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /** Saving never extends a site's authority to aliases, related domains or other ports. */
        fun saveOrigin(raw: String): String? {
            val text = raw.trim()
            if (text.any { it.isISOControl() || it == '\\' }) return null
            val url = (if ("://" in text) text else "https://$text").toHttpUrlOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            return url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
        }

        fun saveMatches(vault: VaultData, url: String, username: String): List<VaultEntry> {
            val origin = saveOrigin(url) ?: return emptyList()
            return vault.activeEntries().filter {
                it.username == username.trim() && saveOrigin(it.url) == origin
            }
        }

        fun extractNormalizedHost(rawUrl: String): String? {
            if (rawUrl.isBlank()) return null
            return try {
                val normalized = if ("://" in rawUrl) rawUrl else "https://$rawUrl"
                URI(normalized).host?.lowercase()?.removePrefix("www.")
            } catch (_: Exception) {
                null
            }
        }

        /** 解析后的站点身份：scheme + 规范化主机 + 显式/有效端口，用于严格同站与端口校验。 */
        private data class ParsedSite(
            val scheme: String,
            val host: String,
            val explicitPort: Int?,
            val effectivePort: Int
        )

        private val SCHEME_TOKEN = Regex("^[a-zA-Z][a-zA-Z0-9+.\\-]*$")

        private fun defaultPortFor(scheme: String): Int = if (scheme == "http") 80 else 443

        private fun normalizeHostValue(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val h = raw.trim().lowercase().removePrefix("[").removeSuffix("]").removePrefix("www.")
            return h.takeIf { it.isNotBlank() }
        }

        private fun isLoopbackHost(host: String): Boolean =
            host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1" ||
                host == "127.0.0.1" || host.startsWith("127.")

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

        /**
         * 严格解析站点：仅接受 http/https（拒绝 javascript:/data:/file:/ftp:/chrome: 等），
         * 无 scheme 的裸域名（如 `github.com/login`、`nas.local:8443`）按默认 https + 默认端口解析。
         */
        private fun parseSite(rawUrl: String, defaultScheme: String = "https"): ParsedSite? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return null
            val (explicitScheme, remainder) = splitScheme(trimmed)
            val scheme = (explicitScheme ?: defaultScheme).lowercase()
            if (scheme != "http" && scheme != "https") return null
            val normalized = if (explicitScheme != null) trimmed else "$scheme://$remainder"
            return try {
                val uri = URI(normalized)
                val host = normalizeHostValue(uri.host)
                    ?: normalizeHostValue(hostFromAuthority(uri.rawAuthority))
                    ?: return null
                val port = uri.port.takeIf { it in 1..65535 } ?: portFromAuthority(uri.rawAuthority)
                ParsedSite(scheme, host, port, port ?: defaultPortFor(scheme))
            } catch (_: Exception) {
                null
            }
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
         * 同站判定：主机名严格相等 + 禁止 HTTPS→HTTP 降级（回环地址除外）+ 端口必须一致：
         * - 条目显式写了端口（如 `https://nas.local:8443`）→ 页面有效端口必须完全相同；
         * - 条目未写端口 → 页面必须停留在该 scheme 的默认端口（443/80），防止跨端口窃取。
         */
        private fun siteMatches(entry: ParsedSite, page: ParsedSite): Boolean {
            if (entry.host != page.host) return false
            if (entry.scheme == "https" && page.scheme == "http" && !isLoopbackHost(page.host)) return false
            val requiredPort = entry.explicitPort ?: defaultPortFor(page.scheme)
            return page.effectivePort == requiredPort
        }

        /**
         * 默认严格精确主机名匹配（仅忽略前导 `www.`，禁止双向父子域宽泛匹配以防多租户/公共后缀跨站泄密）；
         * 页面 URL 必须是合法的 http/https 地址（拒绝 javascript:/data:/file:/ftp:/chrome: 等伪协议）；
         * 若用户在条目的 `associated_domains` 自定义字段显式授权了关联域名（逗号/换行分隔），同样按精确主机名 + 端口匹配。
         */
        fun hostMatches(entryUrl: String, pageUrl: String, associatedDomains: String? = null): Boolean {
            val page = parseSite(pageUrl) ?: return false
            parseSite(entryUrl)?.let { if (siteMatches(it, page)) return true }
            if (!associatedDomains.isNullOrBlank()) {
                val allowed = associatedDomains
                    .split(',', ';', '\n', ' ')
                    .filter { it.isNotBlank() }
                    .mapNotNull { parseSite(it) }
                if (allowed.any { siteMatches(it, page) }) return true
            }
            return false
        }

        fun matchEntriesForUrl(vault: VaultData, url: String): List<VaultEntry> {
            return vault.activeEntries().filter { entry ->
                hostMatches(entry.url, url, entry.customFields["associated_domains"])
            }
        }

        fun maskUsername(raw: String): String {
            val s = raw.trim()
            if (s.isEmpty()) return "（未设账号）"
            val atIdx = s.indexOf('@')
            if (atIdx > 1) {
                val local = s.substring(0, atIdx)
                val domain = s.substring(atIdx)
                val visible = local.take(2)
                return "$visible***$domain"
            }
            if (s.length <= 3) return "${s.first()}**"
            return "${s.take(2)}***${s.takeLast(2)}"
        }
    }

    // A fresh MAC key per bridge instance invalidates confirmations on lock, switch or restart.
    private val ticketKey = javax.crypto.spec.SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "HmacSHA256")

    private fun ticket(vault: VaultData, url: String, user: String, password: String, time: Long): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256").apply { init(ticketKey) }
        val fields = listOf(time.toString(), vault.rootGroupUuid, url, user, password) +
            saveMatches(vault, url, user).sortedBy { it.uuid }.flatMap {
                listOf(it.uuid, it.lastModifiedEpochMillis.toString(), EntryExtensions.computeContentSha256(it))
            }
        val digest = mac.doFinal(json.encodeToString(fields).toByteArray())
        return "$time." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun validSave(vault: VaultData, req: BridgeSaveRequest): Boolean {
        val time = req.saveTicket.substringBefore('.').toLongOrNull() ?: return false
        if (!running.get() || System.nanoTime() - time !in 0..90_000_000_000L ||
            saveOrigin(req.url) == null || req.notes.isNotEmpty() || req.totpUri.isNotEmpty() ||
            SiteRuleEngine.findRuleFor(req.url, null, getSiteRules())?.neverPromptSave == true) return false
        val expected = ticket(vault, req.url, req.username, req.password, time)
        return java.security.MessageDigest.isEqual(expected.toByteArray(), req.saveTicket.toByteArray())
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null

    val actualPort: Int
        get() = serverSocket?.localPort ?: port

    val isRunning: Boolean
        get() = running.get()

    fun start(): Int {
        if (running.getAndSet(true)) return actualPort
        val ss = ServerSocket(port, 32, InetAddress.getLoopbackAddress())
        ss.soTimeout = 1000
        serverSocket = ss
        thread(name = "VaultKeep-BrowserBridge", isDaemon = true) {
            while (running.get()) {
                try {
                    val socket = ss.accept()
                    thread(isDaemon = true) { handleClient(socket) }
                } catch (_: java.net.SocketTimeoutException) {
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
        return ss.localPort
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 10_000
            val input = BufferedInputStream(s.getInputStream())
            val output = s.getOutputStream()

            val headerBlock = readHeaders(input) ?: return
            val lines = headerBlock.split("\r\n")
            if (lines.isEmpty()) return
            val parts = lines[0].split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore("?")

            val headers = mutableMapOf<String, String>()
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }

            val origin = headers["origin"]
            val originAllowed = origin == null ||
                origin.startsWith("chrome-extension://") ||
                origin.startsWith("extension://") ||
                origin.startsWith("moz-extension://")

            if (!originAllowed) {
                writeJson(output, 403, "Forbidden", BridgeErrorResponse("Origin not allowed"), null)
                return
            }

            if (method == "OPTIONS") {
                writeCorsPreflight(output, origin)
                return
            }

            val token = headers["x-vaultkeep-bridge-token"]
            if (token != bridgeToken) {
                writeJson(output, 401, "Unauthorized", BridgeErrorResponse("浏览器插件配对令牌无效"), origin)
                return
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val bodyText = if (contentLength in 1..(1024 * 1024)) {
                String(readExactBytes(input, contentLength), Charsets.UTF_8)
            } else {
                ""
            }

            when {
                method == "GET" && path == "/api/status" -> {
                    val vault = getVaultState()
                    writeJson(
                        output,
                        200,
                        "OK",
                        BridgeStatusResponse(
                            unlocked = vault != null,
                            vaultName = vault?.metadata?.name ?: "",
                            entryCount = vault?.activeEntries()?.size ?: 0
                        ),
                        origin
                    )
                }

                // 禁用旧版批量返回明文密码的接口，强制升级两段式安全协议
                method == "POST" && path == "/api/match" -> {
                    writeJson(
                        output,
                        410,
                        "Gone",
                        BridgeErrorResponse("旧版批量明文接口已停用，请更新 VaultKeep 浏览器扩展至 v1.2+"),
                        origin
                    )
                }

                // 第 1 段：仅返回候选 UUID + 标题 + 脱敏账号（无明文密码）
                method == "POST" && path == "/api/candidates" -> {
                    val vault = getVaultState()
                    if (vault == null) {
                        writeJson(output, 423, "Locked", BridgeErrorResponse("VaultKeep 处于锁定状态，请先在桌面端解锁"), origin)
                        return
                    }
                    val req = runCatching { json.decodeFromString<BridgeCandidatesRequest>(bodyText) }.getOrNull()
                    if (req == null || req.url.isBlank()) {
                        writeJson(output, 400, "Bad Request", BridgeErrorResponse("缺少有效的 url 参数"), origin)
                        return
                    }
                    val rules = getSiteRules()
                    val rule = SiteRuleEngine.findRuleFor(req.url, null, rules)
                    // 站点规则「禁止此网站自动填充」：直接返回空候选，不泄露任何条目元信息
                    if (rule != null && rule.disableAutofill) {
                        writeJson(
                            output,
                            200,
                            "OK",
                            BridgeCandidatesResponse(
                                candidates = emptyList(),
                                manualFillOnly = rule.manualFillOnly,
                                disableAutofill = true,
                                neverPromptSave = rule.neverPromptSave
                            ),
                            origin
                        )
                        return
                    }
                    val items = resolveCandidates(vault, req.url, rules, rule).map { e ->
                        BridgeCandidateItem(
                            uuid = e.uuid,
                            title = e.title,
                            maskedUsername = maskUsername(e.username),
                            url = e.url,
                            hasTotp = e.hasTotp
                        )
                    }
                    writeJson(
                        output,
                        200,
                        "OK",
                        BridgeCandidatesResponse(
                            candidates = items,
                            manualFillOnly = rule?.manualFillOnly == true,
                            disableAutofill = false,
                            neverPromptSave = rule?.neverPromptSave == true
                        ),
                        origin
                    )
                }

                // 第 2 段：用户确认选中单条后，再次核对目标域名并仅返回该条凭据
                method == "POST" && path in setOf("/api/reveal", "/api/copy") -> {
                    val vault = getVaultState()
                    if (vault == null) {
                        writeJson(output, 423, "Locked", BridgeErrorResponse("VaultKeep 处于锁定状态，请先在桌面端解锁"), origin)
                        return
                    }
                    val req = runCatching { json.decodeFromString<BridgeRevealRequest>(bodyText) }.getOrNull()
                    if (req == null || req.uuid.isBlank() || req.url.isBlank()) {
                        writeJson(output, 400, "Bad Request", BridgeErrorResponse("uuid 与 url 不能为空"), origin)
                        return
                    }
                    val entry = vault.activeEntries().firstOrNull { it.uuid == req.uuid }
                    if (entry == null) {
                        writeJson(output, 404, "Not Found", BridgeErrorResponse("未找到指定条目"), origin)
                        return
                    }
                    val rules = getSiteRules()
                    val rule = SiteRuleEngine.findRuleFor(req.url, null, rules)
                    if (rule?.disableAutofill == true) {
                        writeJson(output, 403, "Forbidden", BridgeErrorResponse("安全拦截：该站点已被规则禁止自动填充，拒绝取值"), origin)
                        return
                    }
                    // 原有精确主机名 + HTTPS 不降级 + 端口一致防线保持不变，规则仅作为额外授权补充
                    val directMatch = hostMatches(entry.url, req.url, entry.customFields["associated_domains"])
                    val ruleMatch = rule != null && ruleAuthorizesEntry(entry, req.url, rules)
                    if (!directMatch && !ruleMatch) {
                        writeJson(output, 403, "Forbidden", BridgeErrorResponse("安全拦截：当前页面域名与所选条目不匹配，拒绝跨站取值"), origin)
                        return
                    }
                    val totp = entry.totpUri?.let { TotpEngine.generateFromInput(it) }
                    if (path == "/api/copy") {
                        val value = when (req.field) {
                            "password" -> entry.password
                            "totp" -> totp?.code
                            else -> null
                        }
                        if (value.isNullOrEmpty() || copySecret == null || !running.get() || getVaultState() !== vault) {
                            writeJson(output, 409, "Conflict", BridgeErrorResponse("无法复制，请重新选择条目"), origin)
                        } else {
                            copySecret(if (req.field == "totp") "验证码" else "密码", value)
                            writeJson(output, 200, "OK", mapOf("copied" to true), origin)
                        }
                        return
                    }
                    writeJson(
                        output,
                        200,
                        "OK",
                        BridgeRevealedCredential(
                            uuid = entry.uuid,
                            title = entry.title,
                            username = entry.username,
                            password = entry.password,
                            url = entry.url,
                            totpCode = totp?.code,
                            totpRemainingSeconds = totp?.remainingSeconds
                        ),
                        origin
                    )
                }

                // 浏览器捕获密码时的零明文查重接口
                method == "POST" && path == "/api/check-duplicate" -> {
                    val vault = getVaultState()
                    if (vault == null) {
                        writeJson(output, 423, "Locked", BridgeErrorResponse("VaultKeep 处于锁定状态"), origin)
                        return
                    }
                    val req = runCatching { json.decodeFromString<BridgeDuplicateCheckRequest>(bodyText) }.getOrNull()
                    if (req == null || req.url.isBlank()) {
                        writeJson(output, 400, "Bad Request", BridgeErrorResponse("参数无效"), origin)
                        return
                    }
                    // 站点规则「永不提示保存」：无论是否已存在同账号，一律不弹保存条
                    if (SiteRuleEngine.findRuleFor(req.url, null, getSiteRules())?.neverPromptSave == true) {
                        writeJson(output, 200, "OK", BridgeDuplicateCheckResponse("never_prompt"), origin)
                        return
                    }
                    if (req.url.toHttpUrlOrNull() == null || saveOrigin(req.url) == null) {
                        writeJson(output, 400, "Bad Request", BridgeErrorResponse("请提供有效的网站地址"), origin)
                        return
                    }
                    val sameUser = saveMatches(vault, req.url, req.username)
                    val status = when {
                        sameUser.any { it.password == req.password } -> "exact_match"
                        sameUser.size == 1 -> "password_changed"
                        else -> "new"
                    }
                    writeJson(output, 200, "OK", BridgeDuplicateCheckResponse(status,
                        ticket(vault, req.url, req.username, req.password, System.nanoTime()), vault.metadata.name), origin)
                }

                method == "POST" && path == "/api/save" -> {
                    if (getVaultState() == null) {
                        writeJson(output, 423, "Locked", BridgeErrorResponse("VaultKeep 尚未解锁，请先解锁后再保存"), origin)
                        return
                    }
                    val req = runCatching { json.decodeFromString<BridgeSaveRequest>(bodyText) }.getOrNull()
                    if (req == null || req.url.isBlank() || req.password.isBlank()) {
                        writeJson(output, 400, "Bad Request", BridgeErrorResponse("url 与 password 不能为空"), origin)
                        return
                    }
                    if (getVaultState()?.let { validSave(it, req) } != true) {
                        writeJson(output, 409, "Conflict", BridgeErrorResponse("保存确认已失效，请更新扩展并重新提交表单"), origin)
                        return
                    }
                    val result = onSaveCredential(req)
                    if (result.saved) writeJson(output, 200, "OK", result, origin)
                    else writeJson(output, if (result.action in setOf("stale","locked")) 409 else 503,
                        "Save Failed", BridgeErrorResponse(result.message), origin)
                }

                // 自动填充诊断：锁定状态下依然返回 200 + 诊断报告，便于用户看清「为什么没填充」
                method == "POST" && path == "/api/diagnose" -> {
                    val req = runCatching { json.decodeFromString<BridgeCandidatesRequest>(bodyText) }.getOrNull()
                    if (req == null || req.url.isBlank()) {
                        writeJson(output, 400, "Bad Request", BridgeErrorResponse("缺少有效的 url 参数"), origin)
                        return
                    }
                    val vault = getVaultState()
                    val report = SiteRuleEngine.diagnose(
                        unlocked = vault != null,
                        connectorConnected = true,
                        connectorLabel = "浏览器插件",
                        vault = vault,
                        targetUrl = req.url,
                        androidPackage = null,
                        rules = getSiteRules()
                    )
                    writeJson(output, 200, "OK", report, origin)
                }

                // 站点自动填充规则：读取
                method == "GET" && path == "/api/site-rules" -> {
                    writeJson(output, 200, "OK", SiteRulesListResponse(rules = getSiteRules()), origin)
                }

                // 站点自动填充规则：写入（由桌面端持久化，扩展端只是发起方）
                method == "POST" && path == "/api/site-rules" -> {
                    val rule = runCatching { json.decodeFromString<SiteRule>(bodyText) }.getOrNull()
                    if (rule == null || rule.siteKey.isBlank()) {
                        writeJson(output, 400, "Bad Request", BridgeErrorResponse("缺少有效的 siteKey"), origin)
                        return
                    }
                    val applied = onUpdateSiteRule?.invoke(rule) == true
                    if (applied) {
                        writeJson(output, 200, "OK", BridgeSiteRuleUpdateResponse(ok = true, rule = rule), origin)
                    } else {
                        writeJson(
                            output,
                            409,
                            "Conflict",
                            BridgeSiteRuleUpdateResponse(ok = false, rule = rule),
                            origin
                        )
                    }
                }

                else -> {
                    writeJson(output, 404, "Not Found", BridgeErrorResponse("未知接口路径"), origin)
                }
            }
        }
    }

    /**
     * 候选条目匹配：优先采用站点规则引擎结果（支持 linkedDomains 与 preferredEntryUuid 置顶），
     * 再合并原有严格主机名/端口匹配结果，保证既有的精确同站行为零退化。
     */
    private fun resolveCandidates(
        vault: VaultData,
        url: String,
        rules: List<SiteRule>,
        rule: SiteRule?
    ): List<VaultEntry> {
        val merged = LinkedHashMap<String, VaultEntry>()
        SiteRuleEngine.matchEntriesWithRules(vault, url, null, rules).forEach { merged.putIfAbsent(it.uuid, it) }
        matchEntriesForUrl(vault, url).forEach { merged.putIfAbsent(it.uuid, it) }
        val list = merged.values.toList()
        val preferred = rule?.preferredEntryUuid?.takeIf { it.isNotBlank() } ?: return list
        // 稳定排序：首选账号置顶，其余保持原有顺序
        return list.sortedBy { if (it.uuid == preferred) 0 else 1 }
    }

    /**
     * 站点规则授权取值（补充授权，绝不放宽降级防线）：
     * - 页面主机必须属于当前规则的有效主机集合；
     * - 同主机时仍走 `siteMatches`：禁止 HTTPS→HTTP 降级 + 端口必须一致；
     * - 跨（关联）域名时双方必须都是 HTTPS，杜绝关联域名被用于明文降级窃取。
     */
    private fun ruleAuthorizesEntry(entry: VaultEntry, pageUrl: String, rules: List<SiteRule>): Boolean {
        val page = parseSite(pageUrl) ?: return false
        val entrySite = parseSite(entry.url) ?: return false
        val hosts = SiteRuleEngine.effectiveHostsFor(pageUrl, rules)
            .mapNotNull { extractNormalizedHost(it) ?: normalizeHostValue(it) }
            .toSet()
        if (hosts.isEmpty() || page.host !in hosts) return false
        if (entrySite.host == page.host) return siteMatches(entrySite, page)
        if (entrySite.host !in hosts) return false
        return entrySite.scheme == "https" && page.scheme == "https"
    }

    private fun writeCorsPreflight(output: OutputStream, origin: String?) {
        val header = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            if (origin != null) {
                append("Access-Control-Allow-Origin: $origin\r\n")
                append("Vary: Origin\r\n")
            }
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type, X-VaultKeep-Bridge-Token\r\n")
            append("Access-Control-Max-Age: 600\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private inline fun <reified T> writeJson(
        output: OutputStream,
        status: Int,
        reason: String,
        payload: T,
        origin: String?
    ) {
        val bodyBytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            if (origin != null) {
                append("Access-Control-Allow-Origin: $origin\r\n")
                append("Vary: Origin\r\n")
            }
            append("Cache-Control: no-store\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }

    private fun readHeaders(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            baos.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                else -> 0
            }
            if (matched == 4) break
            if (baos.size() > 16 * 1024) return null
        }
        return baos.toString(Charsets.UTF_8.name()).trim()
    }

    private fun readExactBytes(input: BufferedInputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val read = input.read(buf, offset, len - offset)
            if (read == -1) break
            offset += read
        }
        return if (offset == len) buf else buf.copyOf(offset)
    }
}
