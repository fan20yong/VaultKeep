package com.vaultkeep.core

import com.vaultkeep.core.crypto.MasterPasswordPolicy
import com.vaultkeep.core.crypto.TotpEncryptedBackupCodec
import com.vaultkeep.core.model.SyncConfig
import com.vaultkeep.core.model.SyncMode
import com.vaultkeep.core.sync.SyncConfigShareCodec
import com.vaultkeep.core.sync.checkedSyncBase
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Security222Test {
    @Test
    fun cleartextExceptionRequiresExactLoopback() {
        for (url in listOf("http://localhost.example.test", "http://127.0.0.1@host.test",
            "http://127.0.0.1.example.test", "http://192.168.1.2", "https://u:p@example.test",
            "https://example.test/?token=1", "http://localhost:80@host.test")) {
            assertThrows(IllegalArgumentException::class.java) { checkedSyncBase(url) }
        }
        assertEquals("http://127.0.0.1:7080", checkedSyncBase("http://127.0.0.1:7080/"))
        assertEquals("https://example.test/dav", checkedSyncBase("https://EXAMPLE.test/dav/"))
    }

    @Test
    fun transferStripsCredentialsAndRejectsLegacyCodes() {
        val codec = SyncConfigShareCodec
        val key = codec.generatePin()
        val config = SyncConfig(mode = SyncMode.WEBDAV, webDavUrl = "https://example.test",
            webDavPassword = "synthetic", lanPairingCode = key, syncEnabled = true)
        val code = codec.encode(config, key)
        val received = codec.decode(code, key)
        assertFalse(received.syncEnabled)
        assertEquals("", received.webDavPassword)
        assertEquals("", received.lanPairingCode)
        assertThrows(IllegalArgumentException::class.java) { codec.encode(config, "123456") }
        assertThrows(IllegalArgumentException::class.java) { codec.decode(code.replace("v2/", "v1/"), key) }
    }

    @Test
    fun sixCharactersForVaultOnly() {
        assertNotNull(MasterPasswordPolicy.error("r7!Yq"))
        assertNotNull(MasterPasswordPolicy.error(" r7!Yq "))
        assertNotNull(MasterPasswordPolicy.error("蓝山🌊8M"))
        assertNull(MasterPasswordPolicy.error("r7!Yq2"))
        assertNull(MasterPasswordPolicy.error("蓝山🌊8M风"))
        assertNull(MasterPasswordPolicy.error("ivory-bloom"))
        assertNotNull(MasterPasswordPolicy.backupError("ivory-bloom"))
        assertNull(MasterPasswordPolicy.backupError("ivory-bloom!"))
        assertThrows(IllegalArgumentException::class.java) { TotpEncryptedBackupCodec.encryptJson("[]", "r7!Yq2") }
    }

    @Test
    fun newPasswordsRejectShortAndRepetitiveSecrets() {
        for (weak in listOf("abcdef", "123456", "qwerty", "abcabc", "password1234", "ABCDEFabcdef", "1111111111111")) {
            assertNotNull(MasterPasswordPolicy.error(weak))
        }
        assertNull(MasterPasswordPolicy.error("Example multiword passphrase 451"))
    }
}
