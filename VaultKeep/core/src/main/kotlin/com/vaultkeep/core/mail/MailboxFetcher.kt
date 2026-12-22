package com.vaultkeep.core.mail

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import javax.net.SocketFactory
import java.util.Locale
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** 可注入的 IMAP 拉信函数，便于单元测试在无外网环境下覆盖双通道回退。 */
typealias ImapFetchFunction = (
    host: String,
    port: Int,
    email: String,
    secret: String,
    useOAuth2: Boolean,
    folder: MailFolder,
    limit: Int,
    proxy: Proxy?
) -> List<MailMessage>

/**
 * 统一拉信协调器。
 *
 * - Outlook/Hotmail（MICROSOFT_OAUTH2）：优先 Microsoft Graph API，失败自动回退 IMAPS XOAUTH2；
 *   令牌轮换时通过 [MailFetchResult.updatedRefreshToken] 回写 KDBX。
 * - iCloud/通用 IMAP（IMAP_PASSWORD）：直接 IMAPS LOGIN。
 * - 错误信息绝不泄露 password / refresh_token / access_token 明文。
 */
class MailboxFetcher(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build(),
    private val tokenBaseUrl: String = "https://login.microsoftonline.com",
    private val graphBaseUrl: String = "https://graph.microsoft.com",
    private val imapFetcher: ImapFetchFunction? = null,
    /** 系统代理探测；可注入以便单测完全离线覆盖「自动代理失败→直连重试」。 */
    private val systemProxyResolver: (host: String, port: Int) -> Proxy? = { host, port ->
        resolveSystemProxy(host, port)
    }
) {

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchMessages(
        config: MailboxAccountConfig,
        password: String,
        folder: MailFolder = MailFolder.INBOX,
        limit: Int = 20,
        proxyUrl: String? = null,
        plan: MailReadPlan = MailReadPlan()
    ): MailFetchResult = withContext(Dispatchers.IO) {
        val safeLimit = limit.coerceIn(1, 200)
        val explicitRaw = proxyUrl?.takeIf { it.isNotBlank() }
        val hasExplicitProxy = explicitRaw != null
        var lastFailure: Throwable? = null
        var usedAutoProxy = false
        val mode = MailRouteMode.of(proxyUrl)
        val route = mutableListOf<String>()
        val effectivePlan = if (config.aliasFilter.isBlank()) plan else plan.copy(summaries = false)
        fun noteRoute(label: String, proxy: Proxy?) {
            val address = proxy?.address() as? InetSocketAddress
            route += if (address == null) "$label 直连"
                else "$label ${proxy.type()} ${address.hostString}:${address.port}"
        }

        fun runAttempt(forcedProxy: Proxy?, allowSystemProxy: Boolean): MailFetchResult {
            return try {
                val explicitProxy = forcedProxy ?: explicitRaw?.let(::buildProxy)
                when (config.authType) {
                    MailboxAuthType.MICROSOFT_OAUTH2 -> {
                        require(config.clientId.isNotBlank() && config.refreshToken.isNotBlank()) {
                            "缺少微软 OAuth2 的 client_id 或 refresh_token"
                        }
                        val tokenHost = runCatching { URI(tokenBaseUrl).host }.getOrNull().orEmpty()
                        val autoHttpProxy = if (explicitProxy == null && allowSystemProxy) {
                            systemProxyResolver(tokenHost, 443)
                        } else null
                        val httpProxy = explicitProxy ?: autoHttpProxy
                        if (autoHttpProxy != null && autoHttpProxy.type() != Proxy.Type.DIRECT) usedAutoProxy = true
                        val effectiveClient = clientFor(httpProxy)
                        noteRoute("OAuth", httpProxy)

                        val imapHost = config.imapHost.ifBlank { "outlook.office365.com" }
                        val autoImapProxy = if (explicitProxy == null && allowSystemProxy) {
                            systemProxyResolver(imapHost, config.imapPort)
                        } else null
                        val imapProxy = explicitProxy ?: autoImapProxy
                        if (autoImapProxy != null && autoImapProxy.type() != Proxy.Type.DIRECT) usedAutoProxy = true
                        fetchMicrosoft(
                            effectiveClient, config, config.refreshToken, folder, safeLimit, imapProxy,
                            effectivePlan, { noteRoute("IMAP", imapProxy) }, { noteRoute("Graph", httpProxy) }
                        ) { failure -> lastFailure = failure }
                    }

                    MailboxAuthType.IMAP_PASSWORD -> {
                        require(config.imapHost.isNotBlank()) { "未配置 IMAP 主机地址，请补充邮箱的 IMAP 服务器" }
                        val autoImapProxy = if (explicitProxy == null && allowSystemProxy) {
                            systemProxyResolver(config.imapHost, config.imapPort)
                        } else null
                        val imapProxy = explicitProxy ?: autoImapProxy
                        if (autoImapProxy != null && autoImapProxy.type() != Proxy.Type.DIRECT) usedAutoProxy = true
                        noteRoute("IMAP", imapProxy)
                        val messages = readImap(
                            config.imapHost, config.imapPort, config.email,
                            password, false, folder, safeLimit, imapProxy, effectivePlan
                        )
                        MailFetchResult(
                            success = true,
                            messages = finalize(messages, config),
                            usedChannel = "IMAPS LOGIN"
                        )
                    }
                }
            } catch (e: Exception) {
                lastFailure = e
                MailFetchResult(
                    success = false,
                    errorMessage = friendlyError(e, listOf(password, config.refreshToken))
                )
            }
        }

        val first = runAttempt(forcedProxy = null, allowSystemProxy = !hasExplicitProxy)
        // 仅在用户未显式配置 proxyUrl、且确实是自动探测到的代理导致网络/握手失败时回退直连一次。
        // 鉴权类错误（invalid_grant / 401 / 403 / AUTHENTICATIONFAILED 等）绝不重试，避免重复锁号。
        val result = if (!hasExplicitProxy && usedAutoProxy && !first.success &&
            isRetryableNetworkFailure(lastFailure)
        ) {
            lastFailure = null
            usedAutoProxy = false
            route += "回退直连"
            runAttempt(forcedProxy = Proxy.NO_PROXY, allowSystemProxy = false)
        } else {
            first
        }
        result.copy(route = (listOf(mode.label) + route).joinToString(" · "))
    }

    private fun readImap(
        host: String, port: Int, email: String, secret: String, oauth: Boolean, folder: MailFolder,
        limit: Int, proxy: Proxy?, plan: MailReadPlan
    ) = imapFetcher?.invoke(host, port, email, secret, oauth, folder, limit, proxy)
        ?: ImapClient(host, port, proxy).fetch(email, secret, oauth, folder, limit, plan)

    /**
     * 为 OkHttp 选择连接策略：
     * - SOCKS：保留 OkHttp 默认的 Socket(proxy) 行为；
     * - 直连 / HTTP 代理：统一挂上 [NoProxySocketFactory]，杜绝 JDK DefaultProxySelector
     *   把「连接 HTTP 代理本身的 socket」再包成 SOCKS 自环回。
     */
    private fun clientFor(proxy: Proxy?): OkHttpClient {
        if (proxy != null && proxy.type() == Proxy.Type.SOCKS) {
            return client.newBuilder().proxy(proxy).build()
        }
        val builder = client.newBuilder().socketFactory(NoProxySocketFactory)
        if (proxy != null && proxy.type() == Proxy.Type.HTTP) {
            builder.proxy(proxy)
        } else {
            builder.proxy(Proxy.NO_PROXY)
        }
        return builder.build()
    }

    private object NoProxySocketFactory : SocketFactory() {
        override fun createSocket(): Socket = Socket(Proxy.NO_PROXY)

        override fun createSocket(host: String?, port: Int): Socket =
            Socket(Proxy.NO_PROXY).apply {
                connect(InetSocketAddress(host.orEmpty(), port), SOCKET_CONNECT_TIMEOUT_MS)
            }

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            Socket(Proxy.NO_PROXY).apply {
                bind(localHost?.let { InetSocketAddress(it, localPort) } ?: InetSocketAddress(localPort))
                connect(InetSocketAddress(host.orEmpty(), port), SOCKET_CONNECT_TIMEOUT_MS)
            }

        override fun createSocket(address: InetAddress?, port: Int): Socket =
            Socket(Proxy.NO_PROXY).apply {
                connect(InetSocketAddress(address ?: LOOPBACK, port), SOCKET_CONNECT_TIMEOUT_MS)
            }

        override fun createSocket(
            address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int
        ): Socket = Socket(Proxy.NO_PROXY).apply {
            bind(localAddress?.let { InetSocketAddress(it, localPort) } ?: InetSocketAddress(localPort))
            connect(InetSocketAddress(address ?: LOOPBACK, port), SOCKET_CONNECT_TIMEOUT_MS)
        }

        private val LOOPBACK: InetAddress = InetAddress.getLoopbackAddress()
    }

    /** 认定「值得直连重试一次」的失败：异常链里存在 IOException 且不含鉴权失败标记。 */
    private fun isRetryableNetworkFailure(error: Throwable?): Boolean {
        if (error == null) return false
        val messages = mutableListOf<String>()
        var sawIo = false
        var current: Throwable? = error
        while (current != null) {
            messages += current.message.orEmpty()
            if (current is IOException) sawIo = true
            current = current.cause
        }
        if (!sawIo) return false
        val combined = messages.joinToString(" ").lowercase(Locale.ROOT)
        val authMarkers = listOf(
            "invalid_grant", "invalid_client", "invalid_scope", "authenticationfailed",
            "unauthorized", "password", "重新授权", "鉴权", "令牌"
        )
        if (authMarkers.any { combined.contains(it) }) return false
        return !AUTH_STATUS_REGEX.containsMatchIn(combined)
    }

    // ---------------------------------------------------------------------------------------------
    // 微软双通道
    // ---------------------------------------------------------------------------------------------

    private fun fetchMicrosoft(
        httpClient: OkHttpClient,
        config: MailboxAccountConfig,
        refreshToken: String,
        folder: MailFolder,
        limit: Int,
        proxy: Proxy?,
        plan: MailReadPlan,
        onImap: () -> Unit,
        onGraph: () -> Unit,
        onFailure: (Throwable) -> Unit
    ): MailFetchResult {
        var rotatedRefreshToken: String? = null
        var issuedAccessToken: String? = null
        var graphFailure: Exception? = null

        if (!config.preferredProtocol.equals("IMAPS", ignoreCase = true) && plan.detail?.id?.startsWith("imap:") != true) {
            try {
                val graphToken = requestAccessToken(httpClient, config, refreshToken, GRAPH_SCOPE)
                issuedAccessToken = graphToken.access_token
                if (!graphToken.refresh_token.isNullOrBlank() && graphToken.refresh_token != refreshToken) {
                    rotatedRefreshToken = graphToken.refresh_token
                }
                onGraph()
                val messages = fetchFromGraph(httpClient, graphToken.access_token, folder, limit, plan)
                return MailFetchResult(
                    success = true,
                    messages = finalize(messages, config),
                    usedChannel = "Microsoft Graph API",
                    updatedRefreshToken = rotatedRefreshToken
                )
            } catch (e: Exception) {
                graphFailure = e
                onFailure(e)
                if (plan.detail != null) return MailFetchResult(false, errorMessage = "正文读取失败，请重新刷新列表")
                // Graph 失败：静默回退到 IMAPS XOAUTH2。
            }
        }

        return try {
            val imapToken = try {
                requestAccessToken(httpClient, config, rotatedRefreshToken ?: refreshToken, IMAP_SCOPE)
            } catch (_: Exception) {
                // 兼容旧令牌：不带 scope 参数再换一次票。
                requestAccessToken(httpClient, config, rotatedRefreshToken ?: refreshToken, null)
            }
            issuedAccessToken = imapToken.access_token
            if (!imapToken.refresh_token.isNullOrBlank() &&
                imapToken.refresh_token != refreshToken
            ) {
                rotatedRefreshToken = imapToken.refresh_token
            }
            onImap()
            val messages = readImap(
                config.imapHost.ifBlank { "outlook.office365.com" },
                config.imapPort,
                config.email,
                imapToken.access_token,
                true,
                folder,
                limit,
                proxy, plan
            )
            MailFetchResult(
                success = true,
                messages = finalize(messages, config),
                usedChannel = "IMAPS XOAUTH2",
                updatedRefreshToken = rotatedRefreshToken
            )
        } catch (e: Exception) {
            onFailure(e)
            val base = friendlyError(e, listOf(refreshToken, rotatedRefreshToken.orEmpty(), issuedAccessToken.orEmpty()))
            MailFetchResult(
                success = false,
                errorMessage = if (graphFailure != null) "$base（Graph 通道亦不可用）" else base
            )
        }
    }

    private fun requestAccessToken(
        httpClient: OkHttpClient,
        config: MailboxAccountConfig,
        refreshToken: String,
        scope: String?
    ): TokenResponse {
        val base = tokenBaseUrl.trim().removeSuffix("/")
        val endpoints = listOf(
            "$base/consumers/oauth2/v2.0/token",
            "$base/common/oauth2/v2.0/token"
        )
        var lastError: Exception? = null
        for (endpoint in endpoints) {
            try {
                val form = FormBody.Builder()
                    .add("grant_type", "refresh_token")
                    .add("client_id", config.clientId)
                    .add("refresh_token", refreshToken)
                if (!scope.isNullOrBlank()) form.add("scope", scope)

                val request = Request.Builder()
                    .url(endpoint)
                    .post(form.build())
                    .header("Accept", "application/json")
                    .header("User-Agent", "VaultKeep/1.0")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    val parsed = runCatching { json.decodeFromString<TokenResponse>(body) }.getOrNull()
                    if (!response.isSuccessful) {
                        throw tokenExchangeError(response.code, parsed?.error, parsed?.error_description)
                    }
                    if (parsed == null) throw IllegalStateException("令牌响应不是合法 JSON")
                    if (!parsed.error.isNullOrBlank()) {
                        throw tokenExchangeError(response.code, parsed.error, parsed.error_description)
                    }
                    if (parsed.access_token.isBlank()) {
                        throw IllegalStateException("令牌响应缺少 access_token")
                    }
                    return parsed
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("令牌端点不可用")
    }

    private fun tokenExchangeError(code: Int, error: String?, description: String?): Exception {
        val reason = when {
            error.equals("invalid_grant", true) -> "刷新令牌已失效，请重新授权登录"
            error.equals("invalid_scope", true) -> "令牌授权范围不匹配（invalid_scope），需重新授权或改用 IMAP 通道"
            code == 401 || code == 403 -> "令牌被拒绝（HTTP $code），请重新授权"
            !description.isNullOrBlank() -> "令牌请求失败：$description"
            else -> "令牌请求失败（HTTP $code）"
        }
        return IllegalStateException(reason)
    }

    // ---------------------------------------------------------------------------------------------
    // Microsoft Graph
    // ---------------------------------------------------------------------------------------------

    private fun fetchFromGraph(httpClient: OkHttpClient, accessToken: String, folder: MailFolder, limit: Int, plan: MailReadPlan): List<MailMessage> {
        return if (folder == MailFolder.ALL) {
            val inbox = fetchGraphFolder(httpClient, accessToken, "inbox", MailFolder.INBOX, limit, plan)
            val junk = fetchGraphFolder(httpClient, accessToken, "junkemail", MailFolder.JUNK, limit, plan)
            (inbox + junk).sortedByDescending { it.receivedAtEpochMillis }.take(limit)
        } else {
            val graphFolder = if (folder == MailFolder.JUNK) "junkemail" else "inbox"
            fetchGraphFolder(httpClient, accessToken, graphFolder, folder, limit, plan)
        }
    }

    private fun fetchGraphFolder(
        httpClient: OkHttpClient,
        accessToken: String,
        graphFolder: String,
        folder: MailFolder,
        limit: Int,
        plan: MailReadPlan
    ): List<MailMessage> {
        val baseUrl = "${graphBaseUrl.trim().removeSuffix("/")}/v1.0/me/mailFolders/$graphFolder/messages".toHttpUrlOrNull()
            ?: throw IllegalStateException("Graph API 地址无效")
        val detail = plan.detail
        val known = plan.known.filter { it.folder == folder && !it.id.startsWith("imap:") }
        val summary = plan.summaries && detail == null
        val fields = "id,subject,from,toRecipients,receivedDateTime,bodyPreview,isRead"
        val url = baseUrl.newBuilder().apply {
            if (detail != null) {
                require(detail.folder == folder && detail.id.isNotBlank() && detail.id !in setOf(".", ".."))
                addPathSegment(detail.id)
            } else {
                addQueryParameter("\$top", limit.toString())
                addQueryParameter("\$orderby", "receivedDateTime desc")
                if (known.size >= limit) {
                    val cursor = known.maxOf { it.receivedAtEpochMillis }
                    addQueryParameter("\$filter", "receivedDateTime ge ${Instant.ofEpochMilli(cursor)}")
                }
            }
            addQueryParameter("\$select", if (summary) fields else "$fields,body")
        }.build()
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer $accessToken")
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("Graph API 请求失败（HTTP ${response.code}），请重新授权")
            }
            val body = response.body?.string().orEmpty()
            if (detail != null) {
                val message = json.decodeFromString<GraphMessage>(body)
                check(message.id == detail.id && message.body != null)
                return listOf(message.toMailMessage(folder))
            }
            val parsed = runCatching { json.decodeFromString<GraphResponse>(body) }
                .getOrElse { throw IllegalStateException("Graph API 响应解析失败") }
            val fresh = parsed.value.map { it.toMailMessage(folder) }
            val retained = if (known.size >= limit) known else emptyList()
            return (fresh + retained).distinctBy { it.key }.sortedByDescending { it.receivedAtEpochMillis }.take(limit)
        }
    }

    private fun GraphMessage.toMailMessage(folder: MailFolder): MailMessage {
        val rawBody = body?.content.orEmpty()
        val safeBody = if (body?.contentType?.contains("html", ignoreCase = true) == true) {
            MimeMessageParser.stripHtmlToSafeText(rawBody)
        } else rawBody
        val (millis, readable) = parseGraphDate(receivedDateTime)
        return MailMessage(
            id = id.ifBlank { "graph:${subject.hashCode()}" },
            folder = folder,
            subject = subject,
            fromName = from?.emailAddress?.name.orEmpty(),
            fromAddress = from?.emailAddress?.address.orEmpty(),
            toAddresses = toRecipients.mapNotNull {
                it.emailAddress?.address?.takeIf { address -> address.isNotBlank() }
            },
            receivedAtEpochMillis = millis,
            receivedAtText = readable,
            snippet = bodyPreview,
            bodyText = safeBody,
            bodyLoaded = body != null,
            verificationCodes = emptyList(),
            hasVerificationCode = false,
            isRead = isRead
        )
    }

    private fun parseGraphDate(raw: String): Pair<Long, String> {
        val instant = runCatching { OffsetDateTime.parse(raw).toInstant() }.getOrNull()
            ?: runCatching { Instant.parse(raw) }.getOrNull()
            ?: Instant.ofEpochMilli(System.currentTimeMillis())
        return instant.toEpochMilli() to LOCAL_DATE_FORMAT.format(instant)
    }

    // ---------------------------------------------------------------------------------------------
    // 通用后处理
    // ---------------------------------------------------------------------------------------------

    private fun finalize(messages: List<MailMessage>, config: MailboxAccountConfig): List<MailMessage> {
        val alias = config.aliasFilter.trim()
        val filtered = if (alias.isEmpty()) {
            messages
        } else {
            messages.filter { message ->
                message.toAddresses.any { it.contains(alias, ignoreCase = true) } ||
                    message.subject.contains(alias, ignoreCase = true) ||
                    message.bodyText.contains(alias, ignoreCase = true) ||
                    message.fromAddress.contains(alias, ignoreCase = true)
            }
        }
        return filtered.map { message ->
            val codes = (VerificationCodeExtractor.extract(message.subject, message.bodyText.ifBlank { message.snippet }) +
                message.verificationCodes).distinct()
            message.copy(verificationCodes = codes, hasVerificationCode = codes.isNotEmpty())
        }
    }

    private fun friendlyError(error: Throwable, secrets: List<String>): String {
        val raw = error.message.orEmpty()
        var message = when {
            error is SocketTimeoutException ||
                raw.contains("timeout", ignoreCase = true) ||
                raw.contains("timed out", ignoreCase = true) ->
                "网络连接或读取超时，请检查网络或代理设置后重试"

            raw.contains("Cannot assign requested address", ignoreCase = true) ->
                "网络连接受阻（本机 DNS/Fake-IP 无法直连），请检查系统代理或在上方「代理」填入本地代理（如 http://127.0.0.1:7890）"

            raw.contains("invalid_grant", ignoreCase = true) -> "刷新令牌已失效，请重新授权登录"
            raw.contains("invalid_scope", ignoreCase = true) ->
                "令牌授权范围不匹配，需要重新授权或使用 IMAP 通道"
            raw.contains("401") || raw.contains("403") -> "鉴权被拒绝（HTTP 401/403），请重新授权"
            raw.contains("AUTHENTICATIONFAILED", ignoreCase = true) ||
                raw.contains("password", ignoreCase = true) ->
                "邮箱密码或应用专用密码错误，请检查后重试"
            raw.isBlank() -> "邮箱取件失败：${error.javaClass.simpleName}"
            else -> "邮箱取件失败：${raw.take(160)}"
        }
        secrets.filter { it.isNotBlank() }.forEach { secret ->
            message = message.replace(secret, "***")
        }
        return message
    }

    @Serializable
    private data class TokenResponse(
        val access_token: String = "",
        val refresh_token: String? = null,
        val token_type: String? = null,
        val expires_in: Long = 0,
        val error: String? = null,
        val error_description: String? = null
    )

    @Serializable
    private data class GraphResponse(val value: List<GraphMessage> = emptyList())

    @Serializable
    private data class GraphMessage(
        val id: String = "",
        val subject: String = "",
        val from: GraphFrom? = null,
        val toRecipients: List<GraphRecipient> = emptyList(),
        val receivedDateTime: String = "",
        val bodyPreview: String = "",
        val body: GraphBody? = null,
        val isRead: Boolean = true
    )

    @Serializable
    private data class GraphFrom(val emailAddress: GraphEmailAddress? = null)

    @Serializable
    private data class GraphRecipient(val emailAddress: GraphEmailAddress? = null)

    @Serializable
    private data class GraphEmailAddress(val name: String = "", val address: String = "")

    @Serializable
    private data class GraphBody(val contentType: String = "", val content: String = "")

    companion object {
        private const val GRAPH_SCOPE = "https://graph.microsoft.com/Mail.Read offline_access"
        private const val IMAP_SCOPE = "https://outlook.office.com/IMAP.AccessAsUser.All offline_access"
        private val LOCAL_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault())
    }
}

// -------------------------------------------------------------------------------------------------
// 代理解析（顶层纯函数，便于离线单测）
// -------------------------------------------------------------------------------------------------

private const val SOCKET_CONNECT_TIMEOUT_MS = 15_000
private val AUTH_STATUS_REGEX = Regex("\\b(?:401|403)\\b")

/** 支持用户显式填 direct / none 强制直连；其余格式解析为 HTTP / SOCKS 代理。 */
internal fun buildProxy(raw: String): Proxy {
    val trimmed = raw.trim()
    if (trimmed.equals("direct", ignoreCase = true) || trimmed.equals("none", ignoreCase = true)) {
        return Proxy.NO_PROXY
    }
    val isSocks = trimmed.startsWith("socks", ignoreCase = true)
    val authority = trimmed.substringAfter("://", trimmed)
        .substringBefore("/")
        .substringAfterLast("@") // 去掉 userinfo:pass@
    val host = if (authority.startsWith("[")) authority.substringAfter("[").substringBefore("]")
        else authority.substringBefore(":").trim()
    val defaultPort = if (isSocks) 1080 else 7890
    val port = authority.substringAfterLast(":", "").toIntOrNull() ?: defaultPort
    require(host.isNotBlank() && port in 1..65535) { "代理地址格式无效" }
    return Proxy(if (isSocks) Proxy.Type.SOCKS else Proxy.Type.HTTP, InetSocketAddress(host, port))
}

/**
 * 解析 Windows Internet Settings 的 ProxyServer 字符串，支持：
 * - `127.0.0.1:7890`
 * - `http=127.0.0.1:7890;https=127.0.0.1:7891`
 * - `socks=127.0.0.1:7891`
 * 优先级：https > http > socks > 裸地址。
 */
internal fun parseWindowsProxyServer(raw: String): Proxy? {
    val trimmed = raw.trim().trim('"')
    if (trimmed.isEmpty()) return null
    var httpsValue: String? = null
    var httpValue: String? = null
    var socksValue: String? = null
    var bareValue: String? = null
    trimmed.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { part ->
        val eq = part.indexOf('=')
        if (eq <= 0) {
            if (bareValue == null) bareValue = part
            return@forEach
        }
        when (part.substring(0, eq).trim().lowercase(Locale.ROOT)) {
            "https" -> httpsValue = part.substring(eq + 1).trim()
            "http" -> httpValue = part.substring(eq + 1).trim()
            "socks", "socks5" -> socksValue = part.substring(eq + 1).trim()
        }
    }
    val chosen: String
    val type: Proxy.Type
    when {
        !httpsValue.isNullOrEmpty() -> { chosen = httpsValue!!; type = Proxy.Type.HTTP }
        !httpValue.isNullOrEmpty() -> { chosen = httpValue!!; type = Proxy.Type.HTTP }
        !socksValue.isNullOrEmpty() -> { chosen = socksValue!!; type = Proxy.Type.SOCKS }
        !bareValue.isNullOrEmpty() -> { chosen = bareValue!!; type = Proxy.Type.HTTP }
        else -> return null
    }
    val authority = chosen.substringAfter("://", chosen).substringBefore("/").trim()
    val host = authority.substringBefore(":").trim()
    if (host.isEmpty()) return null
    val port = authority.substringAfter(":", "").toIntOrNull()
        ?: if (type == Proxy.Type.SOCKS) 1080 else 7890
    return Proxy(type, InetSocketAddress(host, port))
}

/**
 * 判断 Windows ProxyOverride（分号分隔）是否命中目标主机，命中则绕过代理。
 * 支持 `<local>`、`*`、`.example.com`/`*.example.com` 后缀、精确主机及 `host:port`。
 */
internal fun windowsProxyOverrideMatches(host: String, override: String): Boolean {
    val normalized = host.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
    // 兼容传入 host:port 形式；IPv6（含多个冒号）不在此列。
    val target = if (normalized.count { it == ':' } == 1) normalized.substringBefore(":") else normalized
    if (target.isEmpty() || override.isBlank()) return false
    return override.split(';').map { it.trim().lowercase(Locale.ROOT) }.any { raw ->
        when {
            raw.isEmpty() -> false
            raw == "<local>" -> target == "localhost" || !target.contains('.') ||
                target == "127.0.0.1" || target == "::1"
            else -> {
                val base = raw.substringBefore(":")
                when {
                    base == "*" -> true
                    base.startsWith("*.") -> {
                        val suffix = base.removePrefix("*") // ".example.com"
                        target.endsWith(suffix) || target == base.removePrefix("*.")
                    }
                    base.contains('*') ->
                        Regex("^" + Regex.escape(base).replace("\\*", ".*") + "$").matches(target)
                    else -> target == base || target.endsWith(".$base")
                }
            }
        }
    }
}

/** 按 env > ProxySelector > Windows 注册表的顺序自动探测系统代理。 */
internal fun resolveSystemProxy(targetHost: String, targetPort: Int): Proxy? {
    val cleanHost = targetHost.trim().lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]")
    // 本地回环一律直连：保证本地测试服务器不受宿主机代理环境变量影响。
    if (cleanHost.isEmpty() || cleanHost == "localhost" ||
        cleanHost == "127.0.0.1" || cleanHost == "::1"
    ) return null

    for (key in listOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy")) {
        val value = System.getenv(key)?.takeIf { it.isNotBlank() } ?: continue
        runCatching { buildProxy(value) }.getOrNull()
            ?.takeIf { it.type() != Proxy.Type.DIRECT }
            ?.let { return it }
    }

    val selected = runCatching {
        ProxySelector.getDefault()?.select(URI("https://$cleanHost:$targetPort"))
    }.getOrNull().orEmpty()
    val proxy = selected.firstOrNull { it.type() != Proxy.Type.DIRECT }
    if (proxy != null) {
        val addr = proxy.address() as? InetSocketAddress ?: return proxy
        val resolved = if (addr.isUnresolved) InetSocketAddress(addr.hostString, addr.port) else addr
        return Proxy(proxy.type(), resolved)
    }

    return resolveWindowsRegistryProxy(cleanHost)
}

private fun resolveWindowsRegistryProxy(targetHost: String): Proxy? {
    val os = System.getProperty("os.name", "").lowercase(Locale.ROOT)
    if (!os.contains("windows")) return null
    val enabledRaw = readWindowsRegistryValue("ProxyEnable") ?: return null
    if (!enabledRaw.contains('1') && !enabledRaw.equals("true", ignoreCase = true)) return null
    if (windowsProxyOverrideMatches(targetHost, readWindowsRegistryValue("ProxyOverride").orEmpty())) return null
    val server = readWindowsRegistryValue("ProxyServer") ?: return null
    return parseWindowsProxyServer(server)
}

/** 通过 reg.exe 读取 HKCU Internet Settings；2 秒超时，失败一律忽略。 */
private fun readWindowsRegistryValue(name: String): String? {
    val process = try {
        ProcessBuilder(
            "reg", "query",
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings",
            "/v", name
        ).redirectErrorStream(true).start()
    } catch (_: Exception) {
        return null
    }
    return try {
        if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return null
        }
        if (process.exitValue() != 0) return null
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        output.lineSequence()
            .firstOrNull { it.trim().startsWith(name, ignoreCase = true) }
            ?.trim()
            ?.split(Regex("\\s+"), limit = 3)
            ?.getOrNull(2)
            ?.trim()
    } catch (_: Exception) {
        null
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}
