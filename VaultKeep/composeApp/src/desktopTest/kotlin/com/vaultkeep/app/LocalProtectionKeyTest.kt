package com.vaultkeep.app

import com.vaultkeep.app.platform.LocalProtectionKey
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LocalProtectionKeyTest {
    @Test
    fun migratesAndReopensWithoutReplacingDamagedKeys(@TempDir dir: File) {
        val target = File(dir, "new/config.key")
        val legacy = File(dir, "old.key")
        val raw = ByteArray(32) { it.toByte() }
        assertThrows(Exception::class.java) { LocalProtectionKey.load(target, legacy, false) }
        legacy.writeBytes(raw)
        assertArrayEquals(raw, LocalProtectionKey.load(target, legacy, false).encoded)
        assertFalse(legacy.exists())
        if (System.getProperty("os.name").startsWith("Windows")) {
            assertTrue(target.length() > 32)
            assertFalse(target.readBytes().toList().windowed(32).contains(raw.toList()))
        }
        assertArrayEquals(raw, LocalProtectionKey.load(target, legacy, true).encoded)
        val corrupt = target.readBytes().copyOf(17)
        target.writeBytes(corrupt)
        assertThrows(Exception::class.java) { LocalProtectionKey.load(target, legacy, true) }
        assertArrayEquals(corrupt, target.readBytes())
    }

    @Test
    fun migratesInPlaceAndGeneratesOnce(@TempDir dir: File) {
        val target = File(dir, "config.key")
        val legacy = File(dir, "unused")
        val raw = LocalProtectionKey.load(target, legacy, true).encoded
        assertEquals(32, raw.size)
        target.writeBytes(raw)
        assertArrayEquals(raw, LocalProtectionKey.load(target, legacy, false).encoded)
        assertArrayEquals(raw, LocalProtectionKey.load(target, legacy, true).encoded)
    }
}
