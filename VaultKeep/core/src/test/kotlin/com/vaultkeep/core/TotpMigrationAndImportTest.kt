package com.vaultkeep.core

import com.vaultkeep.core.audit.SecurityAuditor
import com.vaultkeep.core.crypto.QrCodeCodec
import com.vaultkeep.core.crypto.TotpAlgorithm
import com.vaultkeep.core.crypto.TotpCodeSnapshot
import com.vaultkeep.core.crypto.TotpConfig
import com.vaultkeep.core.crypto.TotpEngine
import com.vaultkeep.core.crypto.TotpMigrationCodec
import com.vaultkeep.core.importer.RawMicrosoftAuthAccount
import com.vaultkeep.core.importer.TotpImporter
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.model.VaultGroup
import com.vaultkeep.core.model.VaultMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import java.util.Base64
import java.util.UUID

class TotpMigrationAndImportTest {

    @Test
    fun `google authenticator otpauth-migration protobuf encodes decodes and survives QR image round-trip`() {
        val configs = listOf(
            TotpConfig(
                secretBase32 = "JBSWY3DPEHPK3PXP",
                issuer = "GitHub",
                accountName = "alice@example.com",
                digits = 6,
                periodSeconds = 30,
                algorithm = TotpAlgorithm.SHA1
            ),
            TotpConfig(
                secretBase32 = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                issuer = "Microsoft",
                accountName = "alice@outlook.com",
                digits = 8,
                periodSeconds = 30,
                algorithm = TotpAlgorithm.SHA256
            )
        )

        val migrationUri = TotpMigrationCodec.encodeMigrationUri(configs, batchSize = 2, batchIndex = 1, batchId = 42)
        assertTrue(migrationUri.startsWith("otpauth-migration://offline?data="))

        // 1. 直接解析（含把 "+" 意外变为空格的容错测试）
        val decoded = TotpMigrationCodec.decodeMigrationUri(migrationUri.replace("%2B", " "))
        assertEquals(2, decoded.entries.size)
        assertEquals(2, decoded.batchSize)
        assertEquals(1, decoded.batchIndex)
        assertEquals("GitHub", decoded.entries[0].config.issuer)
        assertEquals("alice@example.com", decoded.entries[0].config.accountName)
        assertEquals("JBSWY3DPEHPK3PXP", decoded.entries[0].config.secretBase32)
        assertEquals(8, decoded.entries[1].config.digits)
        assertEquals(TotpAlgorithm.SHA256, decoded.entries[1].config.algorithm)

        // 2. 生成离线 QR 矩阵并渲染成 ARGB 像素数组（同时验证白底黑码与暗黑模式反色码都能被 ZXing 识别）
        val matrix = QrCodeCodec.encodeQrMatrix(migrationUri, size = 320)
        val normalPixels = IntArray(matrix.width * matrix.height) { idx ->
            if (matrix.bits[idx]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val invertedPixels = IntArray(matrix.width * matrix.height) { idx ->
            if (matrix.bits[idx]) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }

        val qrDecodedNormal = QrCodeCodec.decodeQrFromArgbPixels(matrix.width, matrix.height, normalPixels)
        val qrDecodedInverted = QrCodeCodec.decodeQrFromArgbPixels(matrix.width, matrix.height, invertedPixels)
        assertEquals(migrationUri, qrDecodedNormal)
        assertEquals(migrationUri, qrDecodedInverted)

        // 3. 经由 TotpImporter 统一入口识别
        val parsed = TotpImporter.parseFlexibleInput(qrDecodedNormal!!)
        assertEquals(2, parsed.tokens.size)
        assertEquals("JBSWY3DPEHPK3PXP", parsed.tokens[0].config.secretBase32)
    }

    @Test
    fun `microsoft authenticator dump json and real PhoneFactor sqlite database import 6-digit and 8-digit secrets`(@TempDir tempDir: Path) {
        // 1. ZeroBlock0/Microsoft-Authenticator-Export dump.py JSON 格式
        val msJson = """
            [
              {
                "uuid": "11111111-1111-1111-1111-111111111111",
                "name": "阿里云",
                "otpauthstr": "otpauth://totp/%E9%98%BF%E9%87%8C%E4%BA%91%3Aadmin%40corp.cn?secret=JBSWY3DPEHPK3PXP&issuer=%E9%98%BF%E9%87%8C%E4%BA%91"
              }
            ]
        """.trimIndent()
        val jsonParsed = TotpImporter.parseFlexibleInput(msJson)
        assertEquals(1, jsonParsed.tokens.size)
        assertEquals("阿里云", jsonParsed.tokens[0].title)
        assertEquals("admin@corp.cn", jsonParsed.tokens[0].accountName)
        assertEquals("JBSWY3DPEHPK3PXP", jsonParsed.tokens[0].config.secretBase32)

        // 2. 真实创建 PhoneFactor SQLite 数据库（模拟 /data/data/com.azure.authenticator/databases/PhoneFactor）
        val dbFile = tempDir.resolve("PhoneFactor").toFile()
        val rawMsSecretBytes = "1234567890".toByteArray(Charsets.US_ASCII)
        val base64Secret = Base64.getEncoder().encodeToString(rawMsSecretBytes)
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite:${dbFile.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE accounts (
                        _id INTEGER PRIMARY KEY AUTOINCREMENT,
                        name TEXT,
                        username TEXT,
                        oath_secret_key TEXT,
                        account_type INTEGER
                    )
                    """.trimIndent()
                )
                st.execute("INSERT INTO accounts(name, username, oath_secret_key, account_type) VALUES ('GitHub', 'dev@me.com', 'JBSWY3DPEHPK3PXP', 0)")
                st.execute("INSERT INTO accounts(name, username, oath_secret_key, account_type) VALUES ('Microsoft', 'dev@outlook.com', '$base64Secret', 1)")
            }
            val rows = mutableListOf<RawMicrosoftAuthAccount>()
            conn.createStatement().use { st ->
                st.executeQuery("SELECT name, username, oath_secret_key, account_type FROM accounts").use { rs ->
                    while (rs.next()) {
                        rows += RawMicrosoftAuthAccount(
                            name = rs.getString(1),
                            username = rs.getString(2),
                            secretKey = rs.getString(3),
                            accountType = rs.getInt(4)
                        )
                    }
                }
            }

            val parsedWithMs = TotpImporter.parseMicrosoftAuthenticatorRows(rows, includeMicrosoftAccounts = true)
            assertEquals(2, parsedWithMs.tokens.size)
            assertEquals(6, parsedWithMs.tokens[0].config.digits)
            assertEquals(8, parsedWithMs.tokens[1].config.digits)
            assertEquals(TotpEngine.encodeBase32(rawMsSecretBytes), parsedWithMs.tokens[1].config.secretBase32)

            val snap8 = TotpEngine.generate(parsedWithMs.tokens[1].config, 1_700_000_000_000L)
            assertEquals(8, snap8.code.length)
            assertTrue(snap8.formatted().contains(" "))
            assertEquals(9, snap8.formatted().length) // "1234 5678"

            val parsedOnlyThirdParty = TotpImporter.parseMicrosoftAuthenticatorRows(rows, includeMicrosoftAccounts = false)
            assertEquals(1, parsedOnlyThirdParty.tokens.size)
        }
    }

    @Test
    fun `decodeGoogleOTP csv json txt and 2fa-fun manual secrets parse cleanly and audit without empty-password false positives`() {
        val decodeGoogleCsv = """
            Issuer,Name,Secret,Type,Counter,URL
            Cloudflare,ops@site.io,JBSWY3DPEHPK3PXP,TOTP,0,otpauth://totp/Cloudflare:ops@site.io?secret=JBSWY3DPEHPK3PXP&issuer=Cloudflare
            LegacyHotp,hotp@site.io,MZXW6YTBOI,HOTP,3,otpauth://hotp/LegacyHotp:hotp@site.io?secret=MZXW6YTBOI&counter=3
        """.trimIndent()
        val csvParsed = TotpImporter.parseFlexibleInput(decodeGoogleCsv)
        assertEquals(1, csvParsed.tokens.size)
        assertEquals("Cloudflare", csvParsed.tokens[0].title)
        assertTrue(csvParsed.warnings.any { "HOTP" in it })

        // 2fa.fun 风格手动粘贴 + 名称:密钥
        val manualText = """
            JBSWY3DPEHPK3PXP
            Steam小号: MZXW6YTBOI======
        """.trimIndent()
        val manualParsed = TotpImporter.parseFlexibleInput(manualText)
        assertEquals(2, manualParsed.tokens.size)
        assertEquals("Steam小号", manualParsed.tokens[1].title)

        // 导入密码库：验证自动挂接已有账号 + 去重 + 独立 2FA 条目不触发空密码扣分
        val rootUuid = UUID.randomUUID().toString()
        val generalUuid = UUID.randomUUID().toString()
        val existingCf = VaultEntry(
            groupUuid = generalUuid,
            title = "Cloudflare",
            username = "ops@site.io",
            password = "X9!kL#82vQ\$mNp4R",
            url = "https://dash.cloudflare.com"
        )
        val vault = VaultData(
            metadata = VaultMetadata(name = "Test"),
            rootGroupUuid = rootUuid,
            groups = listOf(
                VaultGroup(uuid = rootUuid, name = "Root"),
                VaultGroup(uuid = generalUuid, name = "常规", parentUuid = rootUuid)
            ),
            entries = listOf(existingCf)
        )

        val import1 = TotpImporter.importTokensIntoVault(csvParsed.tokens + manualParsed.tokens, vault, attachToMatchingEntries = true)
        assertEquals(1, import1.attachedToExistingCount) // Cloudflare 挂接到已有账号
        assertEquals(1, import1.addedNewCount) // Steam小号 新建到「2FA 验证器」分组
        assertEquals(1, import1.skippedDuplicateCount) // 重复的 JBSWY3DPEHPK3PXP 被自动跳过

        val attachedCf = import1.updatedVault.entries.first { it.uuid == existingCf.uuid }
        assertNotNull(attachedCf.totpUri)

        // 验证纯 2FA 条目不会触发 EMPTY_PASSWORD 警告
        val audit = SecurityAuditor.analyze(import1.updatedVault)
        assertEquals(0, audit.weakCount)
        assertEquals(100, audit.healthScore)

        // 验证下一周期预览码 nextCode 精确等于 now + period 的生成码
        val cfg = csvParsed.tokens[0].config
        val nowMs = 1_700_000_012_000L
        val snapNow = TotpEngine.generate(cfg, nowMs)
        val snapNext = TotpEngine.generate(cfg, nowMs + 30_000L)
        assertEquals(snapNext.code, snapNow.nextCode)
        assertEquals("1234 5678", TotpCodeSnapshot.formatOtpCode("12345678"))
    }

    @Test
    fun `delimited account password 2fa combo lines parse accurately and import password with totp`() {
        val sampleLines = """
            demo.user@icloud.com----DemoPass#2026----JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP
            alice@gmail.com---my-pass--123----JBSWY3DPEHPK3PXP---recovery@mail.com
            GitHub----dev@corp.io----P@ssw0rd!99----GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ
            bob@outlook.com|PipePass#88|MZXW6YTBOI======
        """.trimIndent()

        val parsed = TotpImporter.parseFlexibleInput(sampleLines)
        assertEquals(4, parsed.tokens.size)
        assertTrue(parsed.detectedFormat.contains("组合行"))

        val t0 = parsed.tokens[0]
        assertEquals("iCloud", t0.title)
        assertEquals("demo.user@icloud.com", t0.accountName)
        assertEquals("DemoPass#2026", t0.password)
        assertEquals("JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP", t0.config.secretBase32)
        assertEquals(6, TotpEngine.generate(t0.config).code.length)

        // 密码内的 `-` 与 `--` 不被误切分，且末尾附加信息保留至备注
        val t1 = parsed.tokens[1]
        assertEquals("Google", t1.title)
        assertEquals("alice@gmail.com", t1.accountName)
        assertEquals("my-pass--123", t1.password)
        assertEquals("JBSWY3DPEHPK3PXP", t1.config.secretBase32)
        assertTrue(t1.notes.contains("recovery@mail.com"))

        // 4 段含服务名格式
        val t2 = parsed.tokens[2]
        assertEquals("GitHub", t2.title)
        assertEquals("dev@corp.io", t2.accountName)
        assertEquals("P@ssw0rd!99", t2.password)
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", t2.config.secretBase32)

        // 竖线 | 分隔格式
        val t3 = parsed.tokens[3]
        assertEquals("Microsoft", t3.title)
        assertEquals("bob@outlook.com", t3.accountName)
        assertEquals("PipePass#88", t3.password)
        assertEquals("MZXW6YTBOI", t3.config.secretBase32)

        // 验证导入密码库时密码、2FA 密钥、改密时间与备注全部完整入库
        val rootUuid = UUID.randomUUID().toString()
        val vault = VaultData(
            metadata = VaultMetadata(name = "ComboTest"),
            rootGroupUuid = rootUuid,
            groups = listOf(VaultGroup(uuid = rootUuid, name = "Root")),
            entries = emptyList()
        )
        val imported = TotpImporter.importTokensIntoVault(parsed.tokens, vault, attachToMatchingEntries = true)
        assertEquals(4, imported.addedNewCount)
        val icloudEntry = imported.updatedVault.entries.first { it.username == "demo.user@icloud.com" }
        assertEquals("iCloud", icloudEntry.title)
        assertEquals("DemoPass#2026", icloudEntry.password)
        assertNotNull(icloudEntry.totpUri)
        assertNotNull(icloudEntry.passwordChangedAtEpochMillis)
        assertEquals("JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP", TotpEngine.parse(icloudEntry.totpUri!!)?.secretBase32)
    }
}
