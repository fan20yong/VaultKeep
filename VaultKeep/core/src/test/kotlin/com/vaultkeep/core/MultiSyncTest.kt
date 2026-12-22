package com.vaultkeep.core

import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.sync.LanSyncProvider
import com.vaultkeep.core.sync.LanSyncServer
import com.vaultkeep.core.sync.LocalFolderSyncProvider
import com.vaultkeep.core.sync.SyncCoordinator
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class MultiSyncTest {

    private val repo = KdbxVaultRepository(
        argon2MemoryBytes = 1024UL * 1024UL,
        argon2Iterations = 2UL,
        argon2Parallelism = 1U
    )

    @Test
    fun `local folder sync merges two devices and rejects tampered remote file`(@TempDir tempDir: Path) = runTest {
        val syncDir = File(tempDir.toFile(), "shared_folder")
        val phoneFile = File(tempDir.toFile(), "phone.kdbx")
        val pcFile = File(tempDir.toFile(), "pc.kdbx")
        val backupMgr = RollingBackupManager(File(tempDir.toFile(), "backups"))
        val coordinator = SyncCoordinator(repo, backupMgr)
        val provider = LocalFolderSyncProvider(syncDir.absolutePath, "vault.kdbx")

        val keyFile = KeyFileGenerator.generateKeyFileXmlBytes()
        val creds = VaultCredentials("SyncMaster#2026", keyFile)

        // 手机创建初始库并新增一条记录 -> 首次同步上传
        val base = repo.createNewVault("同步库")
        val phoneVault = base.copy(
            entries = listOf(VaultEntry(groupUuid = base.rootGroupUuid, title = "手机端银行", password = "P1"))
        )
        repo.saveToFile(phoneFile, phoneVault, creds, backupMgr)
        val firstSync = coordinator.sync(phoneFile, phoneVault, creds, provider)
        assertTrue(firstSync.success, firstSync.message)

        // 电脑离线编辑另一条记录 -> 同步合并，双方记录应全部保留
        val pcVault = base.copy(
            entries = listOf(VaultEntry(groupUuid = base.rootGroupUuid, title = "电脑端服务器", password = "P2"))
        )
        repo.saveToFile(pcFile, pcVault, creds, backupMgr)
        val secondSync = coordinator.sync(pcFile, pcVault, creds, provider)
        assertTrue(secondSync.success, secondSync.message)
        assertEquals(2, secondSync.mergedVault!!.entries.size)

        // 模拟远端文件被勒索软件破坏（非合法 KDBX 数据）-> 必须拦截，绝不覆盖本地库
        File(syncDir, "vault.kdbx").writeText("RANSOMWARE_CORRUPTED_DATA")
        val tamperedSync = coordinator.sync(pcFile, secondSync.mergedVault!!, creds, provider)
        assertFalse(tamperedSync.success)
        assertTrue(tamperedSync.message.contains("安全拦截"))

        // 验证本地库依然完整无损
        val intactLocal = repo.loadFromFile(pcFile, creds)
        assertEquals(2, intactLocal.entries.size)
    }

    @Test
    fun `lan direct sync transfers and merges vault over encrypted pairing channel`(@TempDir tempDir: Path) = runTest {
        val pcFile = File(tempDir.toFile(), "pc.kdbx")
        val phoneFile = File(tempDir.toFile(), "phone.kdbx")
        val backupMgr = RollingBackupManager(File(tempDir.toFile(), "backups"))
        val coordinator = SyncCoordinator(repo, backupMgr)
        val creds = VaultCredentials("LanSync#2026")

        val base = repo.createNewVault("局域网库")
        val pcVault = base.copy(entries = listOf(VaultEntry(groupUuid = base.rootGroupUuid, title = "PC条目", password = "PcSecret")))
        val phoneVault = base.copy(entries = listOf(VaultEntry(groupUuid = base.rootGroupUuid, title = "Phone条目", password = "PhoneSecret")))
        repo.saveToFile(pcFile, pcVault, creds)
        repo.saveToFile(phoneFile, phoneVault, creds)

        var serverReceivedBytes: ByteArray? = null
        val pairingKey = com.vaultkeep.core.sync.LanTransportCrypto.generatePairingCode()
        val server = LanSyncServer(
            port = 0, // 自动分配空闲测试端口
            pairingCode = pairingKey,
            onProvideVaultBytes = { pcFile.readBytes() },
            onReceiveMergedVaultBytes = { bytes ->
                serverReceivedBytes = bytes
                pcFile.writeBytes(bytes)
            }
        )
        val boundPort = server.start()
        try {
            // 错误配对码必须被拒绝
            val badClient = LanSyncProvider("127.0.0.1", boundPort, "000000")
            assertTrue(badClient.testConnection().isFailure)

            // 正确配对码双向加密同步
            val goodClient = LanSyncProvider("127.0.0.1", boundPort, pairingKey)
            assertTrue(goodClient.testConnection().isSuccess)

            val result = coordinator.sync(phoneFile, phoneVault, creds, goodClient)
            assertTrue(result.success, result.message)
            assertEquals(2, result.mergedVault!!.entries.size)
            assertTrue(serverReceivedBytes != null)

            // 验证服务端（电脑端）也已收到包含双端 2 条记录的合并结果
            val updatedPc = repo.loadFromFile(pcFile, creds)
            assertEquals(2, updatedPc.entries.size)
        } finally {
            server.stop()
        }
    }
}
