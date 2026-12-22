package com.vaultkeep.core

import com.vaultkeep.core.backup.BackupCheckStatus
import com.vaultkeep.core.backup.RollingBackupManager
import com.vaultkeep.core.backup.VaultRecoveryInspector
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.crypto.TotpConfig
import com.vaultkeep.core.crypto.TotpEncryptedBackupCodec
import com.vaultkeep.core.crypto.TotpEngine
import com.vaultkeep.core.importer.ParsedTotpToken
import com.vaultkeep.core.importer.TotpImportDisposition
import com.vaultkeep.core.importer.TotpImporter
import com.vaultkeep.core.merge.VaultMerger
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.sync.PrivateSyncClient
import com.vaultkeep.core.sync.SyncConflictStore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class FeatureSuiteV14Test {

    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)

    @Test
    fun `1 server ETag version parser and conflict inbox capture and persist exact changed fields`(@TempDir tempDir: Path) {
        assertEquals(128L, PrivateSyncClient.parseVersionFromEtag("\"v128-abc123456789\""))
        assertEquals(7L, PrivateSyncClient.parseVersionFromEtag("W/\"v7-001122334455\""))
        assertEquals(0L, PrivateSyncClient.parseVersionFromEtag(""))

        val base = repo.createNewVault("Work")
        val orig = VaultEntry(
            groupUuid = base.rootGroupUuid,
            title = "Aliyun",
            username = "root",
            password = "OldPassword1!",
            notes = "old note",
            lastModifiedEpochMillis = 1_700_000_000_000L
        )
        val baseVault = base.copy(entries = listOf(orig))
        val phoneEdit = base.copy(
            entries = listOf(orig.copy(password = "PhonePass#2", notes = "phone", lastModifiedEpochMillis = 1_700_000_010_000L))
        )
        val pcEdit = base.copy(
            entries = listOf(orig.copy(password = "PcPass#3", notes = "pc", lastModifiedEpochMillis = 1_700_000_020_000L))
        )

        val outcome = VaultMerger.mergeThreeWay(baseVault, phoneEdit, pcEdit)
        assertEquals(1, outcome.detectedConflicts.size)
        val conflict = outcome.detectedConflicts.single()
        assertTrue("密码" in conflict.changedFields)
        assertTrue("备注" in conflict.changedFields)

        // 持久化到 SyncConflictStore 并重启重载验证
        val store = SyncConflictStore(tempDir.resolve("conflicts").toFile())
        store.addConflicts(base.rootGroupUuid, outcome.detectedConflicts)
        val reloaded = SyncConflictStore(tempDir.resolve("conflicts").toFile()).load(base.rootGroupUuid)
        assertEquals(1, reloaded.size)
        assertEquals("Aliyun", reloaded.single().title)

        val afterResolve = store.remove(base.rootGroupUuid, conflict.id)
        assertTrue(afterResolve.isEmpty())
    }

    @Test
    fun `2 recovery inspector detects corruption performs read-only dry-run and computes snapshot diff`(@TempDir tempDir: Path) {
        val (keyFile, keyBytes) = KeyFileGenerator.generateUniqueKeyFile(tempDir.toFile(), "testkey")
        val creds = VaultCredentials("Master#Recovery2026!", keyBytes, keyFile.name)
        val liveFile = tempDir.resolve("live.kdbx").toFile()
        val backupMgr = RollingBackupManager(tempDir.resolve("backups").toFile())

        val v1 = repo.createNewVault("Personal")
        val e1 = VaultEntry(
            groupUuid = v1.rootGroupUuid,
            title = "GitHub",
            username = "alice",
            password = "PassV1#Strong",
            customFields = mapOf("otp" to "otpauth://totp/GitHub:alice?secret=JBSWY3DPEHPK3PXP&issuer=GitHub")
        )
        val eDeletedLater = VaultEntry(groupUuid = v1.rootGroupUuid, title = "OldMail", username = "old@mail.com", password = "P2")
        val vaultV1 = v1.copy(entries = listOf(e1, eDeletedLater))
        repo.saveToFile(liveFile, vaultV1, creds, backupMgr)

        // 修改 e1 密码、删除 eDeletedLater、新增 eNew -> 自动生成 v1 滚动快照
        val eNew = VaultEntry(groupUuid = v1.rootGroupUuid, title = "NewBank", username = "alice", password = "BankPass#99")
        val vaultV2 = v1.copy(entries = listOf(e1.copy(password = "PassV2#Rotated"), eNew))
        repo.saveToFile(liveFile, vaultV2, creds, backupMgr)

        // 额外塞入一份损坏文件与一份异库文件到备份目录测试检测能力
        tempDir.resolve("backups/corrupted_2026.kdbx").toFile().writeBytes("not-a-kdbx".toByteArray())
        val otherFile = tempDir.resolve("backups/other_vault_2026.kdbx").toFile()
        repo.saveToFile(otherFile, repo.createNewVault("Other"), creds)

        val report = VaultRecoveryInspector.inspectVaultAndBackups(
            liveVaultFile = liveFile,
            keyFile = keyFile,
            snapshots = backupMgr.listSnapshots(),
            credentials = creds,
            expectedRootUuid = v1.rootGroupUuid,
            codec = repo
        )
        assertTrue(report.liveVaultHealthy)
        assertEquals("KDBX 4.1", report.liveFormatVersion)
        assertTrue(report.keyFilePresent && report.keyFileMatched)
        assertEquals(3, report.totalSnapshots)
        assertEquals(1, report.healthySnapshots)
        assertTrue(report.snapshotResults.any { it.status == BackupCheckStatus.CORRUPTED_MAGIC })
        assertTrue(report.snapshotResults.any { it.status == BackupCheckStatus.DIFFERENT_VAULT })

        // 模拟换机只读预演
        val beforeBytes = liveFile.readBytes()
        val dryRun = VaultRecoveryInspector.dryRunRecovery(liveFile, "Master#Recovery2026!", keyFile, repo)
        assertTrue(dryRun.success)
        assertEquals(2, dryRun.entryCount)
        assertEquals(1, dryRun.totpCount)
        assertTrue(beforeBytes.contentEquals(liveFile.readBytes()))

        val badDryRun = VaultRecoveryInspector.dryRunRecovery(liveFile, "WrongPassword!", keyFile, repo)
        assertFalse(badDryRun.success)

        // 快照差异预览
        val diff = VaultRecoveryInspector.computeSnapshotDiff("snap_v1.kdbx", vaultV2, vaultV1)
        assertEquals(1, diff.entriesRestoredBySnapshot.size)
        assertEquals("OldMail", diff.entriesRestoredBySnapshot.single().title)
        assertEquals(1, diff.entriesLostIfRestored.size)
        assertEquals("NewBank", diff.entriesLostIfRestored.single().title)
        assertEquals(1, diff.modifiedEntries.size)
        assertTrue("密码" in diff.modifiedEntries.single().changedFields)
    }

    @Test
    fun `3 encrypted 2FA backup round-trip import preview plan and migration consistency check work`() {
        val base = repo.createNewVault("2FA")
        val existingAcc = VaultEntry(
            groupUuid = base.rootGroupUuid,
            title = "Cloudflare",
            username = "ops@demo.io",
            password = "StrongPassword!123"
        )
        val existingTotp = VaultEntry(
            groupUuid = base.rootGroupUuid,
            title = "GitHub",
            username = "dev@demo.io",
            customFields = mapOf("otp" to "otpauth://totp/GitHub:dev@demo.io?secret=JBSWY3DPEHPK3PXP&issuer=GitHub")
        )
        val vault = base.copy(entries = listOf(existingAcc, existingTotp))

        // 加密导出 (.vk2fa) 与解密验证
        val plainJson = TotpImporter.exportVaultTotpAsJson(vault)
        val encrypted = TotpEncryptedBackupCodec.encryptJson(plainJson, "ExportSecret#2026")
        assertTrue(TotpEncryptedBackupCodec.isEncryptedBackup(encrypted))
        assertFalse(encrypted.contains("JBSWY3DPEHPK3PXP"))

        val decryptedJson = TotpEncryptedBackupCodec.decryptToJson(encrypted, "ExportSecret#2026")
        assertEquals(plainJson, decryptedJson)
        assertThrows(Exception::class.java) {
            TotpEncryptedBackupCodec.decryptToJson(encrypted, "WrongPass#999")
        }

        // 导入预览计划（重复跳过 / 精确挂接 / 新建独立）
        val incoming = listOf(
            ParsedTotpToken("GitHub", "dev@demo.io", TotpConfig("JBSWY3DPEHPK3PXP", "GitHub", "dev@demo.io")),
            ParsedTotpToken("Cloudflare", "ops@demo.io", TotpConfig("MZXW6YTBOI", "Cloudflare", "ops@demo.io")),
            ParsedTotpToken("AWS", "admin@demo.io", TotpConfig("GEZDGNBVGY3TQOJQ", "AWS", "admin@demo.io"))
        )
        val plan = TotpImporter.planImportPreview(incoming, vault, attachToMatchingEntries = true)
        assertEquals(TotpImportDisposition.DUPLICATE_SKIP, plan[0].disposition)
        assertEquals(TotpImportDisposition.ATTACH_TO_EXISTING, plan[1].disposition)
        assertEquals(TotpImportDisposition.NEW_STANDALONE, plan[2].disposition)

        // 迁移一致性校验（验证当前周期 0 与上一周期 -1 都能命中）
        val fixedNow = 1_700_000_015_000L
        val currentCode = TotpEngine.generate(TotpConfig("JBSWY3DPEHPK3PXP"), fixedNow).code
        val prevCode = TotpEngine.generate(TotpConfig("JBSWY3DPEHPK3PXP"), fixedNow - 30_000L).code

        val exactHit = TotpImporter.verifyMigratedCodeConsistency(vault, currentCode, fixedNow)
        assertEquals(1, exactHit.size)
        assertEquals(0, exactHit.single().offsetPeriods)

        val driftedHit = TotpImporter.verifyMigratedCodeConsistency(vault, prevCode, fixedNow)
        assertEquals(1, driftedHit.size)
        assertEquals(-1, driftedHit.single().offsetPeriods)
    }
}
