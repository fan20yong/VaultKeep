package com.vaultkeep.app.state

import com.vaultkeep.core.model.SyncConfig
import com.vaultkeep.core.model.SyncMode
import java.io.File
import java.util.UUID

/** Prepare the complete next state before the single durable commit. */
internal class VaultProfileManager(private val appDataDir: File) {
    fun create(name: String, category: VaultCategory, existingFile: File?): VaultProfile {
        val cleanName = name.trim().ifBlank { category.displayName }
        val profileId = "vp_" + UUID.randomUUID().toString().take(8)
        val file = existingFile ?: run {
            var candidate = File(appDataDir, "${category.filePrefix}_${profileId.takeLast(6)}.kdbx")
            var idx = 1
            while (candidate.exists()) {
                candidate = File(appDataDir, "${category.filePrefix}_${profileId.takeLast(6)}_$idx.kdbx")
                idx++
            }
            candidate
        }
        val defaultAutoLock = when (category) {
            VaultCategory.OFFLINE_ARCHIVE, VaultCategory.DEVOPS -> 120
            else -> 180
        }
        return VaultProfile(
            id = profileId,
            name = cleanName,
            category = category,
            vaultFilePath = file.absolutePath,
            syncConfig = SyncConfig(mode = SyncMode.LOCAL_ONLY),
            autoLockSeconds = defaultAutoLock,
            clipboardClearSeconds = 30
        )
    }

    fun activate(current: AppPreferences, target: VaultProfile, profiles: List<VaultProfile>): AppPreferences {
        val path = target.vaultFilePath.ifBlank {
            File(appDataDir, "${target.category.filePrefix}_${target.id}.kdbx").absolutePath
        }
        return current.copy(
            activeProfileId = target.id,
            vaultProfiles = profiles.map { if (it.id == target.id) target.copy(vaultFilePath = path) else it },
            lastVaultPath = path,
            lastKeyFilePath = target.keyFilePath,
            syncConfig = target.syncConfig,
            autoLockSeconds = target.autoLockSeconds,
            clipboardClearSeconds = target.clipboardClearSeconds
        )
    }
}
