package com.vaultkeep.core

import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.mail.MailFetchResult
import com.vaultkeep.core.mail.MailFolder
import com.vaultkeep.core.mail.MailReadPlan
import com.vaultkeep.core.mail.MailMessage
import com.vaultkeep.core.mail.MailboxAccountConfig
import com.vaultkeep.core.mail.MailboxAuthType
import com.vaultkeep.core.mail.MailboxFetcher
import com.vaultkeep.core.mail.MailboxImporter
import com.vaultkeep.core.mail.MailboxProvider
import com.vaultkeep.core.mail.MimeMessageParser
import com.vaultkeep.core.mail.VerificationCodeExtractor
import com.vaultkeep.core.mail.buildProxy
import com.vaultkeep.core.mail.parseWindowsProxyServer
import com.vaultkeep.core.mail.resolveSystemProxy
import com.vaultkeep.core.mail.windowsProxyOverrideMatches
import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultEntry
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.Charset
import java.nio.file.Path
import java.util.Base64
import java.util.Collections
import java.util.concurrent.TimeUnit

class MailboxEngineTest {

    // ---------------------------------------------------------------------------------------------
    // 1. 批量解析器
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `importer handles OAuth2, IMAP, prefixes, separators, dedup and bare-mailbox warnings`() {
        val bulk = listOf(
            "Outlook: alice@outlook.com----pw1----client-guid----refresh.token",
            "Hotmail: bob@hotmail.com---pw2---cid2---rt2",
            "iCloud: cloud@icloud.com|app-pass",
            "me@gmail.com::gmail-app-pass",
            "work@corp.test----pw4----imap.corp.test----993",
            "shadow@icloud.com\tfirst-pass",
            "SHADOW@ICLOUD.COM----second-pass",
            "solo@icloud.com"
        ).joinToString("\n")

        val result = MailboxImporter.parseBulk(bulk)
        val byEmail = result.accounts.associateBy { it.email.lowercase() }

        assertEquals(6, result.accounts.size)
        assertEquals(MailboxProvider.OUTLOOK, byEmail["alice@outlook.com"]!!.config.provider)
        assertEquals(MailboxAuthType.MICROSOFT_OAUTH2, byEmail["alice@outlook.com"]!!.config.authType)
        assertEquals("client-guid", byEmail["alice@outlook.com"]!!.config.clientId)
        assertEquals("refresh.token", byEmail["alice@outlook.com"]!!.config.refreshToken)
        assertEquals("outlook.office365.com", byEmail["alice@outlook.com"]!!.config.imapHost)

        assertEquals(MailboxProvider.HOTMAIL, byEmail["bob@hotmail.com"]!!.config.provider)
        assertEquals(MailboxProvider.ICLOUD, byEmail["cloud@icloud.com"]!!.config.provider)
        assertEquals("imap.mail.me.com", byEmail["cloud@icloud.com"]!!.config.imapHost)
        assertEquals("imap.gmail.com", byEmail["me@gmail.com"]!!.config.imapHost)

        assertEquals(MailboxAuthType.IMAP_PASSWORD, byEmail["work@corp.test"]!!.config.authType)
        assertEquals("imap.corp.test", byEmail["work@corp.test"]!!.config.imapHost)
        assertEquals(993, byEmail["work@corp.test"]!!.config.imapPort)

        // 批内按小写邮箱去重，保留最后出现的有效行。
        assertEquals(1, result.accounts.count { it.email.equals("shadow@icloud.com", true) })
        assertEquals("second-pass", byEmail["shadow@icloud.com"]!!.password)

        assertTrue(result.warnings.any { it.contains("iCloud") && it.contains("App专用密码") })
        assertTrue(byEmail["solo@icloud.com"] == null)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. 验证码提取
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `extractor ranks contextual codes and filters years times colors and urls`() {
        assertEquals(
            "482913",
            VerificationCodeExtractor.extract("登录验证码", "您的验证码是 482913，请于 5 分钟内输入。").first()
        )
        assertEquals(listOf("4829"), VerificationCodeExtractor.extract("验证码", "验证码：4829"))
        assertEquals("12345678", VerificationCodeExtractor.extract("动态码", "动态码 12345678").first())
        assertEquals("A1B2C3", VerificationCodeExtractor.extract("安全代码", "您的安全代码是 A1B2C3").first())
        assertEquals(
            "998877",
            VerificationCodeExtractor.extract("Login", "Your verification code is 998877").first()
        )

        val noisy = VerificationCodeExtractor.extract(
            "通知",
            "订单 20260101，时间 12:34:56，颜色 #123456，网址 https://x.com/13579246，年份 1998"
        )
        assertTrue(noisy.isEmpty(), "误判过滤失败：$noisy")
    }

    // ---------------------------------------------------------------------------------------------
    // 3. MIME 解析与 HTML 脱敏
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `mime parser decodes RFC2047, base64, quoted-printable, multipart and strips html`() {
        val utf8Subject = Base64.getEncoder().encodeToString("您的验证码".toByteArray(Charsets.UTF_8))
        val gbkSubject = Base64.getEncoder()
            .encodeToString("验证码".toByteArray(Charset.forName("GBK")))
        val bodyBase64 = Base64.getEncoder()
            .encodeToString("验证码是 654321".toByteArray(Charsets.UTF_8))

        val raw = listOf(
            "From: \"Support\" <support@example.com>",
            "To: me@outlook.com, other@example.com",
            "Date: Tue, 15 Nov 1994 08:12:31 GMT",
            "Subject: =?UTF-8?B?$utf8Subject?=",
            "MIME-Version: 1.0",
            "Content-Type: multipart/alternative; boundary=\"BOUND\"",
            "",
            "--BOUND",
            "Content-Type: text/plain; charset=UTF-8",
            "Content-Transfer-Encoding: base64",
            "",
            bodyBase64,
            "--BOUND",
            "Content-Type: text/html; charset=UTF-8",
            "",
            "<html><script>alert(1)</script><body><p>不应出现</p></body></html>",
            "--BOUND--",
            ""
        ).joinToString("\r\n")

        val parsed = MimeMessageParser.parse(raw)
        assertEquals("您的验证码", parsed.subject)
        assertEquals("Support", parsed.fromName)
        assertEquals("support@example.com", parsed.fromAddress)
        assertEquals(2, parsed.toAddresses.size)
        assertTrue(parsed.receivedAtEpochMillis > 0)
        assertEquals("验证码是 654321", parsed.bodyText.trim())

        assertEquals("验证码", MimeMessageParser.decodeRfc2047("=?GBK?B?$gbkSubject?="))

        val qpRaw = listOf(
            "Subject: =?UTF-8?Q?${quotedPrintable("验证码")}?=",
            "Content-Type: text/plain; charset=UTF-8",
            "Content-Transfer-Encoding: quoted-printable",
            "",
            quotedPrintable("验证码是 222222")
        ).joinToString("\r\n")
        val qpParsed = MimeMessageParser.parse(qpRaw)
        assertEquals("验证码", qpParsed.subject)
        assertEquals("验证码是 222222", qpParsed.bodyText.trim())

        val safe = MimeMessageParser.stripHtmlToSafeText(
            "<script>alert(1)</script><p>验证码是 <b>482913</b></p><img src='http://track/x.gif'>"
        )
        assertTrue(safe.contains("482913"))
        assertFalse(safe.contains("alert"))
        assertFalse(safe.contains("track"))
        assertFalse(safe.contains("<"))
    }

    // ---------------------------------------------------------------------------------------------
    // 4. 双通道协调器
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `graph summary and incremental reads fetch only the chosen body on demand`() = runTest {
        val server = LocalHttpServer()
        val row = """"id":"unique","receivedDateTime":"2026-12-14T10:15:00Z","bodyPreview":"验证码 654321""""
        server.handler = { method, path, _, _ ->
            when {
                method == "POST" -> 200 to """{"access_token":"test"}"""
                path.contains("/messages/unique?") -> 200 to """{$row,"body":{"content":"full text"}}"""
                path.contains("filter") -> 200 to """{"value":[]}"""
                else -> 200 to """{"value":[{$row}]}"""
            }
        }
        server.start()
        try {
            val config = MailboxAccountConfig(MailboxProvider.OUTLOOK, MailboxAuthType.MICROSOFT_OAUTH2,
                "test@example.test", clientId = "sample", refreshToken = "fixture")
            val fetcher = MailboxFetcher(testClient(), server.baseUrl, server.baseUrl,
                imapFetcher = { _, _, _, _, _, _, _, _ -> error("Unexpected fallback") })
            val first = fetcher.fetchMessages(config, "", limit = 1, proxyUrl = "direct", plan = MailReadPlan(true))
            assertTrue(first.success, first.errorMessage)
            assertTrue(first.route.contains("Graph 直连"))
            val summary = first.messages.single()
            assertFalse(summary.bodyLoaded)
            assertEquals("654321", summary.verificationCodes.first())
            assertFalse(server.requests.last().path.contains("body%2C", true))
            val next = fetcher.fetchMessages(config, "", limit = 1, proxyUrl = "direct",
                plan = MailReadPlan(true, first.messages))
            assertTrue(server.requests.last().path.contains("filter"))
            assertEquals(summary, next.messages.single())
            val detail = fetcher.fetchMessages(config, "", proxyUrl = "direct", plan = MailReadPlan(detail = summary))
            assertTrue(detail.messages.single().bodyLoaded)
            assertEquals("full text", detail.messages.single().bodyText)
        } finally { server.stop() }
    }

    @Test
    fun `fetcher uses Graph API with token rotation and safe html body`() = runTest {
        val server = LocalHttpServer()
        val graphBody = """{"value":[{"id":"msg-1","subject":"登录验证码","from":{"emailAddress":{"name":"安全中心","address":"security@vaultkeep.com"}},"toRecipients":[{"emailAddress":{"address":"me@outlook.com"}}],"receivedDateTime":"2026-12-14T10:15:00Z","bodyPreview":"验证码是 482913","body":{"contentType":"html","content":"<html><body><script>alert(1)</script><p>验证码是 <b>482913</b></p><img src=\"http://track/x.gif\"></body></html>"},"isRead":false}]}"""
        var imapCalls = 0
        val fetcher = MailboxFetcher(
            client = testClient(),
            tokenBaseUrl = server.baseUrl,
            graphBaseUrl = server.baseUrl,
            imapFetcher = { _, _, _, _, _, _, _, _ -> imapCalls++; emptyList() }
        )
        server.handler = { method, path, body, _ ->
            when {
                path.startsWith("/consumers/oauth2/v2.0/token") && method == "POST" ->
                    200 to """{"access_token":"graph-access","refresh_token":"rotated-rt","token_type":"Bearer"}"""

                path.startsWith("/v1.0/me/mailFolders/inbox/messages") && method == "GET" -> 200 to graphBody
                else -> 404 to "{}"
            }
        }
        server.start()
        try {
            val config = MailboxAccountConfig(
                provider = MailboxProvider.OUTLOOK,
                authType = MailboxAuthType.MICROSOFT_OAUTH2,
                email = "me@outlook.com",
                clientId = "client-1",
                refreshToken = "original-rt"
            )
            val result = fetcher.fetchMessages(config, "unused-password")

            assertTrue(result.success, result.errorMessage)
            assertTrue(result.usedChannel.contains("Graph"), result.usedChannel)
            assertEquals("rotated-rt", result.updatedRefreshToken)
            assertEquals(0, imapCalls)
            assertEquals(1, result.messages.size)

            val message = result.messages.first()
            assertEquals("登录验证码", message.subject)
            assertTrue(message.bodyText.contains("482913"))
            assertFalse(message.bodyText.contains("alert"))
            assertFalse(message.bodyText.contains("track"))
            assertEquals(listOf("482913"), message.verificationCodes)
            assertTrue(message.hasVerificationCode)
            assertFalse(message.isRead)
            assertTrue(server.requests.any { it.body.contains("Mail.Read") })
        } finally {
            server.stop()
        }
    }

    @Test
    fun `fetcher falls back to IMAPS XOAUTH2 on invalid scope`() = runTest {
        val server = LocalHttpServer()
        data class Captured(
            val host: String, val port: Int, val email: String,
            val secret: String, val useOAuth2: Boolean, val folder: MailFolder
        )
        var captured: Captured? = null
        val fakeMessage = MailMessage(
            id = "imap-1",
            folder = MailFolder.INBOX,
            subject = "验证码邮件",
            fromName = "",
            fromAddress = "noreply@example.com",
            toAddresses = listOf("me@outlook.com"),
            receivedAtEpochMillis = 1L,
            receivedAtText = "2026-12-14 10:00:00",
            snippet = "您的验证码是 135790",
            bodyText = "您的验证码是 135790",
            verificationCodes = emptyList(),
            hasVerificationCode = false
        )
        val fetcher = MailboxFetcher(
            client = testClient(),
            tokenBaseUrl = server.baseUrl,
            graphBaseUrl = server.baseUrl,
            imapFetcher = { host, port, email, secret, useOAuth2, folder, _, _ ->
                captured = Captured(host, port, email, secret, useOAuth2, folder)
                listOf(fakeMessage)
            }
        )
        server.handler = { method, path, body, _ ->
            if (method == "POST" && path.contains("/token")) {
                if (body.contains("IMAP.AccessAsUser.All")) {
                    200 to """{"access_token":"imap-access","refresh_token":"new-rt"}"""
                } else {
                    400 to """{"error":"invalid_scope","error_description":"Graph scope not allowed"}"""
                }
            } else 404 to "{}"
        }
        server.start()
        try {
            val config = MailboxAccountConfig(
                provider = MailboxProvider.OUTLOOK,
                authType = MailboxAuthType.MICROSOFT_OAUTH2,
                email = "me@outlook.com",
                clientId = "cid",
                refreshToken = "old-rt",
                imapHost = "outlook.office365.com"
            )
            val result = fetcher.fetchMessages(config, "pw")

            assertTrue(result.success, result.errorMessage)
            assertTrue(result.usedChannel.contains("IMAPS"), result.usedChannel)
            assertEquals("imap-access", captured!!.secret)
            assertTrue(captured!!.useOAuth2)
            assertEquals("new-rt", result.updatedRefreshToken)
            assertEquals(listOf("135790"), result.messages.first().verificationCodes)
            assertFalse(server.requests.any { it.path.contains("/v1.0/") })
        } finally {
            server.stop()
        }
    }

    @Test
    fun `fetcher filters by alias and never leaks password or refresh token`() = runTest {
        val server = LocalHttpServer()
        val graphBody = """{"value":[{"id":"1","subject":"s1","toRecipients":[{"emailAddress":{"address":"alias@vaultkeep.com"}}],"body":{"contentType":"text","content":"code 111111"},"receivedDateTime":"2026-12-14T10:00:00Z"},{"id":"2","subject":"s2","toRecipients":[{"emailAddress":{"address":"other@example.com"}}],"body":{"contentType":"text","content":"code 222222"},"receivedDateTime":"2026-12-14T11:00:00Z"}]}"""
        val fetcher = MailboxFetcher(
            client = testClient(),
            tokenBaseUrl = server.baseUrl,
            graphBaseUrl = server.baseUrl,
            imapFetcher = { _, _, _, _, _, _, _, _ -> emptyList() }
        )
        server.handler = { method, path, body, _ ->
            when {
                path.startsWith("/consumers/oauth2/v2.0/token") && method == "POST" ->
                    200 to """{"access_token":"graph-access","refresh_token":"rt-keep"}"""

                path.startsWith("/v1.0/me/mailFolders/inbox/messages") && method == "GET" -> 200 to graphBody
                else -> 404 to "{}"
            }
        }
        server.start()
        try {
            val config = MailboxAccountConfig(
                provider = MailboxProvider.OUTLOOK,
                authType = MailboxAuthType.MICROSOFT_OAUTH2,
                email = "me@outlook.com",
                clientId = "cid",
                refreshToken = "rt-keep",
                aliasFilter = "alias@"
            )
            val filtered = fetcher.fetchMessages(config, "pw")
            assertTrue(filtered.success, filtered.errorMessage)
            assertEquals(1, filtered.messages.size)
            assertTrue(filtered.messages.first().toAddresses.any { it.contains("alias@", true) })

            // 令牌端点回显密钥时，错误信息必须脱敏。
            server.handler = { method, path, body, _ ->
                if (method == "POST" && path.contains("/token")) {
                    400 to """{"error":"invalid_client","error_description":"refresh_token secret-rt-xyz rejected"}"""
                } else 404 to "{}"
            }
            val failed: MailFetchResult = fetcher.fetchMessages(
                config.copy(refreshToken = "secret-rt-xyz"),
                "super-secret-password"
            )
            assertFalse(failed.success)
            val message = failed.errorMessage.orEmpty()
            assertFalse(message.contains("secret-rt-xyz"), message)
            assertFalse(message.contains("super-secret-password"), message)
            assertTrue(message.contains("***"), message)
        } finally {
            server.stop()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4.5 代理解析与自动直连回退
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `windows proxy server parses bare http https and socks formats`() {
        val bare = parseWindowsProxyServer("127.0.0.1:7890")!!
        assertEquals(Proxy.Type.HTTP, bare.type())
        assertEquals(7890, (bare.address() as InetSocketAddress).port)

        // https 优先于 http；均按 HTTP 代理处理
        val combined = parseWindowsProxyServer("http=127.0.0.1:7890;https=127.0.0.1:7891")!!
        assertEquals(Proxy.Type.HTTP, combined.type())
        assertEquals(7891, (combined.address() as InetSocketAddress).port)

        val socks = parseWindowsProxyServer("socks=127.0.0.1:7891")!!
        assertEquals(Proxy.Type.SOCKS, socks.type())
        assertEquals(7891, (socks.address() as InetSocketAddress).port)

        val socksDefaultPort = parseWindowsProxyServer("socks=127.0.0.1")!!
        assertEquals(Proxy.Type.SOCKS, socksDefaultPort.type())
        assertEquals(1080, (socksDefaultPort.address() as InetSocketAddress).port)

        assertEquals(null, parseWindowsProxyServer("   "))
        assertEquals(null, parseWindowsProxyServer("http=;https="))
    }

    @Test
    fun `windows proxy override matches local wildcard suffix and exact hosts`() {
        val override = "<local>;*.internal.test;legacy.example.com"
        assertTrue(windowsProxyOverrideMatches("localhost", override))
        assertTrue(windowsProxyOverrideMatches("MYPC", override))
        assertTrue(windowsProxyOverrideMatches("api.internal.test", override))
        assertTrue(windowsProxyOverrideMatches("internal.test", override))
        assertTrue(windowsProxyOverrideMatches("legacy.example.com:443", override))
        assertFalse(windowsProxyOverrideMatches("public.example.org", override))
        assertTrue(windowsProxyOverrideMatches("anything.example.org", "*"))
    }

    @Test
    fun `explicit direct or none forces no proxy and loopback ignores host settings`() {
        assertEquals(Proxy.Type.DIRECT, buildProxy("direct").type())
        assertEquals(Proxy.Type.DIRECT, buildProxy("  DIRECT  ").type())
        assertEquals(Proxy.Type.DIRECT, buildProxy("none").type())
        assertEquals(Proxy.Type.HTTP, buildProxy("http://127.0.0.1:7890").type())
        assertEquals(Proxy.Type.SOCKS, buildProxy("socks5://127.0.0.1:1080").type())

        // 本地回环目标一律直连，离线单测不受宿主机代理环境变量影响。
        assertEquals(null, resolveSystemProxy("127.0.0.1", 993))
        assertEquals(null, resolveSystemProxy("localhost", 443))
        assertEquals(null, resolveSystemProxy("::1", 443))
    }

    @Test
    fun `auto proxy handshake failure falls back to direct once`() = runTest {
        var attempts = 0
        var resolverCalls = 0
        val fakeMessage = MailMessage(
            id = "imap-1",
            folder = MailFolder.INBOX,
            subject = "验证码邮件",
            fromName = "",
            fromAddress = "noreply@example.com",
            toAddresses = listOf("me@example.com"),
            receivedAtEpochMillis = 1L,
            receivedAtText = "2026-12-14 10:00:00",
            snippet = "验证码 135790",
            bodyText = "验证码 135790",
            verificationCodes = listOf("135790"),
            hasVerificationCode = true,
            isRead = false
        )
        val autoProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 9))
        val fetcher = MailboxFetcher(
            client = testClient(),
            imapFetcher = { _, _, _, _, _, _, _, usedProxy ->
                attempts++
                if (usedProxy != null && usedProxy.type() != Proxy.Type.DIRECT) {
                    throw SocketException("Remote host terminated the handshake")
                }
                listOf(fakeMessage)
            },
            systemProxyResolver = { _, _ ->
                resolverCalls++
                autoProxy
            }
        )
        val config = MailboxAccountConfig(
            provider = MailboxProvider.GENERIC_IMAP,
            authType = MailboxAuthType.IMAP_PASSWORD,
            email = "me@example.com",
            imapHost = "imap.example.com"
        )

        val result = fetcher.fetchMessages(config, "pw")
        assertTrue(result.success, result.errorMessage)
        assertEquals(2, attempts)
        assertTrue(result.route.contains("回退直连"))
        assertEquals(1, resolverCalls)
        assertEquals("IMAPS LOGIN", result.usedChannel)

        // 显式 direct：不探测系统代理，也不做直连重试。
        attempts = 0
        resolverCalls = 0
        val directResult = fetcher.fetchMessages(config, "pw", proxyUrl = "direct")
        assertTrue(directResult.success, directResult.errorMessage)
        assertEquals(1, attempts)
        assertEquals(0, resolverCalls)
    }

    @Test
    fun `mailbox export line and bulk export round trip cleanly through parseBulk`() {
        val outlookCfg = MailboxAccountConfig(
            provider = MailboxProvider.OUTLOOK,
            authType = MailboxAuthType.MICROSOFT_OAUTH2,
            email = "sample.user@outlook.com",
            clientId = "9e5f94bc-e8a4-4e73-b8be-63364c29d753",
            refreshToken = "M.C512_BL2.0.U.-CsSampleRefreshToken987654321"
        )
        val icloudCfg = MailboxAccountConfig(
            provider = MailboxProvider.ICLOUD,
            authType = MailboxAuthType.IMAP_PASSWORD,
            email = "demo@icloud.com",
            imapHost = "imap.mail.me.com",
            imapPort = 993
        )
        val customCfg = MailboxAccountConfig(
            provider = MailboxProvider.GENERIC_IMAP,
            authType = MailboxAuthType.IMAP_PASSWORD,
            email = "ops@corp.internal",
            imapHost = "imap.corp.internal",
            imapPort = 1993
        )

        val outlookLine = MailboxImporter.formatExportLine(outlookCfg.email, "Pass#1234", outlookCfg)
        assertEquals(
            "sample.user@outlook.com----Pass#1234----9e5f94bc-e8a4-4e73-b8be-63364c29d753----M.C512_BL2.0.U.-CsSampleRefreshToken987654321",
            outlookLine
        )
        val icloudLine = MailboxImporter.formatExportLine(icloudCfg.email, "abcd-efgh-ijkl-mnop", icloudCfg)
        assertEquals("demo@icloud.com----abcd-efgh-ijkl-mnop", icloudLine)
        val customLine = MailboxImporter.formatExportLine(customCfg.email, "CorpPass!9", customCfg)
        assertEquals("ops@corp.internal----CorpPass!9----imap.corp.internal----1993", customLine)

        // 导出的多行文本必须能够被 parseBulk 无损重新解析回来
        val reparsed = MailboxImporter.parseBulk(listOf(outlookLine, icloudLine, customLine).joinToString("\n"))
        assertEquals(3, reparsed.accounts.size)
        assertTrue(reparsed.warnings.isEmpty())
        assertEquals("Pass#1234", reparsed.accounts[0].password)
        assertEquals(outlookCfg.clientId, reparsed.accounts[0].config.clientId)
        assertEquals(outlookCfg.refreshToken, reparsed.accounts[0].config.refreshToken)
        assertEquals("abcd-efgh-ijkl-mnop", reparsed.accounts[1].password)
        assertEquals(MailboxProvider.ICLOUD, reparsed.accounts[1].config.provider)
        assertEquals("imap.corp.internal", reparsed.accounts[2].config.imapHost)
        assertEquals(1993, reparsed.accounts[2].config.imapPort)

        // 脱敏预览绝不泄露明文密码或 Refresh Token
        val masked = MailboxImporter.formatMaskedExportLine(outlookCfg.email, "Pass#1234", outlookCfg)
        assertFalse(masked.contains("Pass#1234"))
        assertFalse(masked.contains(outlookCfg.refreshToken))
        assertTrue(masked.contains("sample.user@outlook.com"))
        assertTrue(masked.contains(outlookCfg.clientId))
    }

    // ---------------------------------------------------------------------------------------------
    // 5. KDBX 闭环
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `mailbox config survives KDBX encrypt decrypt roundtrip`(@TempDir tempDir: Path) = runTest {
        val repo = KdbxVaultRepository(
            argon2MemoryBytes = 1024UL * 1024UL,
            argon2Iterations = 2UL,
            argon2Parallelism = 1U
        )
        val credentials = VaultCredentials("MailVault#2026")
        val base = repo.createNewVault("邮箱库")
        val config = MailboxAccountConfig(
            provider = MailboxProvider.OUTLOOK,
            authType = MailboxAuthType.MICROSOFT_OAUTH2,
            email = "me@outlook.com",
            clientId = "cid",
            refreshToken = "rt-keep",
            imapHost = "outlook.office365.com",
            imapPort = 993,
            preferredProtocol = "AUTO",
            aliasFilter = "alias@"
        )
        val entry = VaultEntry(
            groupUuid = base.rootGroupUuid,
            title = "Outlook 邮箱",
            username = "me@outlook.com",
            password = "app-password-plain",
            customFields = mapOf(
                VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG to EntryExtensions.encodeMailboxConfig(config)
            )
        )
        assertTrue(entry.isMailboxAccount)

        val file = File(tempDir.toFile(), "mail.kdbx")
        repo.saveToFile(file, base.copy(entries = listOf(entry)), credentials)

        val loadedEntry = repo.loadFromFile(file, credentials).entries.single()
        assertTrue(loadedEntry.isMailboxAccount)
        assertEquals(config, EntryExtensions.parseMailboxConfig(loadedEntry))
    }

    // ---------------------------------------------------------------------------------------------
    // 测试工具
    // ---------------------------------------------------------------------------------------------

    private fun quotedPrintable(text: String, charset: Charset = Charsets.UTF_8): String =
        text.toByteArray(charset).joinToString("") { "=%02X".format(it.toInt() and 0xFF) }

    private fun testClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private data class RecordedRequest(
        val method: String,
        val path: String,
        val body: String,
        val authorization: String
    )

    /** 内置本地 HTTP 服务器（ServerSocket），使 Graph / 令牌端点可在无外网环境下测试。 */
    private class LocalHttpServer {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int = serverSocket.localPort
        val baseUrl: String = "http://127.0.0.1:$port"
        val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())

        @Volatile
        var handler: (method: String, path: String, body: String, auth: String) -> Pair<Int, String> =
            { _, _, _, _ -> 404 to "{}" }

        @Volatile
        private var running = true

        private val thread = Thread {
            while (running && !serverSocket.isClosed) {
                try {
                    handle(serverSocket.accept())
                } catch (_: Exception) {
                    // 停止时关闭 ServerSocket 属预期异常。
                }
            }
        }.apply { isDaemon = true }

        fun start() { thread.start() }

        fun stop() {
            running = false
            runCatching { serverSocket.close() }
            thread.join(2_000)
        }

        private fun handle(socket: Socket) {
            socket.use { s ->
                s.soTimeout = 5_000
                val input = s.getInputStream()
                val requestLine = readLine(input) ?: return
                val first = requestLine.split(" ")
                val method = first.getOrNull(0).orEmpty()
                val path = first.getOrNull(1).orEmpty()
                var contentLength = 0
                var authorization = ""
                while (true) {
                    val header = readLine(input) ?: break
                    if (header.isEmpty()) break
                    val lower = header.lowercase()
                    when {
                        lower.startsWith("content-length:") ->
                            contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
                        lower.startsWith("authorization:") ->
                            authorization = header.substringAfter(':').trim()
                    }
                }
                val bodyBytes = ByteArray(contentLength)
                var offset = 0
                while (offset < contentLength) {
                    val read = input.read(bodyBytes, offset, contentLength - offset)
                    if (read < 0) break
                    offset += read
                }
                val body = String(bodyBytes, 0, offset, Charsets.UTF_8)
                requests += RecordedRequest(method, path, body, authorization)

                val (status, responseBody) = try {
                    handler(method, path, body, authorization)
                } catch (_: Exception) {
                    500 to "{}"
                }
                val bytes = responseBody.toByteArray(Charsets.UTF_8)
                val reason = when (status) {
                    200 -> "OK"
                    400 -> "Bad Request"
                    403 -> "Forbidden"
                    else -> "Error"
                }
                val out = BufferedOutputStream(s.getOutputStream())
                out.write(
                    (
                        "HTTP/1.1 $status $reason\r\n" +
                            "Content-Type: application/json; charset=utf-8\r\n" +
                            "Content-Length: ${bytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(Charsets.ISO_8859_1)
                )
                out.write(bytes)
                out.flush()
            }
        }

        /** 逐字节读取，避免 BufferedReader 预读并吞掉请求体。 */
        private fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val byte = input.read()
                if (byte == -1) return if (sb.isEmpty()) null else sb.toString()
                if (byte == 10) return sb.toString()
                if (byte != 13) sb.append(byte.toChar())
            }
        }
    }
}
