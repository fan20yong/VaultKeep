package com.vaultkeep.core

import com.vaultkeep.core.audit.SecurityAuditor
import com.vaultkeep.core.crypto.PasswordGenerator
import com.vaultkeep.core.model.PassphraseOptions
import com.vaultkeep.core.model.PasswordGeneratorOptions
import com.vaultkeep.core.model.PasswordStrengthLevel
import com.vaultkeep.core.model.SecurityIssueType
import com.vaultkeep.core.model.VaultData
import com.vaultkeep.core.model.VaultEntry
import com.vaultkeep.core.model.VaultGroup
import com.vaultkeep.core.model.VaultMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PasswordGeneratorAndAuditTest {

    @Test
    fun `password passphrase and pin generation respect constraints`() {
        val pwd = PasswordGenerator.generatePassword(
            PasswordGeneratorOptions(length = 20, includeUppercase = true, includeLowercase = true, includeDigits = true, includeSymbols = true)
        )
        assertEquals(20, pwd.length)
        assertTrue(pwd.any { it.isUpperCase() })
        assertTrue(pwd.any { it.isLowerCase() })
        assertTrue(pwd.any { it.isDigit() })
        assertTrue(pwd.any { !it.isLetterOrDigit() })
        assertTrue(PasswordGenerator.evaluateStrength(pwd).level >= PasswordStrengthLevel.STRONG)

        val phrase = PasswordGenerator.generatePassphrase(PassphraseOptions(wordCount = 5, separator = "-", includeNumber = true))
        assertEquals(5, phrase.split("-").size)

        val pin = PasswordGenerator.generatePin(6)
        assertEquals(6, pin.length)
        assertTrue(pin.all { it.isDigit() })
    }

    @Test
    fun `security auditor detects weak reused and stale passwords`() {
        val rootUuid = "00000000-0000-4000-8000-000000000001"
        val now = 2_000_000_000_000L
        val oldTime = now - 200L * 24 * 60 * 60 * 1000

        val vault = VaultData(
            metadata = VaultMetadata(name = "Audit"),
            rootGroupUuid = rootUuid,
            groups = listOf(VaultGroup(uuid = rootUuid, name = "Root")),
            entries = listOf(
                VaultEntry(groupUuid = rootUuid, title = "A", password = "123456", lastModifiedEpochMillis = now),
                VaultEntry(groupUuid = rootUuid, title = "B", password = "SameStrong#Password2026!", lastModifiedEpochMillis = oldTime),
                VaultEntry(groupUuid = rootUuid, title = "C", password = "SameStrong#Password2026!", lastModifiedEpochMillis = now)
            )
        )

        val report = SecurityAuditor.analyze(vault, nowEpochMillis = now)
        assertEquals(3, report.totalActiveEntries)
        assertEquals(1, report.weakCount)
        assertEquals(2, report.reusedCount)
        assertEquals(1, report.oldCount)
        assertTrue(report.issues.any { it.type == SecurityIssueType.WEAK_PASSWORD && it.entryTitle == "A" })
        assertTrue(report.issues.any { it.type == SecurityIssueType.REUSED_PASSWORD && it.entryTitle == "B" })
        assertTrue(report.issues.any { it.type == SecurityIssueType.OLD_PASSWORD && it.entryTitle == "B" })
    }
}
