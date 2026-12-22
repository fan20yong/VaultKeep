package com.vaultkeep.app

import com.vaultkeep.app.platform.InMemorySessionVault as Session
import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.core.audit.SecurityAuditor
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.mail.MailFolder
import com.vaultkeep.core.mail.MailMessage
import com.vaultkeep.core.mail.MailboxAccountConfig
import com.vaultkeep.core.mail.MailboxAuthType
import com.vaultkeep.core.mail.MailboxFetcher
import com.vaultkeep.core.mail.MailboxProvider
import com.vaultkeep.core.model.EntryExtensions
import com.vaultkeep.core.model.SecurityIssueType
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultEntry
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * 2.1.0 邮箱取件端到端集成测试：覆盖 KDBX 原子导入、大小写去重、注入假取件器后的
 * 验证码提取/令牌轮换回写、锁库后敏感缓存彻底清空与陈旧回调丢弃、安全体检兼容。
 */
class VaultKeep210MailboxTest {
    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val creds = VaultCredentials("mailbox-210-fixture")
    private lateinit var app: VaultAppController
    private lateinit var vaultFile: File
    private val clipboard = Collections.synchronizedList(mutableListOf<Pair<String, String>>())

    private fun edt(action: () -> Unit) {
        SwingUtilities.invokeAndWait { action() }
    }

    private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (predicate()) return true
            edt { }
            Thread.sleep(20)
        }
        return predicate()
    }

    private fun fakePlatform(dir: Path): PlatformBridge =
        Proxy.newProxyInstance(
            PlatformBridge::class.java.classLoader,
            arrayOf(PlatformBridge::class.java)
        ) { _, method, args ->
            when (method.name) {
                "defaultAppDataDir" -> dir.toFile()
                "getPlatformName" -> "mailbox-test"
                "protectLocalSecret", "unprotectLocalSecret" -> args!![0]
                "isDesktop", "getIsDesktop", "getSupportsBiometric", "hasSavedBiometricUnlock" -> false
                "clearClipboardNow" -> null
                "copyToClipboard" -> {
                    clipboard += (args!![0] as String) to (args[1] as String)
                    null
                }
                else -> error("unexpected test platform operation: ${method.name}")
            }
        } as PlatformBridge

    private fun setup(dir: Path) {
        vaultFile = dir.resolve("mailbox210.kdbx").toFile()
        repo.saveToFile(vaultFile, repo.createNewVault("邮箱测试库"), creds)
        clipboard.clear()
        edt { app = VaultAppController(fakePlatform(dir)) }
        edt {
            app.selectVaultFile(vaultFile)
            app.unlockVault(creds.masterPassword)
        }
        assertTrue(waitUntil(20_000) { var ok = false; edt { ok = app.isUnlocked && !app.isBusy }; ok }, "fixture unlock")
    }

    @AfterEach
    fun finish() {
        if (::app.isInitialized) edt { app.lockVault() }
        Session.clear()
        Session.setIdleLockCheckHook(null)
        Session.setExternalUnlockListener(null)
        Session.setExternalMutationListener(null)
        Session.setForegroundResumeHook(null)
    }

    private fun importAndWait(raw: String): Triple<Int, Int, List<String>> {
        var result: Triple<Int, Int, List<String>>? = null
        edt { app.importMailboxBulk(raw) { i, u, w -> result = Triple(i, u, w) } }
        check(waitUntil(20_000) { result != null }) { "bulk import did not complete" }
        return result!!
    }

    @Test
    fun `bulk import persists outlook oauth2 and icloud app password warning to kdbx`(@TempDir dir: Path) {
        setup(dir)
        val raw = listOf(
            "Outlook: alice@outlook.com----pw-1----client-guid----refresh-token-1",
            "iCloud: cloud@icloud.com----app-specific-pass",
            "solo@icloud.com"
        ).joinToString("\n")

        val result = importAndWait(raw)
        assertEquals(2, result.first)
        assertEquals(0, result.second)
        assertTrue(result.third.any { it.contains("裸地址") || it.contains("App专用密码") }, result.third.toString())

        val reloaded = repo.loadFromFile(vaultFile, creds)
        val mailEntries = reloaded.activeEntries().filter { it.isMailboxAccount }
        assertEquals(2, mailEntries.size)

        val alice = mailEntries.first { it.username.equals("alice@outlook.com", ignoreCase = true) }
        assertEquals("pw-1", alice.password)
        val aliceConfig = EntryExtensions.parseMailboxConfig(alice)!!
        assertEquals(MailboxProvider.OUTLOOK, aliceConfig.provider)
        assertEquals(MailboxAuthType.MICROSOFT_OAUTH2, aliceConfig.authType)
        assertEquals("client-guid", aliceConfig.clientId)
        assertEquals("refresh-token-1", aliceConfig.refreshToken)

        val cloud = mailEntries.first { it.username.equals("cloud@icloud.com", ignoreCase = true) }
        assertEquals("app-specific-pass", cloud.password)
        val cloudConfig = EntryExtensions.parseMailboxConfig(cloud)!!
        assertEquals(MailboxProvider.ICLOUD, cloudConfig.provider)
        assertEquals("imap.mail.me.com", cloudConfig.imapHost)
        assertEquals(MailboxAuthType.IMAP_PASSWORD, cloudConfig.authType)
    }

    @Test
    fun `repeat import with different case updates existing entry without duplicate`(@TempDir dir: Path) {
        setup(dir)
        importAndWait("Outlook: Alice@Outlook.com----pw-1----cid----rt-1")

        val second = importAndWait("OUTLOOK: ALICE@OUTLOOK.COM----pw-2----cid----rt-2")
        assertEquals(0, second.first, "no new entry expected")
        assertEquals(1, second.second, "existing entry should be updated once")

        val reloaded = repo.loadFromFile(vaultFile, creds)
        val mailEntries = reloaded.activeEntries().filter { it.isMailboxAccount }
        assertEquals(1, mailEntries.size)
        val updated = mailEntries.single()
        assertEquals("pw-2", updated.password)
        assertEquals("rt-2", EntryExtensions.parseMailboxConfig(updated)!!.refreshToken)
        assertTrue(updated.history.isNotEmpty(), "history must be retained on update")
    }

    @Test
    fun `injected fetcher extracts code copies secret and writes rotated refresh token back`(@TempDir dir: Path) {
        setup(dir)
        importAndWait("Outlook: alice@outlook.com----pw-1----cid----refresh-old")
        val uuid = app.mailboxEntries.single().uuid

        val server = LocalHttpServer()
        server.handler = { method, path ->
            when {
                method == "POST" && path.startsWith("/consumers/oauth2/v2.0/token") ->
                    200 to """{"access_token":"access-1","refresh_token":"refresh-rotated"}"""

                method == "GET" && path.startsWith("/v1.0/me/mailFolders/inbox/messages") ->
                    200 to """{"value":[{"id":"m1","subject":"登录验证码","from":{"emailAddress":{"name":"VaultKeep","address":"no-reply@example.com"}},"toRecipients":[{"emailAddress":{"address":"alice@outlook.com"}}],"receivedDateTime":"2026-12-14T10:00:00Z","bodyPreview":"您的验证码是 482913","body":{"contentType":"text","content":"您的验证码是 482913，请于 5 分钟内输入。"},"isRead":true}]}"""

                else -> 404 to "{}"
            }
        }
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val fakeFetcher = MailboxFetcher(
                client = client,
                tokenBaseUrl = server.baseUrl,
                graphBaseUrl = server.baseUrl
            )
            edt {
                app.mailboxFetcherFactory = { fakeFetcher }
                app.fetchMailboxMessages(uuid)
            }
            assertTrue(
                waitUntil(20_000) {
                    var ok = false
                    edt { ok = app.fetchingMailboxUuid == null && app.mailboxMessagesByUuid[uuid]?.isNotEmpty() == true }
                    ok
                },
                "fetch did not finish"
            )

            val messages = app.mailboxMessagesByUuid[uuid].orEmpty()
            assertEquals(1, messages.size)
            assertTrue(messages.single().hasVerificationCode)
            assertTrue(messages.single().verificationCodes.contains("482913"), messages.single().verificationCodes.toString())
            assertEquals("Microsoft Graph API", app.mailboxChannelByUuid[uuid])

            edt { app.copyMailboxVerificationCode("482913") }
            assertTrue(
                clipboard.any { it.first == "邮箱验证码" && it.second == "482913" },
                "copySecret must be invoked through the sensitive clipboard channel: $clipboard"
            )

            assertTrue(
                waitUntil(20_000) {
                    var ok = false
                    edt {
                        val entry = app.vaultData?.activeEntries()?.firstOrNull { it.isMailboxAccount }
                        ok = !app.isBusy &&
                            entry?.let { EntryExtensions.parseMailboxConfig(it)?.refreshToken } == "refresh-rotated"
                    }
                    ok
                },
                "rotated refresh token was not persisted in memory"
            )
            val persisted = repo.loadFromFile(vaultFile, creds).activeEntries().first { it.isMailboxAccount }
            assertEquals("refresh-rotated", EntryExtensions.parseMailboxConfig(persisted)!!.refreshToken)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `slow graph response cannot replace a newer list or rotated token`(@TempDir dir: Path) {
        setup(dir)
        importAndWait("Outlook: test@outlook.com----pw----cid----rt-initial")
        val uuid = app.mailboxEntries.single().uuid
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fun fixture(version: String) = LocalHttpServer().apply {
            handler = { method, _ ->
                if (method == "POST") {
                    200 to """{"access_token":"access","refresh_token":"rt-$version"}"""
                } else {
                    if (version == "old") {
                        entered.countDown()
                        release.await(10, TimeUnit.SECONDS)
                    }
                    200 to """{"value":[{"id":"$version","subject":"$version","bodyPreview":"preview"}]}"""
                }
            }
            start()
        }
        val slow = fixture("old")
        val fast = fixture("new")
        fun fetch(server: LocalHttpServer) = edt {
            app.mailboxFetcherFactory = { MailboxFetcher(testClient(), server.baseUrl, server.baseUrl,
                imapFetcher = { _, _, _, _, _, _, _, _ -> error("Unexpected fallback") },
                systemProxyResolver = { _, _ -> null }) }
            app.fetchMailboxMessages(uuid)
        }
        try {
            fetch(slow)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            fetch(fast)
            assertTrue(waitUntil(5_000) {
                var complete = false
                edt { complete = app.mailboxMessagesByUuid[uuid]?.singleOrNull()?.id == "new" && !app.isBusy &&
                    EntryExtensions.parseMailboxConfig(app.mailboxEntries.single())?.refreshToken == "rt-new" }
                complete
            })
            release.countDown()
            assertFalse(waitUntil(500) { app.mailboxMessagesByUuid[uuid]?.singleOrNull()?.id == "old" })
            val saved = repo.loadFromFile(vaultFile, creds).activeEntries().single { it.uuid == uuid }
            assertEquals("rt-new", EntryExtensions.parseMailboxConfig(saved)?.refreshToken)
        } finally {
            release.countDown()
            fast.stop()
            slow.stop()
        }
    }

    @Test
    fun `newer mailbox request and explicit clear both invalidate earlier reads`(@TempDir dir: Path) {
        setup(dir)
        importAndWait("iCloud: test@icloud.com----app-pass")
        val uuid = app.mailboxEntries.single().uuid
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        edt {
            app.mailboxFetcherFactory = {
                MailboxFetcher(imapFetcher = { _, _, _, _, _, folder, limit, _ ->
                    if (limit == 1) {
                        entered.countDown()
                        release.await(10, TimeUnit.SECONDS)
                        returned.countDown()
                    }
                    listOf(MailMessage("mail-$limit", folder, "test", "", "", emptyList(),
                        System.currentTimeMillis(), "", "", "", emptyList(), false))
                }, systemProxyResolver = { _, _ -> null })
            }
            app.fetchMailboxMessages(uuid, limit = 1)
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        edt { app.fetchMailboxMessages(uuid, limit = 2) }
        assertTrue(waitUntil(5_000) {
            var done = false
            edt { done = app.fetchingMailboxUuid == null && app.mailboxMessagesByUuid[uuid]?.singleOrNull()?.id == "mail-2" }
            done
        })
        release.countDown()
        assertTrue(returned.await(5, TimeUnit.SECONDS))
        assertFalse(waitUntil(350) { app.mailboxMessagesByUuid[uuid]?.singleOrNull()?.id == "mail-1" })
        edt {
            app.fetchMailboxMessages(uuid, limit = 3)
            app.clearMailboxCache(uuid)
        }
        assertFalse(waitUntil(350) { uuid in app.mailboxMessagesByUuid })
        edt { assertFalse(uuid in app.fetchingMailboxUuids) }
    }

    @Test
    fun `lockVault clears all mail caches and discards late fetch result`(@TempDir dir: Path) {
        setup(dir)
        importAndWait("iCloud: cloud@icloud.com----app-pass")
        val uuid = app.mailboxEntries.single().uuid

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockingFetcher = MailboxFetcher(
            client = testClient(),
            imapFetcher = { _, _, _, _, _, _, _, _ ->
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                listOf(
                    MailMessage(
                        id = "late",
                        folder = MailFolder.INBOX,
                        subject = "迟到的验证码",
                        fromName = "Late",
                        fromAddress = "late@example.com",
                        toAddresses = listOf("cloud@icloud.com"),
                        receivedAtEpochMillis = System.currentTimeMillis(),
                        receivedAtText = "2026-12-14 10:00:00",
                        snippet = "验证码 999999",
                        bodyText = "验证码 999999",
                        verificationCodes = listOf("999999"),
                        hasVerificationCode = true
                    )
                )
            }
        )
        edt {
            app.mailboxFetcherFactory = { blockingFetcher }
            app.fetchMailboxMessages(uuid)
        }
        assertTrue(started.await(10, TimeUnit.SECONDS), "fetcher was not invoked")
        assertTrue(waitUntil(5_000) { var ok = false; edt { ok = app.fetchingMailboxUuid == uuid }; ok })

        edt { app.lockVault() }
        release.countDown()
        waitUntil(2_000) { false } // 冲刷主线程队列，给在途回调充分机会回流

        edt {
            assertTrue(app.mailboxMessagesByUuid.isEmpty(), "messages must be cleared")
            assertTrue(app.mailboxChannelByUuid.isEmpty(), "channel must be cleared")
            assertTrue(app.mailboxErrorByUuid.isEmpty(), "errors must be cleared")
            assertTrue(app.mailboxLastFetchedAtByUuid.isEmpty(), "timestamps must be cleared")
            assertTrue(app.lastMailboxImportWarnings.isEmpty(), "warnings must be cleared")
            assertNull(app.fetchingMailboxUuid, "fetching flag must be cleared")
            assertNull(app.selectedMailboxUuid, "selected mailbox must be cleared")
            assertFalse(app.isUnlocked)
        }
    }

    @Test
    fun `security auditor does not flag microsoft oauth2 mailbox with empty login password`() {
        val base = repo.createNewVault("审计库")
        val config = MailboxAccountConfig(
            provider = MailboxProvider.OUTLOOK,
            authType = MailboxAuthType.MICROSOFT_OAUTH2,
            email = "oauth@outlook.com",
            clientId = "cid",
            refreshToken = "rt"
        )
        val mailboxEntry = VaultEntry(
            groupUuid = base.rootGroupUuid,
            title = "oauth@outlook.com",
            username = "oauth@outlook.com",
            password = "",
            customFields = mapOf(VaultEntry.CUSTOM_FIELD_MAILBOX_CONFIG to EntryExtensions.encodeMailboxConfig(config))
        )
        val plainEmpty = VaultEntry(
            groupUuid = base.rootGroupUuid,
            title = "空密码账号",
            username = "user",
            password = ""
        )
        val report = SecurityAuditor.analyze(base.copy(entries = listOf(mailboxEntry, plainEmpty)))

        assertFalse(
            report.issues.any {
                it.entryUuid == mailboxEntry.uuid && it.type == SecurityIssueType.EMPTY_PASSWORD
            },
            "OAuth2 mailbox with empty login password must not be flagged"
        )
        assertTrue(
            report.issues.any {
                it.entryUuid == plainEmpty.uuid && it.type == SecurityIssueType.EMPTY_PASSWORD
            },
            "ordinary empty password must still be flagged"
        )
        assertNotNull(report)
    }

    @Test
    fun `encrypted mail cache survives lock and unlock without plaintext on disk`(@TempDir dir: Path) {
        val b64 = java.util.Base64.getEncoder()
        val b64Dec = java.util.Base64.getDecoder()
        val encBridge = Proxy.newProxyInstance(
            PlatformBridge::class.java.classLoader,
            arrayOf(PlatformBridge::class.java)
        ) { _, method, args ->
            when (method.name) {
                "defaultAppDataDir" -> dir.toFile()
                "getPlatformName" -> "mailbox-cache-test"
                "protectLocalSecret" -> {
                    val raw = args!![0] as String
                    if (raw.isEmpty() || raw.startsWith("enc:v1:")) raw
                    else "enc:v1:" + b64.encodeToString(raw.toByteArray(Charsets.UTF_8))
                }
                "unprotectLocalSecret" -> {
                    val stored = args!![0] as String
                    if (stored.startsWith("enc:v1:")) String(b64Dec.decode(stored.removePrefix("enc:v1:")), Charsets.UTF_8)
                    else stored
                }
                "isDesktop", "getIsDesktop", "getSupportsBiometric", "hasSavedBiometricUnlock" -> false
                "clearClipboardNow" -> null
                "copyToClipboard" -> null
                else -> error("unexpected test platform operation: ${method.name}")
            }
        } as PlatformBridge

        vaultFile = dir.resolve("mailbox210_cache.kdbx").toFile()
        repo.saveToFile(vaultFile, repo.createNewVault("缓存测试库"), creds)
        edt { app = VaultAppController(encBridge) }
        edt {
            app.selectVaultFile(vaultFile)
            app.unlockVault(creds.masterPassword)
        }
        assertTrue(waitUntil(20_000) { var ok = false; edt { ok = app.isUnlocked && !app.isBusy }; ok })
        importAndWait("iCloud: cache@icloud.com----app-secret")
        val uuid = app.mailboxEntries.single().uuid

        app.mailboxFetcherFactory = {
            MailboxFetcher(
                client = testClient(),
                imapFetcher = { _, _, _, _, _, folder, _, _ ->
                    listOf(
                        MailMessage(
                            id = "msg-${folder.name}",
                            folder = folder,
                            subject = "缓存测试验证码-${folder.name}",
                            fromName = "Auth",
                            fromAddress = "auth@example.com",
                            toAddresses = listOf("cache@icloud.com"),
                            receivedAtEpochMillis = System.currentTimeMillis(),
                            receivedAtText = "2026-12-15 14:40:00",
                            snippet = "验证码 778899",
                            bodyText = "您的验证码是 778899",
                            verificationCodes = listOf("778899"),
                            hasVerificationCode = true
                        )
                    )
                }
            )
        }

        // 先拉取收件箱，再拉取垃圾邮件，应按文件夹合并保留
        edt { app.fetchMailboxMessages(uuid, MailFolder.INBOX, 10) }
        assertTrue(waitUntil(20_000) { var ok = false; edt { ok = app.fetchingMailboxUuid == null && app.mailboxMessagesByUuid[uuid]?.size == 1 }; ok })
        edt { app.fetchMailboxMessages(uuid, MailFolder.JUNK, 10) }
        assertTrue(waitUntil(20_000) { var ok = false; edt { ok = app.fetchingMailboxUuid == null && app.mailboxMessagesByUuid[uuid]?.size == 2 }; ok })

        // 磁盘缓存文件必须存在且不含任何明文标题或验证码
        val cacheFile = dir.resolve("mail_cache").toFile().listFiles()?.firstOrNull { it.extension == "enc" }
        assertNotNull(cacheFile, "encrypted mail cache file should exist")
        val rawDisk = cacheFile!!.readText(Charsets.UTF_8)
        assertTrue(rawDisk.startsWith("enc:v1:"), "disk cache must be encrypted")
        assertFalse(rawDisk.contains("778899"), "disk cache must never contain plaintext OTP")
        assertFalse(rawDisk.contains("缓存测试验证码"), "disk cache must never contain plaintext subject")

        // 锁库后内存彻底清空
        edt { app.lockVault("lock") }
        edt {
            assertTrue(app.mailboxMessagesByUuid.isEmpty())
            assertNull(app.selectedMailboxUuid)
        }

        // 重新解锁后自动恢复上次拉取的 2 封邮件（收件箱 + 垃圾邮件）并选中该邮箱
        edt { app.unlockVault(creds.masterPassword) }
        assertTrue(waitUntil(20_000) { var ok = false; edt { ok = app.isUnlocked && !app.isBusy }; ok })
        edt {
            val restored = app.mailboxMessagesByUuid[uuid].orEmpty()
            assertEquals(2, restored.size, "cached inbox + junk messages should be restored on unlock")
            assertEquals(uuid, app.selectedMailboxUuid)
            assertEquals("IMAPS LOGIN", app.mailboxChannelByUuid[uuid])
            assertTrue(app.updateMailboxCacheDays(0))
            assertFalse(cacheFile.exists())
            assertEquals(2, app.mailboxMessagesByUuid[uuid]?.size)
        }
    }

    private fun testClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    /** 无外网依赖的本地 HTTP 服务器，模拟微软令牌与 Graph 邮件端点。 */
    private class LocalHttpServer {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val baseUrl: String = "http://127.0.0.1:${serverSocket.localPort}"

        @Volatile
        var handler: (method: String, path: String) -> Pair<Int, String> = { _, _ -> 404 to "{}" }

        @Volatile
        private var running = true

        private val thread = Thread {
            while (running && !serverSocket.isClosed) {
                try {
                    handle(serverSocket.accept())
                } catch (_: Exception) {
                    // 停止时关闭 ServerSocket 属预期。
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
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0).orEmpty()
                val path = parts.getOrNull(1).orEmpty()
                var contentLength = 0
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    if (line.lowercase().startsWith("content-length:")) {
                        contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                val body = ByteArray(contentLength)
                var offset = 0
                while (offset < contentLength) {
                    val read = input.read(body, offset, contentLength - offset)
                    if (read < 0) break
                    offset += read
                }
                val (status, responseBody) = try {
                    handler(method, path)
                } catch (_: Exception) {
                    500 to "{}"
                }
                val bytes = responseBody.toByteArray(Charsets.UTF_8)
                val reason = if (status == 200) "OK" else "Error"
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
