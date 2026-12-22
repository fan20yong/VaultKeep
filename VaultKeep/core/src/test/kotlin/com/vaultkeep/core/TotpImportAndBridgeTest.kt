package com.vaultkeep.core

import com.vaultkeep.core.bridge.BridgeCandidatesResponse
import com.vaultkeep.core.bridge.BridgeDuplicateCheckResponse
import com.vaultkeep.core.bridge.BridgeRevealedCredential
import com.vaultkeep.core.bridge.BridgeSaveRequest
import com.vaultkeep.core.bridge.BridgeSaveResponse
import com.vaultkeep.core.bridge.LocalBrowserBridgeServer
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.crypto.TotpAlgorithm
import com.vaultkeep.core.crypto.TotpEngine
import com.vaultkeep.core.importer.BrowserCsvImporter
import com.vaultkeep.core.model.VaultEntry
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TotpImportAndBridgeTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    @Test
    fun `totp matches official RFC 6238 SHA1 test vectors and parses otpauth URI`() {
        val secretBytes = "12345678901234567890".toByteArray(Charsets.US_ASCII)
        assertEquals("94287082", TotpEngine.generateHotp(secretBytes, 59L / 30L, 8, TotpAlgorithm.SHA1))
        assertEquals("07081804", TotpEngine.generateHotp(secretBytes, 1111111109L / 30L, 8, TotpAlgorithm.SHA1))

        val uri = "otpauth://totp/GitHub:alice@example.com?secret=JBSWY3DPEHPK3PXP&issuer=GitHub&digits=6&period=30"
        val parsed = TotpEngine.parse(uri)
        assertNotNull(parsed)
        assertEquals("GitHub", parsed!!.issuer)
        assertEquals("alice@example.com", parsed.accountName)
        assertEquals("JBSWY3DPEHPK3PXP", parsed.secretBase32)

        val snap = TotpEngine.generate(parsed, nowEpochMillis = 1_700_000_000_000L)
        assertEquals(6, snap.code.length)
        assertTrue(snap.remainingSeconds in 1..30)

        val normalized = TotpEngine.normalizeToUri("jbsw y3dp ehpk 3pxp", "Aliyun", "root")
        assertNotNull(normalized)
        assertTrue(normalized!!.startsWith("otpauth://totp/"))
    }

    @Test
    fun `chrome edge and bitwarden csv import handles quotes BOM multiline notes and dedup`() {
        val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
        val emptyVault = repo.createNewVault("导入测试")

        val chromeCsv = "\uFEFFname,url,username,password,note\r\n" +
            "GitHub,https://github.com/login,alice@dev.io,\"P@ss,with\"\"quotes\",\"Line1\nLine2\"\r\n" +
            "Aliyun,https://signin.aliyun.com,admin,AliPass#123,\r\n"

        val first = BrowserCsvImporter.importText(chromeCsv, emptyVault)
        assertEquals("Chrome / Edge CSV", first.detectedFormat)
        assertEquals(2, first.addedCount)
        assertEquals(0, first.skippedDuplicateCount)
        val gh = first.updatedVault.entries.first { it.title == "GitHub" }
        assertEquals("P@ss,with\"quotes", gh.password)
        assertEquals("Line1\nLine2", gh.notes)

        val updatedCsv = "name,url,username,password,note\n" +
            "GitHub,https://github.com/login,alice@dev.io,\"P@ss,with\"\"quotes\",\"Line1\nLine2\"\n" +
            "Aliyun,https://signin.aliyun.com,admin,AliPass#NEW_456,updated\n"
        val second = BrowserCsvImporter.importText(updatedCsv, first.updatedVault)
        assertEquals(0, second.addedCount)
        assertEquals(1, second.updatedCount)
        assertEquals(1, second.skippedDuplicateCount)
        val ali = second.updatedVault.entries.first { it.title == "Aliyun" }
        assertEquals("AliPass#NEW_456", ali.password)
        assertEquals(1, ali.history.size)
        assertEquals("AliPass#123", ali.history.first().password)
    }

    @Test
    fun `two-phase local browser bridge blocks bulk match enforces origin token domain and reveals on demand`() {
        val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
        val ghEntry = VaultEntry(
            groupUuid = "placeholder",
            title = "GitHub",
            username = "dev@example.com",
            password = "GhSecret#2026",
            url = "https://github.com",
            customFields = mapOf("otp" to "otpauth://totp/GitHub:dev@example.com?secret=JBSWY3DPEHPK3PXP")
        )
        val currentVault = repo.createNewVault("桥接库").let { v ->
            v.copy(entries = listOf(ghEntry.copy(groupUuid = v.rootGroupUuid)))
        }
        var locked = false
        val copied = java.util.concurrent.atomic.AtomicReference<String>()
        var failedWrite = false
        val savedRequests = mutableListOf<BridgeSaveRequest>()
        val token = "0123456789abcdef0123456789abcdef"

        val server = LocalBrowserBridgeServer(
            port = 0,
            bridgeToken = token,
            getVaultState = { if (locked) null else currentVault },
            copySecret = { _, value -> copied.set(value) },
            onSaveCredential = { req ->
                if (failedWrite) BridgeSaveResponse(false, "error", "failed")
                else {
                    savedRequests += req
                    BridgeSaveResponse(saved = true, action = "created", message = "ok", entryUuid = "u-1")
                }
            }
        )
        val port = server.start()
        try {
            // 1. 恶意网页 Origin 被 403 拦截
            val evilReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/status")
                .header("Origin", "https://evil-phishing.example")
                .header("X-VaultKeep-Bridge-Token", token)
                .get()
                .build()
            http.newCall(evilReq).execute().use { resp -> assertEquals(403, resp.code) }

            // 2. 错误配对令牌被 401 拒绝
            val badTokenReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/status")
                .header("Origin", "chrome-extension://abcdefghijklmnop")
                .header("X-VaultKeep-Bridge-Token", "wrong-token")
                .get()
                .build()
            http.newCall(badTokenReq).execute().use { resp -> assertEquals(401, resp.code) }

            // 3. 旧版批量明文接口 /api/match 返回 410 Gone
            val legacyMatchReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/match")
                .header("Origin", "chrome-extension://abcdefghijklmnop")
                .header("X-VaultKeep-Bridge-Token", token)
                .post("""{"url":"https://github.com/login"}""".toRequestBody(jsonMedia))
                .build()
            http.newCall(legacyMatchReq).execute().use { resp -> assertEquals(410, resp.code) }

            // 4. 第 1 段 /api/candidates 仅返回脱敏账号，不含明文密码
            val candReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/candidates")
                .header("Origin", "chrome-extension://abcdefghijklmnop")
                .header("X-VaultKeep-Bridge-Token", token)
                .post("""{"url":"https://github.com/login"}""".toRequestBody(jsonMedia))
                .build()
            var candidateUuid = ""
            http.newCall(candReq).execute().use { resp ->
                assertEquals(200, resp.code)
                val raw = resp.body!!.string()
                assertFalse(raw.contains("GhSecret#2026"), "Candidate response must never include plaintext password")
                val parsed = json.decodeFromString<BridgeCandidatesResponse>(raw)
                assertEquals(1, parsed.candidates.size)
                assertTrue(parsed.candidates.first().hasTotp)
                candidateUuid = parsed.candidates.first().uuid
            }

            // 5. 第 2 段 /api/reveal 跨站域名必须被 403 拒绝（防 IDOR）
            val crossSiteReveal = Request.Builder()
                .url("http://127.0.0.1:$port/api/reveal")
                .header("Origin", "chrome-extension://abcdefghijklmnop")
                .header("X-VaultKeep-Bridge-Token", token)
                .post("""{"uuid":"$candidateUuid","url":"https://evil.com/login"}""".toRequestBody(jsonMedia))
                .build()
            http.newCall(crossSiteReveal).execute().use { resp -> assertEquals(403, resp.code) }

            // 6. 合法同站按需单条取值返回明文密码与实时 6 位 TOTP
            val validReveal = Request.Builder()
                .url("http://127.0.0.1:$port/api/reveal")
                .header("Origin", "chrome-extension://abcdefghijklmnop")
                .header("X-VaultKeep-Bridge-Token", token)
                .post("""{"uuid":"$candidateUuid","url":"https://github.com/login"}""".toRequestBody(jsonMedia))
                .build()
            http.newCall(validReveal).execute().use { resp ->
                assertEquals(200, resp.code)
                val cred = json.decodeFromString<BridgeRevealedCredential>(resp.body!!.string())
                assertEquals("GhSecret#2026", cred.password)
                assertEquals(6, cred.totpCode?.length)
            }

            val copyRequest = validReveal.newBuilder().url("http://127.0.0.1:$port/api/copy")
                .post("""{"uuid":"$candidateUuid","url":"https://github.com/login","field":"password"}""".toRequestBody(jsonMedia))
                .build()
            http.newCall(copyRequest).execute().use {
                assertEquals(200, it.code)
                assertEquals("GhSecret#2026", copied.get())
                assertFalse(it.body!!.string().contains("GhSecret#2026"))
            }
            // 7. 仅向桌面端本机查重
            val dupReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/check-duplicate")
                .header("Origin", "chrome-extension://abcdefghijklmnop")
                .header("X-VaultKeep-Bridge-Token", token)
                .post("""{"url":"https://github.com","username":"dev@example.com","password":"GhSecret#2026"}""".toRequestBody(jsonMedia))
                .build()
            http.newCall(dupReq).execute().use { resp ->
                assertEquals(200, resp.code)
                val dup = json.decodeFromString<BridgeDuplicateCheckResponse>(resp.body!!.string())
                assertEquals("exact_match", dup.status)
            }

            // 8. 自动保存与锁定态 423 校验
            val preview = dupReq.newBuilder().post(
                """{"url":"https://example.org/signin","username":"u1","password":"P!1"}""".toRequestBody(jsonMedia)
            ).build()
            val ticket = http.newCall(preview).execute().use {
                json.decodeFromString<BridgeDuplicateCheckResponse>(it.body!!.string()).saveTicket
            }
            val saveReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/save")
                .header("Origin", "chrome-extension://abcdefghijklmnop")
                .header("X-VaultKeep-Bridge-Token", token)
                .post("""{"saveTicket":"$ticket","title":"Example","url":"https://example.org/signin","username":"u1","password":"P!1"}""".toRequestBody(jsonMedia))
                .build()
            val changed = saveReq.newBuilder().post(
                """{"saveTicket":"$ticket","url":"https://example.org:8443/signin","username":"u1","password":"P!1"}""".toRequestBody(jsonMedia)
            ).build()
            assertEquals(409, http.newCall(changed).execute().use { it.code })
            failedWrite = true
            assertEquals(503, http.newCall(saveReq).execute().use { it.code })
            failedWrite = false
            http.newCall(saveReq).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals(1, savedRequests.size)
            }

            locked = true
            http.newCall(candReq).execute().use { resp -> assertEquals(423, resp.code) }
        } finally {
            server.stop()
        }
    }
}
