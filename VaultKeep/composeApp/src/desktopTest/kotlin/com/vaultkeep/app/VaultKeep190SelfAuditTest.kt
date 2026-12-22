package com.vaultkeep.app

import com.vaultkeep.app.platform.PlatformBridge
import com.vaultkeep.app.state.SaveEntryOutcome
import com.vaultkeep.app.state.SaveEntryStatus
import com.vaultkeep.app.state.SingleEntryRecoveryMode
import com.vaultkeep.app.state.VaultAppController
import com.vaultkeep.core.audit.SecurityAuditor
import com.vaultkeep.core.backup.BackupSnapshotInfo
import com.vaultkeep.core.crypto.KdbxVaultRepository
import com.vaultkeep.core.model.SecurityIssueType
import com.vaultkeep.core.model.SyncConfig
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.model.SyncResult
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.sync.SyncBaselineStore
import com.vaultkeep.core.sync.SyncIntent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import javax.swing.SwingUtilities

/**
 * 1.9.0 对抗式自审：真实控制器 + 真实 KDBX + 假平台桥，
 * 仅使用本机临时目录，绝不联网、绝不触碰任何外部服务。
 *
 * 覆盖 F01 保存结果回调与三方合并、F02 只读同步诊断、F03 单条目快照恢复、
 * F11 改密时间戳可信审计、C03 配置持久化失败零副作用、C01 配置代次门禁、A06 恢复挂起日志。
 */
class VaultKeep190SelfAuditTest {
    private val repo = KdbxVaultRepository(1024UL * 1024UL, 2UL, 1U)
    private val creds = VaultCredentials("only-a-synthetic-fixture")
    private val blank = repo.createNewVault("Synthetic")
    private val a = VaultEntry(
        groupUuid = blank.rootGroupUuid,
        title = "A",
        username = "user-a",
        password = "orig-pw",
        notes = "a0",
        lastModifiedEpochMillis = 1_700_000_000_000L
    )
    private val b = VaultEntry(
        groupUuid = blank.rootGroupUuid,
        title = "B",
        username = "user-b",
        password = "b-pw",
        notes = "b0",
        lastModifiedEpochMillis = 1_700_000_000_000L
    )
    private val data = blank.copy(entries = listOf(a, b))
    private lateinit var app: VaultAppController

    private fun edt(f: () -> Unit) = SwingUtilities.invokeAndWait { f() }

    private fun until(reason: String, ok: () -> Boolean) {
        val limit = System.nanoTime() + 20_000_000_000L
        while (System.nanoTime() < limit) {
            var yes = false
            edt { yes = ok() }
            if (yes) return
            Thread.sleep(25)
        }
        throw AssertionError("timeout: " + reason)
    }

    private fun newPlatform(dir: Path, protect: (String) -> String = { it }): PlatformBridge {
        return Proxy.newProxyInstance(
            PlatformBridge::class.java.classLoader,
            arrayOf(PlatformBridge::class.java)
        ) { _, m, p ->
            when (m.name) {
                "defaultAppDataDir" -> dir.toFile()
                "getPlatformName" -> "isolated"
                "protectLocalSecret" -> protect(p!![0] as String)
                "unprotectLocalSecret" -> p!![0]
                "isDesktop", "getIsDesktop", "getSupportsBiometric", "hasSavedBiometricUnlock" -> false
                "clearClipboardNow" -> null
                else -> error("unexpected test platform operation: " + m.name)
            }
        } as PlatformBridge
    }

    private fun start(
        dir: Path,
        vault: VaultData = data,
        platform: PlatformBridge = newPlatform(dir)
    ) {
        val local = dir.resolve("local.kdbx").toFile()
        repo.saveToFile(local, vault, creds)
        edt {
            app = VaultAppController(platform)
            app.selectVaultFile(local)
            app.unlockVault(creds.masterPassword)
        }
        until("unlock") { app.isUnlocked && !app.isBusy }
    }

    @AfterEach
    fun finish() {
        if (::app.isInitialized) edt { app.lockVault() }
    }

    private fun saveOutcome(e: VaultEntry, isNew: Boolean, base: VaultEntry? = null): SaveEntryOutcome {
        var outcome: SaveEntryOutcome? = null
        edt { app.saveEntry(e, isNew, base) { outcome = it } }
        until("save outcome callback") { outcome != null }
        return outcome!!
    }

    private fun recover(
        snapshot: BackupSnapshotInfo,
        uuid: String,
        mode: SingleEntryRecoveryMode,
        fields: Set<String> = emptySet()
    ): SaveEntryOutcome {
        var outcome: SaveEntryOutcome? = null
        edt { app.recoverSingleEntryFromSnapshot(snapshot, uuid, mode, fields) { outcome = it } }
        until("single-entry snapshot recovery") { outcome != null }
        return outcome!!
    }

    private fun reload() = repo.loadFromFile(app.currentVaultFile, creds)

    private fun storageKey() = SyncBaselineStore.storageKeyFor(data.rootGroupUuid, app.currentVaultFile)

    private fun metaPath(dir: Path) = dir.resolve("sync_baselines").resolve(storageKey() + ".meta.json")

    private fun <T> privateField(target: Any, name: String): T {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(target) as T
    }

    /** 逐项比对用户可见内容，避免 KDBX 时间戳精度差异造成误报。 */
    private fun assertEntryContentEquals(before: VaultEntry, after: VaultEntry, label: String) {
        assertEquals(before.title, after.title, "$label 标题被改动")
        assertEquals(before.username, after.username, "$label 账号被改动")
        assertEquals(before.password, after.password, "$label 密码被改动")
        assertEquals(before.url, after.url, "$label 网址被改动")
        assertEquals(before.notes, after.notes, "$label 备注被改动")
        assertEquals(before.tags, after.tags, "$label 标签被改动")
        assertEquals(before.groupUuid, after.groupUuid, "$label 分组被改动")
        assertEquals(before.customFields, after.customFields, "$label 自定义字段被改动")
        assertEquals(before.history.size, after.history.size, "$label 历史条数被改动")
    }

    // 1
    @Test
    fun f01SaveCallbackDeliversStatusAndIdempotentCreate(@TempDir dir: Path) {
        start(dir)

        // 锁库状态：回调必须明确 LOCKED_OR_STALE，且绝不落盘
        var locked: SaveEntryOutcome? = null
        edt {
            app.lockVault()
            app.saveEntry(a.copy(title = "locked-draft"), false) { locked = it }
        }
        assertEquals(SaveEntryStatus.LOCKED_OR_STALE, locked?.status, "锁库保存未返回 LOCKED_OR_STALE")

        edt { app.unlockVault(creds.masterPassword) }
        until("re-unlock") { app.isUnlocked && !app.isBusy }

        val fixedUuid = "11111111-2222-3333-4444-555555555555"
        val e = VaultEntry(
            uuid = fixedUuid,
            groupUuid = data.rootGroupUuid,
            title = "E",
            username = "user-e",
            password = "e-pw",
            notes = "e0",
            lastModifiedEpochMillis = 1_700_000_000_000L
        )

        val created = saveOutcome(e, isNew = true)
        assertEquals(SaveEntryStatus.SAVED, created.status, created.message)
        assertEquals(fixedUuid, created.savedEntry?.uuid, "回调未带回真实保存条目")

        // 同 UUID 同内容重复新建：幂等跳过，库中恰好 1 条
        val duplicate = saveOutcome(e, isNew = true)
        assertEquals(SaveEntryStatus.NO_CHANGE, duplicate.status, duplicate.message)
        assertEquals(1, reload().entries.count { it.uuid == fixedUuid }, "重复新建产生了多条同 UUID 条目")

        // 同 UUID 不同密码：冲突待复核，原条目不得被覆盖
        val conflicting = saveOutcome(e.copy(password = "different-pw"), isNew = true)
        assertEquals(SaveEntryStatus.CONFLICT_NEEDS_REVIEW, conflicting.status, conflicting.message)
        val stillOriginal = reload().entries.single { it.uuid == fixedUuid }
        assertEquals("e-pw", stillOriginal.password, "冲突提交覆盖了原条目")

        // 元数据路径被目录占用：保存必须失败且磁盘/内存均零改动
        val meta = metaPath(dir)
        Files.deleteIfExists(meta)
        Files.createDirectories(meta)
        val notesBefore = reload().entries.single { it.uuid == a.uuid }.notes
        val blocked = saveOutcome(
            app.vaultData!!.entries.single { it.uuid == a.uuid }.copy(notes = "must-not-land"),
            isNew = false
        )
        assertEquals(SaveEntryStatus.METADATA_WRITE_FAILED, blocked.status, blocked.message)
        assertEquals(notesBefore, reload().entries.single { it.uuid == a.uuid }.notes, "元数据失败仍写入了磁盘")
        assertEquals(
            notesBefore,
            app.vaultData!!.entries.single { it.uuid == a.uuid }.notes,
            "元数据失败仍改动了内存模型"
        )
        assertTrue(app.isUnlocked, "元数据失败把密码库错误地锁定了")
    }

    // 2
    @Test
    fun f01BaseSnapshotDetectsStaleConflictAndMergesDisjointFields(@TempDir dir: Path) {
        start(dir)
        val baseSnapshot = a

        val first = saveOutcome(a.copy(password = "new-pwd-v2"), isNew = false)
        assertEquals(SaveEntryStatus.SAVED, first.status, first.message)
        assertEquals("new-pwd-v2", reload().entries.single { it.uuid == a.uuid }.password)

        // 旧表单只改备注：三方合并必须同时保留新密码与旧表单的备注
        val merged = saveOutcome(a.copy(notes = "note-from-old-form"), isNew = false, base = baseSnapshot)
        assertEquals(SaveEntryStatus.SAVED, merged.status, merged.message)
        val afterMerge = reload().entries.single { it.uuid == a.uuid }
        assertEquals("new-pwd-v2", afterMerge.password, "旧表单重置了更新的密码")
        assertEquals("note-from-old-form", afterMerge.notes, "无冲突的备注修改未合并")

        // 旧表单同时改密码：必须判为冲突，且最新密码完好无损
        val conflict = saveOutcome(
            a.copy(password = "conflicting-pwd"),
            isNew = false,
            base = baseSnapshot
        )
        assertEquals(SaveEntryStatus.CONFLICT_NEEDS_REVIEW, conflict.status, conflict.message)
        val afterConflict = reload().entries.single { it.uuid == a.uuid }
        assertEquals("new-pwd-v2", afterConflict.password, "冲突提交覆盖了最新密码")
        assertEquals("note-from-old-form", afterConflict.notes, "冲突提交回滚了已合并的备注")
    }

    // 3
    @Test
    fun f02SyncDiagnosticsPriorityAndNeverClearsRestoreHold(@TempDir dir: Path) {
        start(dir)

        val localOnly = app.diagnoseSyncStatus()
        assertTrue(localOnly.isBlocked, "纯本地模式未被判定为阻塞")
        assertTrue(localOnly.primaryReason.contains("纯本地"), localOnly.primaryReason)

        val remoteDir = Files.createDirectories(dir.resolve("remote"))
        val folderDisabled = app.preferences.syncConfig.copy(
            mode = SyncMode.LOCAL_FOLDER,
            localFolderPath = remoteDir.toAbsolutePath().toString(),
            syncEnabled = false
        )
        var persisted = false
        edt { persisted = app.updateSyncConfig(folderDisabled) }
        assertTrue(persisted, "初始 LOCAL_FOLDER 配置未能持久化")
        val disabled = app.diagnoseSyncStatus()
        assertTrue(disabled.isBlocked, "同步总开关关闭时未被判定为阻塞")
        assertTrue(disabled.primaryReason.contains("总开关"), disabled.primaryReason)

        edt { persisted = app.updateSyncConfig(folderDisabled.copy(syncEnabled = true)) }
        assertTrue(persisted)
        val healthy = app.diagnoseSyncStatus()
        assertFalse(healthy.isBlocked, healthy.primaryReason)
        assertFalse(healthy.hasDeviceReceipts, "未拉取回执时不得声称存在设备回执")
        assertTrue(
            healthy.detail.contains("尚未拉取到其他设备回执"),
            "诊断详情未诚实说明回执缺失：" + healthy.detail
        )

        val snapshotFile = dir.resolve("restore-hold-snapshot.kdbx").toFile()
        repo.saveToFile(snapshotFile, reload(), creds)
        edt {
            app.restoreFromSnapshot(
                BackupSnapshotInfo(snapshotFile, snapshotFile.length(), snapshotFile.lastModified())
            )
        }
        until("restore hold") { app.awaitingRestoreApproval && !app.isBusy }

        val holding = app.diagnoseSyncStatus()
        assertTrue(holding.isBlocked, "恢复待审批状态下未被判定为阻塞")
        assertTrue(holding.awaitingRestoreApproval, "诊断报告未反映恢复挂起")
        assertTrue(holding.primaryReason.contains("快照恢复"), holding.primaryReason)
        assertTrue(app.awaitingRestoreApproval, "只读诊断悄悄清掉了恢复挂起门禁")
    }

    // 4
    @Test
    fun f03SingleEntryRecoveryRestoresDeletedAsNewCopyAndFieldOnlyWithoutTouchingOtherEntries(@TempDir dir: Path) {
        val root = blank.rootGroupUuid
        val targetDeleted = VaultEntry(
            groupUuid = root,
            title = "TargetDeleted",
            username = "u-del",
            password = "deleted-secret",
            notes = "deleted-note",
            lastModifiedEpochMillis = 1_700_000_000_000L
        )
        val targetModified = VaultEntry(
            groupUuid = root,
            title = "TargetModified",
            username = "u-mod",
            password = "mod-pwd-orig",
            notes = "mod-note-orig",
            lastModifiedEpochMillis = 1_700_000_000_000L
        )
        val keeps = (1..10).map { i ->
            VaultEntry(
                groupUuid = root,
                title = "Keep$i",
                username = "keep-$i",
                password = "keep-$i-pw",
                notes = "keep-$i-note",
                lastModifiedEpochMillis = 1_700_000_000_000L
            )
        }
        val initial = blank.copy(entries = listOf(targetDeleted, targetModified) + keeps)
        start(dir, initial)

        val snapFile = dir.resolve("snap-12-entries.kdbx").toFile()
        repo.saveToFile(snapFile, initial, creds)
        val snap = BackupSnapshotInfo(snapFile, snapFile.length(), snapFile.lastModified())

        edt { app.permanentlyDeleteEntry(targetDeleted.uuid) }
        until("permanent delete") { !app.isBusy }
        val currentModified = app.vaultData!!.entries.single { it.uuid == targetModified.uuid }
        assertEquals(
            SaveEntryStatus.SAVED,
            saveOutcome(currentModified.copy(password = "cur-pwd", notes = "cur-note"), isNew = false).status
        )
        val brandNew = VaultEntry(
            groupUuid = root,
            title = "BrandNew",
            username = "u-new",
            password = "brand-pw",
            notes = "brand-note"
        )
        assertEquals(SaveEntryStatus.SAVED, saveOutcome(brandNew, isNew = true).status)

        var beforeRecovery: Map<String, VaultEntry> = emptyMap()
        edt { beforeRecovery = app.vaultData!!.entries.associateBy { it.uuid } }
        assertFalse(beforeRecovery.containsKey(targetDeleted.uuid), "永久删除后条目仍在库中")

        val copied = recover(snap, targetDeleted.uuid, SingleEntryRecoveryMode.RESTORE_AS_NEW_COPY)
        assertEquals(SaveEntryStatus.SAVED, copied.status, copied.message)

        var afterCopy: Map<String, VaultEntry> = emptyMap()
        edt { afterCopy = app.vaultData!!.entries.associateBy { it.uuid } }
        assertEquals(beforeRecovery.size + 1, afterCopy.size, "新副本恢复未恰好新增 1 条")
        val copyEntry = afterCopy.values.single { it.title == "TargetDeleted（快照恢复）" }
        assertNotEquals(targetDeleted.uuid, copyEntry.uuid, "新副本复用了被删除的原 UUID")
        assertEquals("deleted-secret", copyEntry.password, "快照中的原密码未被完整找回")

        val diskAfterCopy = reload()
        assertTrue(
            diskAfterCopy.deletedObjects.any { it.uuid == targetDeleted.uuid },
            "局部恢复抹掉了原 UUID 的删除墓碑"
        )
        keeps.forEach { keep ->
            assertEntryContentEquals(
                beforeRecovery.getValue(keep.uuid),
                afterCopy.getValue(keep.uuid),
                keep.title
            )
        }
        assertEntryContentEquals(beforeRecovery.getValue(brandNew.uuid), afterCopy.getValue(brandNew.uuid), "BrandNew")
        assertFalse(app.awaitingRestoreApproval, "局部恢复错误地置位了全局恢复挂起")

        var beforeFieldRestore: Map<String, VaultEntry> = emptyMap()
        edt { beforeFieldRestore = app.vaultData!!.entries.associateBy { it.uuid } }

        val fieldOutcome = recover(
            snap,
            targetModified.uuid,
            SingleEntryRecoveryMode.RESTORE_FIELDS_ONLY,
            setOf("password")
        )
        assertEquals(SaveEntryStatus.SAVED, fieldOutcome.status, fieldOutcome.message)

        var afterFieldRestore: Map<String, VaultEntry> = emptyMap()
        edt { afterFieldRestore = app.vaultData!!.entries.associateBy { it.uuid } }
        val restoredFields = afterFieldRestore.getValue(targetModified.uuid)
        assertEquals("mod-pwd-orig", restoredFields.password, "所选密码字段未从快照恢复")
        assertEquals("cur-note", restoredFields.notes, "未选择的备注字段被一并覆盖")
        assertTrue(
            restoredFields.history.any { it.password == "cur-pwd" },
            "恢复前的密码版本未留档历史"
        )
        beforeFieldRestore.values.filter { it.uuid != targetModified.uuid }.forEach { before ->
            assertEntryContentEquals(
                before,
                afterFieldRestore.getValue(before.uuid),
                "字段恢复误改了 ${before.title}"
            )
        }
        assertEquals(beforeFieldRestore.size, afterFieldRestore.size, "字段恢复增删了条目")
        assertFalse(app.awaitingRestoreApproval, "字段级恢复错误地置位了全局恢复挂起")
    }

    // 5
    @Test
    fun f11CredibleSecurityAuditTracksPasswordChangeIndependentlyFromNoteEdits(@TempDir dir: Path) {
        start(dir, blank.copy(entries = emptyList()))
        val strongPassword = "K9#vM2!qL7@pR4&xW8"
        val entry = VaultEntry(
            groupUuid = blank.rootGroupUuid,
            title = "StrongOnly",
            username = "u",
            password = strongPassword
        )
        val created = saveOutcome(entry, isNew = true)
        assertEquals(SaveEntryStatus.SAVED, created.status, created.message)
        assertNotNull(
            created.savedEntry?.customFields?.get(VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT),
            "新建强密码条目未写入改密时间戳"
        )

        val now = System.currentTimeMillis()
        val staleStamp = now - 250L * 24 * 60 * 60 * 1000
        val stored = reload()
        repo.saveToFile(
            app.currentVaultFile,
            stored.copy(
                entries = stored.entries.map {
                    if (it.uuid == entry.uuid) {
                        it.copy(
                            customFields = it.customFields +
                                (VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT to staleStamp.toString())
                        )
                    } else {
                        it
                    }
                }
            ),
            creds
        )
        edt { app.lockVault() }
        edt { app.unlockVault(creds.masterPassword) }
        until("reload stale stamp") { app.isUnlocked && !app.isBusy }

        var vault: VaultData? = null
        edt { vault = app.vaultData }
        val staleEntry = vault!!.entries.single { it.uuid == entry.uuid }
        assertEquals(
            staleStamp.toString(),
            staleEntry.customFields[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT],
            "磁盘上的 250 天前时间戳未生效"
        )

        val auditOld = SecurityAuditor.analyze(vault!!, now)
        assertEquals(1, auditOld.totalActiveEntries)
        assertEquals(1, auditOld.oldCount, "超过 180 天未改密未被计入提示")
        assertTrue(
            auditOld.issues.any { it.type == SecurityIssueType.OLD_PASSWORD },
            "缺少 OLD_PASSWORD 提示"
        )
        assertEquals(100, auditOld.healthScore, "过期提示不应扣减健康分")

        // 仅改备注：改密时间戳必须保持 250 天前原值
        val noteEdit = saveOutcome(staleEntry.copy(notes = "note-only-edit"), isNew = false)
        assertEquals(SaveEntryStatus.SAVED, noteEdit.status, noteEdit.message)
        val stampAfterNoteEdit = reload().entries.single { it.uuid == entry.uuid }
            .customFields[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT]
        assertEquals(staleStamp.toString(), stampAfterNoteEdit, "仅改备注却刷新了改密时间戳")

        // 真正改密：时间戳刷新为本次操作时间
        val beforePasswordChange = System.currentTimeMillis()
        val changed = saveOutcome(noteEdit.savedEntry!!.copy(password = "N7\$wQ3!zR8@tY5&uI2"), isNew = false)
        assertEquals(SaveEntryStatus.SAVED, changed.status, changed.message)
        val refreshed = reload().entries.single { it.uuid == entry.uuid }
            .customFields[VaultEntry.CUSTOM_FIELD_PWD_CHANGED_AT]?.toLongOrNull()
        assertNotNull(refreshed, "真实改密后没有改密时间戳")
        assertTrue(
            refreshed!! >= beforePasswordChange && refreshed <= System.currentTimeMillis() + 5_000L,
            "改密时间戳未刷新为当前时间：$refreshed"
        )

        var latest: VaultData? = null
        edt { latest = app.vaultData }
        val auditFresh = SecurityAuditor.analyze(latest!!, System.currentTimeMillis())
        assertEquals(0, auditFresh.oldCount, "刚改密的条目仍被计为过期")
        assertEquals(100, auditFresh.healthScore)
    }

    // 6
    @Test
    fun c03FailedSyncConfigPersistHasZeroSideEffects(@TempDir dir: Path) {
        var protectFailure: String? = null
        val platform = newPlatform(dir) { plaintext ->
            val failure = protectFailure
            if (failure != null) throw IllegalStateException(failure) else plaintext
        }
        start(dir, data, platform)

        val remoteDir = Files.createDirectories(dir.resolve("remote"))
        val folderConfig = app.preferences.syncConfig.copy(
            mode = SyncMode.LOCAL_FOLDER,
            localFolderPath = remoteDir.toAbsolutePath().toString(),
            syncEnabled = true
        )
        var persisted = false
        edt { persisted = app.updateSyncConfig(folderConfig) }
        assertTrue(persisted, "本地文件夹同步配置未能成功加密持久化")

        val store = SyncBaselineStore(dir.resolve("sync_baselines").toFile())
        val vaultUuid = data.rootGroupUuid
        val storageKey = storageKey()
        var vault: VaultData? = null
        edt { vault = app.vaultData }
        val metaBeforeSync = store.loadMetadata(vaultUuid, storageKey)
        store.commitSyncResult(
            vaultUuid = vaultUuid,
            result = SyncResult(
                success = true,
                message = "synthetic baseline fixture",
                remoteEtag = "v5",
                confirmedRemoteBytes = repo.encodeToBytes(vault!!, creds)
            ),
            startedLocalRevision = metaBeforeSync.localRevision,
            remoteBindingKey = SyncBaselineStore.bindingKeyFor(folderConfig),
            storageKey = storageKey
        )
        assertEquals("v5", store.loadMetadata(vaultUuid, storageKey).confirmedEtag)

        // 重启解锁：必须从落盘基线恢复 lastSyncedEtag
        edt { app.lockVault() }
        edt { app.unlockVault(creds.masterPassword) }
        until("restart unlock") { app.isUnlocked && !app.isBusy }
        assertEquals("v5", privateField<String?>(app, "lastSyncedEtag"), "重启后未恢复已确认的远端 etag")

        val before = store.loadMetadata(vaultUuid, storageKey)
        assertTrue(before.remoteBindingKey.isNotBlank(), "基线未记录远端绑定键")

        protectFailure = "dpapi unavailable"
        var updated = true
        edt {
            updated = app.updateSyncConfig(
                SyncConfig(mode = SyncMode.WEBDAV, webDavUrl = "https://other.example/dav")
            )
        }
        assertFalse(updated, "加密持久化失败时 updateSyncConfig 仍返回成功")
        assertEquals(
            SyncMode.LOCAL_FOLDER,
            app.preferences.syncConfig.mode,
            "持久化失败却改动了生效配置"
        )

        val after = store.loadMetadata(vaultUuid, storageKey)
        assertEquals("v5", after.confirmedEtag, "失败的配置切换清空了已确认 etag")
        assertEquals(before.remoteBindingKey, after.remoteBindingKey, "失败的配置切换清空了远端绑定键")
        assertEquals(before.confirmedLocalRevision, after.confirmedLocalRevision, "失败的配置切换改动了已确认修订号")
    }

    // 7
    @Test
    fun c01DisablingSyncConfigIncrementsGenerationAndBlocksSync(@TempDir dir: Path) {
        start(dir)
        val remoteDir = Files.createDirectories(dir.resolve("remote"))
        val remoteFile = remoteDir.resolve("vault.kdbx")
        val sentinel = "remote-sentinel-bytes".toByteArray(Charsets.UTF_8)
        Files.write(remoteFile, sentinel)

        val enabledConfig = app.preferences.syncConfig.copy(
            mode = SyncMode.LOCAL_FOLDER,
            localFolderPath = remoteDir.toAbsolutePath().toString(),
            syncEnabled = true
        )
        var persisted = false
        edt { persisted = app.updateSyncConfig(enabledConfig) }
        assertTrue(persisted)

        val generationBefore = privateField<AtomicLong>(app, "syncConfigGeneration").get()
        edt { persisted = app.updateSyncConfig(enabledConfig.copy(syncEnabled = false)) }
        assertTrue(persisted)
        val generationAfter = privateField<AtomicLong>(app, "syncConfigGeneration").get()
        assertEquals(generationBefore + 1L, generationAfter, "关闭总开关未递增同步配置代次")

        edt { app.syncNow(intent = SyncIntent.MANUAL) }
        until("manual sync gate") { !app.isBusy }
        assertTrue(
            Files.readAllBytes(remoteFile).contentEquals(sentinel),
            "总开关关闭后仍向远端目录写入/覆盖了文件"
        )
        assertEquals(1L, Files.list(remoteDir).use { it.count() }, "远端目录出现了额外同步文件")
        assertTrue(
            app.snackbarMessage.orEmpty().contains("同步总开关已关闭"),
            "门禁拦截未给出可解释提示：" + app.snackbarMessage
        )
    }

    // 8
    @Test
    fun a06SecondFailedRestorePreservesPriorRestoreHoldJournal(@TempDir dir: Path) {
        val store = SyncBaselineStore(dir.resolve("sync_baselines").toFile())
        val vaultUuid = blank.rootGroupUuid
        val safeKey = vaultUuid.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val metaFile = dir.resolve("sync_baselines").resolve(safeKey + ".meta.json")
        val holdFile = dir.resolve("restore_holds").resolve(safeKey + ".hold.json")

        store.prepareRestoreHold(vaultUuid)
        assertTrue(Files.isRegularFile(metaFile), "第一次恢复挂起未生成 .meta.json")
        assertTrue(Files.isRegularFile(holdFile), "第一次恢复挂起未生成 .hold.json")
        assertTrue(Files.size(holdFile) > 0L, "独立恢复挂起日志为空")
        assertTrue(store.loadMetadataDetailed(vaultUuid).metadata.awaitingRestoreApproval)

        Files.delete(metaFile)
        Files.createDirectories(metaFile)

        val failure = assertThrows(IOException::class.java) {
            store.prepareRestoreHold(vaultUuid)
            Unit
        }
        assertTrue(
            failure.message.orEmpty().contains("元数据"),
            "第二次恢复失败原因不明确：" + failure.message
        )

        assertTrue(Files.isRegularFile(holdFile), "第二次失败后独立 .hold.json 被破坏/删除")
        assertTrue(Files.size(holdFile) > 0L, "第二次失败后独立 .hold.json 被截断")
        assertTrue(
            String(Files.readAllBytes(holdFile), Charsets.UTF_8).contains(vaultUuid),
            "残留的 .hold.json 内容已不属于当前密码库"
        )
        val detailed = store.loadMetadataDetailed(vaultUuid)
        assertTrue(detailed.corrupted, "元数据目录占用未被标记为损坏")
        assertTrue(
            detailed.metadata.awaitingRestoreApproval,
            "第二次恢复失败后丢失了先前的恢复挂起门禁"
        )
    }
}
