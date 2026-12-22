package com.vaultkeep.app

import com.vaultkeep.app.platform.*
import com.vaultkeep.app.state.*
import com.vaultkeep.core.mail.MailMessage
import com.vaultkeep.core.mail.MailFolder
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.Base64
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class VaultKeep220ReliabilityTest {
    @TempDir lateinit var dir: Path
    private var unavailable = false
    private val config get() = dir.resolve("preferences.json").toFile()
    private fun platform() = Proxy.newProxyInstance(
        PlatformBridge::class.java.classLoader, arrayOf(PlatformBridge::class.java)
    ) { _, method, args ->
        when (method.name) {
            "defaultAppDataDir" -> dir.toFile()
            "protectLocalSecret" -> {
                check(!unavailable)
                "enc:v1:" + Base64.getEncoder().encodeToString(args!![0].toString().toByteArray())
            }
            "unprotectLocalSecret" -> {
                val input = args!![0].toString()
                if (!input.startsWith("enc:v1:")) input else if (unavailable) ""
                else String(Base64.getDecoder().decode(input.removePrefix("enc:v1:")))
            }
            "getPlatformName" -> "test"
            "getSupportsBiometric", "isDesktop", "hasSavedBiometricUnlock" -> false
            "clearClipboardNow" -> null
            else -> error(method.name)
        }
    } as PlatformBridge

    @Test fun failedProfileTransitionsPreserveOldState() {
        val app = VaultAppController(platform())
        val first = app.activeProfile
        app.createVaultProfile("B", VaultCategory.WORK, File(dir.toFile(), "B.kdbx"))
        val old = app.preferences
        val file = app.currentVaultFile
        val data = config.readBytes()
        unavailable = true
        app.switchToVaultProfile(first.id)
        app.selectVaultFile(File(dir.toFile(), "uncommitted.kdbx"))
        app.selectKeyFile(File(dir.toFile(), "uncommitted.keyx"))
        app.removeVaultProfile(old.activeProfileId)
        app.createVaultProfile("C", VaultCategory.DEVOPS)
        app.renameVaultProfile(old.activeProfileId, "C")
        app.updateMailboxProxyUrl("direct")
        app.updateMailboxFetchLimit(197)
        assertEquals(old, app.preferences)
        assertEquals(old.mailboxFetchLimit, app.mailboxFetchLimit)
        assertEquals(file, app.currentVaultFile)
        assertNull(app.selectedKeyFile)
        assertArrayEquals(data, config.readBytes())
        assertTrue(app.snackbarMessage.orEmpty().contains("失败"))
    }

    @Test fun oneCommitForActiveRemovalAndSwitch() {
        val app = VaultAppController(platform())
        val first = app.activeProfile
        app.createVaultProfile("B", VaultCategory.WORK)
        app.updateAutoLockSeconds(60)
        app.switchToVaultProfile(first.id)
        assertEquals(first.autoLockSeconds, app.preferences.autoLockSeconds)
        app.removeVaultProfile(first.id)
        val restored = VaultAppController(platform())
        assertEquals("B", restored.activeProfile.name)
        assertEquals(60, restored.preferences.autoLockSeconds)
        assertEquals(app.currentVaultFile, restored.currentVaultFile)
        assertEquals(1, restored.vaultProfiles.size)
    }

    @Test fun invalidPreferencesSurviveStartupAndRecoverySkipsCorruptHistory() {
        val app = VaultAppController(platform())
        for (i in 1..9) app.updateAutoLockSeconds(i * 10)
        val files = dir.resolve("preferences-history").toFile().listFiles()!!.sortedByDescending { it.name }
        assertEquals(5, files.size)
        files.first().writeText("{")
        config.writeText("broken")
        val other = VaultAppController(platform())
        assertNotNull(other.preferenceProblem)
        other.updateAutoLockSeconds(10)
        assertEquals("broken", config.readText())
        other.recoverPreferences(false)
        assertNull(other.preferenceProblem)
        assertEquals(70, other.preferences.autoLockSeconds)
        assertEquals(70, VaultAppController(platform()).preferences.autoLockSeconds)
        assertTrue(files.first().parentFile.listFiles()!!.any { it.name.startsWith("original-") && it.readText() == "broken" })
    }

    @Test fun lostKeyDoesNotReplaceExistingSecrets() {
        val original = VaultAppController(platform())
        val bytes = config.readBytes()
        unavailable = true
        val retry = VaultAppController(platform())
        assertTrue(retry.preferenceProblem.orEmpty().contains("密钥"))
        assertArrayEquals(bytes, config.readBytes())
        unavailable = false
        retry.recoverPreferences()
        assertEquals(original.preferences, retry.preferences)
        assertNull(retry.preferenceProblem)
    }

    @Test fun resetOnlyOnExplicitRequest() {
        config.writeText("invalid")
        val app = VaultAppController(platform())
        app.recoverPreferences(false)
        assertNotNull(app.preferenceProblem)
        assertEquals("invalid", config.readText())
        app.recoverPreferences(true)
        assertNull(app.preferenceProblem)
        assertEquals(app.preferences, VaultAppController(platform()).preferences)
    }

    @Test fun exportRejectsProtectedFilesAndHandlesCancellation() {
        val target = dir.resolve("personal.kdbx").toFile()
        target.writeText("original")
        assertThrows(IllegalArgumentException::class.java) {
            SafeExport.write(target, ExportKind.KDBX, listOf(target), true) { error("must not run") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SafeExport.write(target, ExportKind.JSON, emptyList(), true) { error("must not run") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SafeExport.write(target, ExportKind.KDBX, emptyList(), false) { error("must not run") }
        }
        assertThrows(IllegalStateException::class.java) {
            SafeExport.write(target, ExportKind.KDBX, emptyList(), true) { error("locked") }
        }
        assertEquals("original", target.readText())
    }

    @Test fun exportLabelsAndContentFollowFileType() {
        for (kind in ExportKind.entries) {
            val target = dir.resolve("copy." + kind.extension).toFile()
            val bytes = "example".toByteArray()
            val msg = SafeExport.write(target, kind, emptyList(), false) { bytes }
            assertTrue(bytes.all { it == 0.toByte() })
            assertEquals("example", target.readText())
            val plain = kind in listOf(ExportKind.TXT, ExportKind.JSON, ExportKind.KEY_FILE)
            assertEquals(plain, msg.contains("明文"))
            assertEquals(!plain, msg.contains("加密"))
            SafeExport.write(target, kind, emptyList(), true) { "replaced".toByteArray() }
            assertEquals("replaced", target.readText())
        }
    }

    @Test fun mailboxFoldersKeepIndependentLimitsAndRejectStaleTickets() {
        val manager = MailboxManager()
        val ticket = manager.start("account")
        assertNotEquals(ticket, manager.start("account"))
        manager.invalidate(null)
        assertNull(manager["account"])
        fun rows(folder: MailFolder, offset: Long) = (1..200).map {
            MailMessage("$it", folder, "test", "", "", emptyList(), offset + it, "", "", "", emptyList(), false)
        }
        val both = manager.merge(rows(MailFolder.INBOX, 500L), rows(MailFolder.JUNK, 0L), MailFolder.JUNK, 900L)
        assertEquals(400, both.size)
        assertEquals(200, both.count { it.folder == MailFolder.JUNK })
        assertEquals(200, manager.merge(both, emptyList(), MailFolder.INBOX, 999L).size)
    }

    @Test fun idleTimeDoesNotDependOnWallClock() {
        var nanos = 0L
        val session = VaultSessionManager { nanos }
        nanos += 60_000_000_000L
        assertTrue(session.isExpired(60))
        assertFalse(session.isExpired(0))
        session.recordActivity()
        assertFalse(session.isExpired(60))
    }

    @Test fun emptyDocumentIsNotMistakenForFirstRun() {
        config.writeText("{}")
        val app = VaultAppController(platform())
        assertNotNull(app.preferenceProblem)
        assertEquals("{}", config.readText())
    }
}
