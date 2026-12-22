package com.vaultkeep.app.platform

import com.vaultkeep.core.VaultVersion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OfflineUpdateTest {
    @TempDir lateinit var dir: File
    private val next = VaultVersion.NAME.split('.').let { it[0] + "." + (it[1].toInt() + 10) + ".0" }
    private fun name(version: String) = "VaultKeep-Windows-v$version"
    private fun digest(zip: File) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(zip.readBytes()))

    private fun fixture(
        version: String = next,
        cfgVersion: String = version,
        extra: String? = null,
        validExe: Boolean = true,
        large: Boolean = false
    ): File {
        val file = dir.resolve("package.zip")
        val root = name(version)
        ZipOutputStream(file.outputStream()).use { out ->
            fun entry(path: String, data: ByteArray = byteArrayOf()) {
                out.putNextEntry(ZipEntry("$root/$path"))
                out.write(data)
                out.closeEntry()
            }
            val exe = ByteArray(128)
            if (validExe) {
                exe[0] = 0x4d
                exe[1] = 0x5a
                exe[60] = 64
                byteArrayOf(0x50, 0x45, 0, 0, 0x64, 0x86.toByte()).copyInto(exe, 64)
            }
            entry("VaultKeep.exe", exe)
            entry("app/VaultKeep.cfg", listOf(
                "app.mainclass=com.vaultkeep.app.MainKt",
                "app.classpath=\$APPDIR\\composeApp-desktop.jar",
                "java-options=-Djpackage.app-version=$cfgVersion"
            ).joinToString("\r\n").toByteArray())
            entry("app/composeApp-desktop.jar", byteArrayOf(1))
            entry("app/resources/")
            entry("runtime/bin/server/jvm.dll", byteArrayOf(2))
            extra?.let { entry(it) }
            if (large) repeat(4096) { entry("f$it") }
        }
        return file
    }

    private fun reject(zip: File, hash: String = digest(zip)) {
        assertThrows(IllegalArgumentException::class.java) { OfflineUpdate.install(zip, hash, dir) }
        assertTrue(dir.listFiles()!!.none { it.name.startsWith(".vaultkeep-update-") })
    }

    @Test fun verifiesExtractsAndRefusesToOverwrite() {
        val zip = fixture()
        val old = dir.resolve(name(VaultVersion.NAME)).apply { mkdir() }
        old.resolve("marker").writeText("old")
        val installed = OfflineUpdate.install(zip, digest(zip).uppercase(), dir)
        assertEquals(name(next), installed.name)
        assertTrue(installed.resolve("app/resources").isDirectory)
        assertTrue(installed.resolve("VaultKeep.exe").isFile)
        installed.resolve("marker").writeText("new")
        reject(zip)
        assertEquals("new", installed.resolve("marker").readText())
        assertEquals("old", old.resolve("marker").readText())
    }

    @Test fun rejectsBadHashVersionLauncherAndConfiguration() {
        val zip = fixture()
        reject(zip, "")
        reject(zip, "0".repeat(64))
        reject(fixture(version = VaultVersion.NAME))
        reject(fixture(version = "0.0.1"))
        reject(fixture(cfgVersion = "0.0.1"))
        reject(fixture(validExe = false))
        reject(fixture(large = true))
        assertEquals(listOf("package.zip"), dir.list()!!.toList())
    }

    @Test fun rejectsUnsafeWindowsPathsAndCaseAliases() {
        for (path in listOf("../../escape", "..\\escape", "app/CON.txt", "app/a:stream",
            "app/alias.", "app/vaultkeep.cfg", "C:/escape", "app//other")) {
            reject(fixture(extra = path))
            assertEquals(listOf("package.zip"), dir.list()!!.toList())
        }
    }
}
