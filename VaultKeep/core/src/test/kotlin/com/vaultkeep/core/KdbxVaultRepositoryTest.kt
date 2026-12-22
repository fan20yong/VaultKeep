package com.vaultkeep.core

import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.model.DeletedObjectRecord
import com.vaultkeep.core.model.EntryHistoryItem
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class KdbxVaultRepositoryTest {

    // 测试用较小 Argon2 内存以加速单元测试，生产默认仍为 32 MiB
    private val repo = KdbxVaultRepository(
        argon2MemoryBytes = 1024UL * 1024UL,
        argon2Iterations = 2UL,
        argon2Parallelism = 1U
    )

    @Test
    fun `create save and reload KDBX 4_1 with master password and keyfile composite credentials`(@TempDir tempDir: Path) {
        val vaultFile = File(tempDir.toFile(), "personal.kdbx")
        val backupDir = File(tempDir.toFile(), "backups")
        val backupMgr = RollingBackupManager(backupDir, maxSnapshots = 5)

        val keyFileBytes = KeyFileGenerator.generateKeyFileXmlBytes()
        val creds = VaultCredentials("Strong#MasterPass2026!", keyFileBytes, "secret.keyx")

        val initial = repo.createNewVault("我的测试密码库")
        val targetGroup = initial.groups.first { !it.isRecycleBin && it.uuid != initial.rootGroupUuid }
        val entry = VaultEntry(
            groupUuid = targetGroup.uuid,
            title = "GitHub",
            username = "dev@example.com",
            password = "G!tHub_Super\$ecret99",
            url = "https://github.com",
            notes = "备用恢复码已保存",
            tags = listOf("开发", "重要"),
            isFavorite = true,
            customFields = mapOf("android_package" to "com.github.android"),
            history = listOf(
                EntryHistoryItem(
                    title = "GitHub",
                    username = "dev@example.com",
                    password = "OldPassword123!",
                    url = "https://github.com",
                    notes = "",
                    modifiedEpochMillis = 1_700_000_000_000L
                )
            )
        )
        val updated = initial.copy(
            entries = listOf(entry),
            deletedObjects = listOf(DeletedObjectRecord("11111111-1111-4111-8111-111111111111", 1_700_000_123_000L))
        )

        val savedBytes = repo.saveToFile(vaultFile, updated, creds, backupMgr)
        assertTrue(KeyFileGenerator.hasValidKdbxMagic(savedBytes))
        assertTrue(vaultFile.exists())

        // 正确凭据解密验真
        val loaded = repo.loadFromFile(vaultFile, creds)
        assertEquals("我的测试密码库", loaded.metadata.name)
        assertEquals(1, loaded.entries.size)
        val loadedEntry = loaded.entries.first()
        assertEquals("GitHub", loadedEntry.title)
        assertEquals("G!tHub_Super\$ecret99", loadedEntry.password)
        assertEquals("com.github.android", loadedEntry.customFields["android_package"])
        assertTrue(loadedEntry.isFavorite)
        assertEquals(1, loadedEntry.history.size)
        assertEquals("OldPassword123!", loadedEntry.history.first().password)
        assertEquals(1, loaded.deletedObjects.size)

        // 缺少密钥文件（模拟服务器被拖库且主密码泄露）-> 必须解密失败！
        assertThrows(Exception::class.java) {
            repo.loadFromFile(vaultFile, VaultCredentials("Strong#MasterPass2026!", null))
        }

        // 错误主密码 -> 必须解密失败！
        assertThrows(Exception::class.java) {
            repo.loadFromFile(vaultFile, VaultCredentials("WrongPass", keyFileBytes))
        }

        // 再次保存应生成滚动备份快照
        val modified = loaded.copy(entries = loaded.entries.map { it.copy(password = "RotatedPass#2026") })
        repo.saveToFile(vaultFile, modified, creds, backupMgr)
        val snapshots = backupMgr.listSnapshots()
        assertEquals(1, snapshots.size)

        // 从快照验真恢复旧版本
        backupMgr.restoreSnapshotVerified(snapshots.first().file, vaultFile) { bytes ->
            val decoded = repo.decodeBytes(bytes, creds)
            assertEquals(loaded.rootGroupUuid, decoded.rootGroupUuid)
        }
        val restored = repo.loadFromFile(vaultFile, creds)
        assertEquals("G!tHub_Super\$ecret99", restored.entries.first().password)
    }
}
