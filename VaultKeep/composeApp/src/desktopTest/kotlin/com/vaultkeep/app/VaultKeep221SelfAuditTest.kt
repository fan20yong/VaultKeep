package com.vaultkeep.app

import com.vaultkeep.app.platform.ExportKind
import com.vaultkeep.app.platform.InMemorySessionVault as Session
import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultEntry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.Collections
import javax.swing.SwingUtilities

/**
 * 2.2.1 专项验收测试：
 * 1. 邮箱整行复制 / 批量复制（敏感标志）/ TXT 一键导出格式 `email----password----client-id----refresh-token`；
 * 2. 密码库分组的新增防重、重命名、调整顺序、安全删除（条目安全迁移到根分组或指定目标分组 + 墓碑记录 + 选中筛选重置）。
 */
class VaultKeep221SelfAuditTest {
    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val creds = VaultCredentials("vaultkeep-221-fixture")
    private lateinit var app: VaultAppController
    private lateinit var vaultFile: File

    data class CopiedRecord(val label: String, val text: String, val isSensitive: Boolean)
    data class ExportedFile(val kind: ExportKind, val defaultFileName: String, val content: String)

    private val clipboard = Collections.synchronizedList(mutableListOf<CopiedRecord>())
    private val exportedFiles = Collections.synchronizedList(mutableListOf<ExportedFile>())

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

    private fun waitIdle() {
        assertTrue(
            waitUntil(20_000) { var ok = false; edt { ok = app.isUnlocked && !app.isBusy }; ok },
            "controller should become idle"
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun fakePlatform(dir: Path): PlatformBridge =
        Proxy.newProxyInstance(
            PlatformBridge::class.java.classLoader,
            arrayOf(PlatformBridge::class.java)
        ) { _, method, args ->
            when (method.name) {
                "defaultAppDataDir" -> dir.toFile()
                "getPlatformName" -> "v221-test"
                "protectLocalSecret", "unprotectLocalSecret" -> args!![0]
                "isDesktop", "getIsDesktop", "getSupportsBiometric", "hasSavedBiometricUnlock" -> false
                "clearClipboardNow" -> null
                "copyToClipboard" -> {
                    clipboard += CopiedRecord(
                        label = args!![0] as String,
                        text = args[1] as String,
                        isSensitive = args[2] as Boolean
                    )
                    null
                }
                "saveBytesToPickedFile" -> {
                    val kind = args!![0] as ExportKind
                    val defaultFileName = args[3] as String
                    val provider = args[4] as () -> ByteArray
                    val onResult = args[5] as (Boolean, String) -> Unit
                    val bytes = provider()
                    exportedFiles += ExportedFile(kind, defaultFileName, String(bytes, Charsets.UTF_8))
                    onResult(true, "已导出 $defaultFileName")
                    null
                }
                else -> error("unexpected test platform operation: ${method.name}")
            }
        } as PlatformBridge

    private fun setup(dir: Path) {
        vaultFile = dir.resolve("v221.kdbx").toFile()
        repo.saveToFile(vaultFile, repo.createNewVault("v2.2.1 测试库"), creds)
        clipboard.clear()
        exportedFiles.clear()
        edt { app = VaultAppController(fakePlatform(dir)) }
        edt {
            app.selectVaultFile(vaultFile)
            app.unlockVault(creds.masterPassword)
        }
        waitIdle()
    }

    @AfterEach
    fun finish() {
        if (::app.isInitialized) edt { app.lockVault() }
        Session.clear()
        Session.setIdleLockCheckHook(null)
    }

    @Test
    fun `mailbox single copy bulk copy and txt export emit exact delimited format`(@TempDir dir: Path) {
        setup(dir)

        val bulkInput = listOf(
            "sample.user@outlook.com----Pwd#1234----9e5f94bc-e8a4-4e73-b8be-63364c29d753----M.C512_Token_Alpha",
            "alice@icloud.com----abcd-efgh-ijkl-mnop"
        ).joinToString("\n")

        var importedCount = 0
        edt {
            app.importMailboxBulk(bulkInput) { imported, _, _ -> importedCount = imported }
        }
        waitIdle()
        assertEquals(2, importedCount)

        val mailboxes = app.mailboxEntries
        assertEquals(2, mailboxes.size)
        val outlookEntry = mailboxes.first { it.username.equals("sample.user@outlook.com", ignoreCase = true) }

        // 单条复制
        edt { app.copyMailboxExportLine(outlookEntry) }
        assertEquals(1, clipboard.size)
        assertTrue(clipboard.last().isSensitive)
        assertEquals(
            "sample.user@outlook.com----Pwd#1234----9e5f94bc-e8a4-4e73-b8be-63364c29d753----M.C512_Token_Alpha",
            clipboard.last().text
        )

        // 批量复制与一键导出 TXT
        edt {
            app.copyMailboxExportBulk(mailboxes)
            assertEquals(1, clipboard.size)
            val copy = requireNotNull(app.authenticationRequest)
            assertNull(app.confirmAuthentication(copy, creds.masterPassword))
            assertNotNull(app.confirmAuthentication(copy, creds.masterPassword))
            app.exportMailboxesToTxtFile(mailboxes, "mailboxes_test")
            assertTrue(exportedFiles.isEmpty())
            assertNull(app.confirmAuthentication(requireNotNull(app.authenticationRequest), creds.masterPassword))
        }
        assertEquals(2, clipboard.size)
        assertTrue(clipboard.last().isSensitive)
        assertTrue(clipboard.last().text.contains("sample.user@outlook.com----Pwd#1234----9e5f94bc-e8a4-4e73-b8be-63364c29d753----M.C512_Token_Alpha"))
        assertTrue(clipboard.last().text.contains("alice@icloud.com----abcd-efgh-ijkl-mnop"))

        assertEquals(1, exportedFiles.size)
        assertEquals(ExportKind.TXT, exportedFiles.first().kind)
        assertEquals("mailboxes_test.txt", exportedFiles.first().defaultFileName)
        assertEquals(clipboard.last().text, exportedFiles.first().content)
    }

    @Test
    fun `group create rename reorder and safe delete migrate entries without data loss`(@TempDir dir: Path) {
        setup(dir)

        // 1. 新增分组 + 重名拦截
        edt { app.createGroup("游戏账号") }
        waitIdle()
        val initialCount = app.vaultData!!.groups.size
        edt { app.createGroup("游戏账号") } // 同名不应重复创建
        waitIdle()
        assertEquals(initialCount, app.vaultData!!.groups.size)

        val gameGroup = app.vaultData!!.groups.first { it.name == "游戏账号" }
        val otherGroup = app.vaultData!!.groups.first { !it.isRecycleBin && it.uuid != app.vaultData!!.rootGroupUuid && it.uuid != gameGroup.uuid }

        // 2. 重命名分组
        var renamed = false
        edt { renamed = app.renameGroup(gameGroup.uuid, "游戏与娱乐") }
        waitIdle()
        assertTrue(renamed)
        assertEquals("游戏与娱乐", app.vaultData!!.groups.first { it.uuid == gameGroup.uuid }.name)

        // 不能重命名为已有分组名
        var dupRenamed = true
        edt { dupRenamed = app.renameGroup(gameGroup.uuid, otherGroup.name) }
        assertFalse(dupRenamed)

        // 3. 上移排序
        val beforeCustomOrder = app.vaultData!!.groups
            .filter { !it.isRecycleBin && it.uuid != app.vaultData!!.rootGroupUuid }
            .map { it.uuid }
        val beforeIdx = beforeCustomOrder.indexOf(gameGroup.uuid)
        assertTrue(beforeIdx > 0)
        edt { app.moveGroupOrder(gameGroup.uuid, moveUp = true) }
        waitIdle()
        val afterCustomOrder = app.vaultData!!.groups
            .filter { !it.isRecycleBin && it.uuid != app.vaultData!!.rootGroupUuid }
            .map { it.uuid }
        assertEquals(beforeIdx - 1, afterCustomOrder.indexOf(gameGroup.uuid))

        // 4. 向分组添加一条密码，然后安全删除该分组并迁移到 otherGroup
        edt {
            app.saveEntry(
                entry = VaultEntry(
                    groupUuid = gameGroup.uuid,
                    title = "Steam",
                    username = "gamer@example.com",
                    password = "SuperStrongPassword!2026",
                    url = "https://store.steampowered.com"
                ),
                isNew = true
            )
        }
        waitIdle()
        val steamEntry = app.vaultData!!.activeEntries().first { it.title == "Steam" }
        assertEquals(gameGroup.uuid, steamEntry.groupUuid)

        // 选中被删分组，删除后应自动重置 selectedGroupUuid、写入墓碑、且条目迁移到目标分组
        var deleted = false
        edt {
            app.selectedGroupUuid = gameGroup.uuid
            deleted = app.deleteGroup(gameGroup.uuid, targetGroupUuid = otherGroup.uuid)
        }
        waitIdle()
        assertTrue(deleted)
        assertNull(app.selectedGroupUuid)
        assertFalse(app.vaultData!!.groups.any { it.uuid == gameGroup.uuid })
        assertTrue(app.vaultData!!.deletedObjects.any { it.uuid == gameGroup.uuid })

        val migratedEntry = app.vaultData!!.activeEntries().firstOrNull { it.uuid == steamEntry.uuid }
        assertNotNull(migratedEntry)
        assertEquals(otherGroup.uuid, migratedEntry!!.groupUuid)

        // 系统根分组与回收站不可删除
        var rootDeleted = true
        edt { rootDeleted = app.deleteGroup(app.vaultData!!.rootGroupUuid) }
        assertFalse(rootDeleted)
    }
}
