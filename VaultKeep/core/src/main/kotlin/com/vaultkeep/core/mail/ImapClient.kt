package com.vaultkeep.core.mail

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.Base64
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 轻量只读 IMAPS 客户端：基于 JDK [SSLSocketFactory] 直连 TLS 993（可选 [Proxy]），
 * 连接与读取超时均为 15 秒。使用 EXAMINE + BODY.PEEK[]，绝不把未读标记为已读。
 */
class ImapClient(
    private val host: String,
    private val port: Int = 993,
    private val proxy: Proxy? = null,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 15_000
) {

    private var tagCounter = 0

    /** 拉取最新 [limit]（1..200）封邮件；secret 为密码（LOGIN）或 access token（XOAUTH2）。 */
    fun fetch(
        email: String,
        secret: String,
        useOAuth2: Boolean,
        folder: MailFolder,
        limit: Int,
        plan: MailReadPlan = MailReadPlan()
    ): List<MailMessage> {
        require(host.none { it.isWhitespace() || it.isISOControl() } && host.isNotBlank())
        require(listOf(email, secret).none { '\r' in it || '\n' in it })
        val safeLimit = limit.coerceIn(1, 200)
        val baseSocket = openTunnelSocket()
        val socket = try {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(baseSocket, host, port, true) as SSLSocket).apply {
                soTimeout = readTimeoutMs
                // 显式设置 SNI：部分 JDK/服务端不会对 createSocket(socket, host, ...) 自动下发 SNI。
                // 只有域名需要 SNI；IP 字面量（含 IPv6 方括号）传入 SNIHostName 会抛异常，故跳过。
                runCatching {
                    if (!isIpLiteral(host)) {
                        sslParameters = (sslParameters ?: SSLParameters()).apply {
                            serverNames = listOf(SNIHostName(host))
                        }
                    }
                }
                sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                startHandshake()
            }
        } catch (e: Exception) {
            runCatching { baseSocket.close() }
            throw IOException("IMAP 连接失败：${safeReason(e)}")
        }

        return try {
            authenticateAndFetch(socket, email, secret, useOAuth2, folder, safeLimit, plan)
        } finally {
            runCatching {
                val logoutTag = nextTag()
                socket.getOutputStream().write("$logoutTag LOGOUT\r\n".toByteArray(Charsets.ISO_8859_1))
                socket.getOutputStream().flush()
            }
            runCatching { socket.close() }
        }
    }

    private fun openTunnelSocket(): Socket {
        if (proxy == null || proxy.type() == Proxy.Type.DIRECT) {
            // 必须 NO_PROXY：即使 JVM 外部开启了 java.net.useSystemProxies，
            // 无参 Socket() 也会被 JDK DefaultProxySelector 包成 SOCKS 的自环回连接。
            return Socket(Proxy.NO_PROXY).apply { connect(InetSocketAddress(host, port), connectTimeoutMs) }
        }
        if (proxy.type() == Proxy.Type.SOCKS) {
            return Socket(proxy).apply {
                connect(InetSocketAddress.createUnresolved(host, port), connectTimeoutMs)
            }
        }
        // HTTP 代理走 CONNECT 隧道再升级 TLS（兼容 ProxySelector 返回的 unresolved 代理地址）
        val rawProxyAddr = proxy.address() as? InetSocketAddress
            ?: throw IOException("不支持的 HTTP 代理地址")
        val proxyAddress = if (rawProxyAddr.isUnresolved) {
            InetSocketAddress(rawProxyAddr.hostString, rawProxyAddr.port)
        } else {
            rawProxyAddr
        }
        // 连代理本身的 TCP 也必须 NO_PROXY，否则会再次触发代理自环回。
        val tunnel = Socket(Proxy.NO_PROXY)
        try {
            tunnel.connect(proxyAddress, connectTimeoutMs)
            tunnel.soTimeout = readTimeoutMs
            val connectReq = "CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\nProxy-Connection: Keep-Alive\r\n\r\n"
            tunnel.getOutputStream().write(connectReq.toByteArray(Charsets.ISO_8859_1))
            tunnel.getOutputStream().flush()
            val reader = ImapReader(tunnel.getInputStream())
            val statusLine = reader.readLine()
            if (!statusLine.contains(" 200")) {
                throw IOException("HTTP 代理隧道建立失败：$statusLine")
            }
            while (reader.readLine().isNotEmpty()) {
                // 跳过代理响应头
            }
            return tunnel
        } catch (e: Exception) {
            runCatching { tunnel.close() }
            throw e
        }
    }

    private fun authenticateAndFetch(
        socket: SSLSocket,
        email: String,
        secret: String,
        useOAuth2: Boolean,
        folder: MailFolder,
        limit: Int,
        plan: MailReadPlan
    ): List<MailMessage> {
        tagCounter = 0
        val reader = ImapReader(socket.getInputStream())
        val writer = socket.getOutputStream()
        reader.readLine() // 消费服务器问候语

        authenticate(reader, writer, email, secret, useOAuth2)

        return if (folder == MailFolder.ALL) {
            val inbox = fetchFromMailbox(reader, writer, "INBOX", MailFolder.INBOX, limit, plan)
            val junkName = findJunkFolder(reader, writer)
            val junk = if (junkName != null) {
                fetchFromMailbox(reader, writer, junkName, MailFolder.JUNK, limit, plan)
            } else emptyList()
            (inbox + junk).sortedByDescending { it.receivedAtEpochMillis }.take(limit)
        } else {
            val mailbox = if (folder == MailFolder.JUNK) {
                findJunkFolder(reader, writer) ?: return emptyList()
            } else "INBOX"
            fetchFromMailbox(reader, writer, mailbox, folder, limit, plan)
        }
    }

    private fun authenticate(
        reader: ImapReader,
        writer: OutputStream,
        email: String,
        secret: String,
        useOAuth2: Boolean
    ) {
        if (useOAuth2) {
            val rawToken = "user=$email\u0001auth=Bearer $secret\u0001\u0001"
            val encoded = Base64.getEncoder().encodeToString(rawToken.toByteArray(Charsets.UTF_8))
            val tag = nextTag()
            sendTagged(writer, tag, "AUTHENTICATE XOAUTH2")
            while (true) {
                val line = reader.readLogicalLine()
                if (line.text.startsWith("+")) break
                if (line.text.startsWith("$tag ")) {
                    ensureOk(line.text, tag)
                    return
                }
            }
            sendRaw(writer, encoded)
            while (true) {
                val line = reader.readLogicalLine()
                if (line.text.startsWith("+")) {
                    // 服务端返回 base64 错误对象后仍等待输入：发送空行中止，避免挂起。
                    sendRaw(writer, "")
                    continue
                }
                if (line.text.startsWith("$tag ")) {
                    ensureOk(line.text, tag)
                    return
                }
            }
        } else {
            val tag = nextTag()
            sendTagged(writer, tag, "LOGIN ${quote(email)} ${quote(secret)}")
            readTagged(reader, tag)
        }
    }

    private fun fetchFromMailbox(
        reader: ImapReader,
        writer: OutputStream,
        mailbox: String,
        folder: MailFolder,
        limit: Int,
        plan: MailReadPlan
    ): List<MailMessage> {
        val (exists, validity) = examine(reader, writer, mailbox)
        if (exists <= 0) return emptyList()
        val start = maxOf(1, exists - limit + 1)
        val prefix = "imap:$validity:"
        fun fetchLines(command: String): List<LogicalLine> {
            val tag = nextTag()
            sendTagged(writer, tag, command)
            return readTagged(reader, tag)
        }
        val detail = plan.detail
        if (detail != null) {
            val uid = detail.id.removePrefix(prefix)
            require(detail.folder == folder && detail.id.startsWith(prefix) && uid.matches(Regex("[1-9][0-9]{0,9}"))) {
                "邮件标识已失效，请重新刷新列表"
            }
            return fetchLines("UID FETCH $uid (UID FLAGS BODY.PEEK[])")
                .mapNotNull { parseFetchLine(it, folder, prefix, false) }.filter { it.id == detail.id }
        }
        // A sequence number may change after EXPUNGE. Reuse only stable UIDs in this UIDVALIDITY.
        val known = plan.known.filter { it.folder == folder && it.id.startsWith(prefix) }.associateBy { it.id }
        val reused = mutableListOf<MailMessage>()
        val range = if (known.isEmpty() || validity.isBlank()) "FETCH $start:$exists" else {
            val missing = fetchLines("FETCH $start:$exists (UID FLAGS)").mapNotNull { line ->
                val uid = UID_REGEX.find(line.text)?.groupValues?.get(1) ?: return@mapNotNull null
                val cached = known[prefix + uid] ?: return@mapNotNull uid
                reused += cached.copy(isRead = line.text.contains("\\Seen", true))
                null
            }
            if (missing.isEmpty()) return reused.sortedByDescending { it.receivedAtEpochMillis }
            "UID FETCH ${missing.joinToString(",")}"
        }
        val partial = plan.summaries && validity.isNotBlank()
        val section = if (partial) "BODY.PEEK[]<0.12288>" else "BODY.PEEK[]"
        val lines = fetchLines("$range (UID FLAGS INTERNALDATE $section)")
        return (reused + lines.mapNotNull { parseFetchLine(it, folder, prefix, partial) })
            .sortedByDescending { it.receivedAtEpochMillis }
    }

    private fun examine(reader: ImapReader, writer: OutputStream, mailbox: String): Pair<Int, String> {
        val tag = nextTag()
        sendTagged(writer, tag, "EXAMINE ${quote(mailbox)}")
        val lines = readTagged(reader, tag)
        var exists = 0
        for (line in lines) {
            EXISTS_REGEX.find(line.text)?.let { exists = it.groupValues[1].toIntOrNull() ?: exists }
        }
        val validity = lines.firstNotNullOfOrNull {
            Regex("UIDVALIDITY +([0-9]+)", RegexOption.IGNORE_CASE).find(it.text)?.groupValues?.get(1)
        }.orEmpty()
        return exists to validity
    }

    private fun findJunkFolder(reader: ImapReader, writer: OutputStream): String? {
        val tag = nextTag()
        sendTagged(writer, tag, "LIST \"\" \"*\"")
        val lines = readTagged(reader, tag)
        val candidates = mutableListOf<Pair<String, String>>()
        for (line in lines) {
            parseListMailboxName(line.text)?.let { rawName ->
                candidates += rawName to decodeModifiedUtf7(rawName)
            }
        }
        val exact = setOf(
            "junk", "junk email", "junk mail", "spam", "[gmail]/spam",
            "垃圾邮件", "垃圾箱", "广告邮件", "bulk mail"
        )
        return candidates.firstOrNull { (_, decoded) ->
            val lower = decoded.lowercase()
            exact.any { lower == it } ||
                lower.contains("junk") || lower.contains("spam") ||
                lower.contains("垃圾") || lower.contains("bulk")
        }?.first
    }

    private fun parseFetchLine(line: LogicalLine, folder: MailFolder, prefix: String, partial: Boolean): MailMessage? {
        val text = line.text
        if (!text.startsWith("* ", ignoreCase = true) || !text.contains("FETCH", ignoreCase = true)) return null
        val metadata = if (line.literalStart >= 0) text.removeRange(line.literalStart, line.literalEnd) else text
        val uid = UID_REGEX.find(metadata)?.groupValues?.get(1).orEmpty()
        val sequence = SEQUENCE_REGEX.find(text)?.groupValues?.get(1).orEmpty()
        val isRead = FLAGS_REGEX.find(text)?.groupValues?.get(1)?.contains("\\Seen", ignoreCase = true) ?: false
        val raw = if (line.literalStart >= 0 && line.literalEnd <= text.length) {
            text.substring(line.literalStart, line.literalEnd)
        } else ""
        if (raw.isBlank()) return null

        val parsed = MimeMessageParser.parse(raw)
        val codes = VerificationCodeExtractor.extract(parsed.subject, parsed.bodyText)
        return MailMessage(
            id = if (uid.isNotBlank()) prefix + uid else "seq:$sequence",
            folder = folder,
            subject = parsed.subject,
            fromName = parsed.fromName,
            fromAddress = parsed.fromAddress,
            toAddresses = parsed.toAddresses,
            receivedAtEpochMillis = parsed.receivedAtEpochMillis,
            receivedAtText = parsed.receivedAtText,
            snippet = parsed.bodyText.take(120),
            bodyText = if (partial && raw.length >= 12288) "" else parsed.bodyText,
            bodyLoaded = !partial || raw.length < 12288,
            verificationCodes = codes,
            hasVerificationCode = codes.isNotEmpty(),
            isRead = isRead
        )
    }

    // ---------------------------------------------------------------------------------------------
    // IMAP 协议工具
    // ---------------------------------------------------------------------------------------------

    private fun nextTag(): String = "VK${++tagCounter}"

    private fun sendTagged(writer: OutputStream, tag: String, command: String) {
        sendRaw(writer, "$tag $command")
    }

    private fun sendRaw(writer: OutputStream, line: String) {
        writer.write((line + "\r\n").toByteArray(Charsets.UTF_8))
        writer.flush()
    }

    private fun readTagged(reader: ImapReader, tag: String): List<LogicalLine> {
        val lines = mutableListOf<LogicalLine>()
        val prefix = "$tag "
        while (true) {
            val line = reader.readLogicalLine()
            if (line.text.startsWith(prefix, ignoreCase = false)) {
                ensureOk(line.text, tag)
                return lines
            }
            lines += line
        }
    }

    private fun ensureOk(line: String, tag: String) {
        val status = line.removePrefix("$tag ").substringBefore(' ')
        if (!status.equals("OK", ignoreCase = true)) {
            throw IOException("IMAP 认证或命令被服务器拒绝（$status），请检查账号密码或重新授权")
        }
    }

    private fun quote(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun parseListMailboxName(line: String): String? {
        if (!line.startsWith("* LIST", ignoreCase = true) && !line.startsWith("* LSUB", ignoreCase = true)) return null
        val quoted = QUOTED_REGEX.findAll(line).lastOrNull()
        if (quoted != null) {
            return quoted.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
        }
        return line.removePrefix("*").trim().split(Regex("\\s+")).lastOrNull()?.trim('"')
    }

    /** IMAP Modified UTF-7（&XXXX-）解码，兼容服务端直写 UTF-8 的中文邮箱名。 */
    private fun decodeModifiedUtf7(input: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < input.length) {
            if (input[i] == '&') {
                val dash = input.indexOf('-', i + 1)
                if (dash < 0) { sb.append(input[i]); i++; continue }
                if (dash == i + 1) { sb.append('&'); i = dash + 1; continue }
                val base64 = input.substring(i + 1, dash).replace(',', '/')
                val bytes = runCatching { Base64.getDecoder().decode(base64) }.getOrNull()
                if (bytes != null && bytes.size >= 2) {
                    val even = ByteArray(bytes.size / 2 * 2)
                    bytes.copyInto(even, 0, 0, even.size)
                    sb.append(String(even, Charsets.UTF_16BE))
                }
                i = dash + 1
            } else {
                sb.append(input[i])
                i++
            }
        }
        return sb.toString()
    }

    private fun safeReason(e: Exception): String =
        e.message?.take(160) ?: e.javaClass.simpleName

    /** 判断是否为 IP 字面量（IPv4 / IPv6，可带方括号），用于避免把 IP 当 SNI 主机名。 */
    private fun isIpLiteral(host: String): Boolean {
        val value = host.trim().removePrefix("[").removeSuffix("]")
        if (value.contains(':')) return true // IPv6 字面量必然含冒号
        return IPV4_LITERAL.matches(value)
    }

    private class ImapReader(private val input: InputStream) {
        fun readLine(): String {
            val buffer = ByteArrayOutputStream()
            while (true) {
                val byte = input.read()
                if (byte == -1) {
                    if (buffer.size() == 0) throw EOFException("IMAP 连接在读取响应时关闭")
                    break
                }
                if (byte == 10) break // '\n'
                if (byte != 13) buffer.write(byte) // 去掉 '\r'
            }
            return String(buffer.toByteArray(), Charsets.UTF_8)
        }

        fun readBytes(size: Int): ByteArray {
            if (size !in 0..16_777_216) throw IOException("邮件超过 16 MiB，请在邮箱客户端查看")
            val result = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val read = input.read(result, offset, size - offset)
                if (read < 0) throw EOFException("IMAP literal 未读满（需要 $size 字节）")
                offset += read
            }
            return result
        }

        /** 读取一条完整响应；遇到 `{size}\r\n` 时精确捕获 literal 字节区间。 */
        fun readLogicalLine(): LogicalLine {
            val sb = StringBuilder()
            var literalStart = -1
            var literalEnd = -1
            while (true) {
                val line = readLine()
                val marker = LITERAL_MARKER.find(line)
                if (marker != null) {
                    val size = marker.groupValues[1].toIntOrNull() ?: 0
                    sb.append(line.removeRange(marker.range))
                    literalStart = sb.length
                    // 用 ISO-8859-1 无损映射原始字节，交由 MimeMessageParser 按声明的 charset 解码（避免 GBK 等乱码）
                    sb.append(String(readBytes(size), Charsets.ISO_8859_1))
                    literalEnd = sb.length
                    // literal 后的 CRLF 及其续行交给下一轮 readLine() 追加。
                    continue
                }
                sb.append(line)
                return LogicalLine(sb.toString(), literalStart, literalEnd)
            }
        }
    }

    private data class LogicalLine(val text: String, val literalStart: Int, val literalEnd: Int)

    companion object {
        private val IPV4_LITERAL = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")
        private val LITERAL_MARKER = Regex("\\{(\\d+)\\+?\\}\\s*$")
        private val EXISTS_REGEX = Regex("^\\*\\s+(\\d+)\\s+EXISTS\\s*$", RegexOption.IGNORE_CASE)
        private val UID_REGEX = Regex("\\bUID\\s+(\\d+)", RegexOption.IGNORE_CASE)
        private val SEQUENCE_REGEX = Regex("^\\*\\s+(\\d+)")
        private val FLAGS_REGEX = Regex("\\bFLAGS\\s*\\(([^)]*)\\)", RegexOption.IGNORE_CASE)
        private val QUOTED_REGEX = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")
    }
}
