package com.vaultkeep.app.state

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.util.UUID

internal class PreferenceHistory(private val config: File) {
    private val dir = File(config.parentFile, "preferences-history")
    fun files() = dir.listFiles { file -> file.isFile && file.name.endsWith(".bak") }
        .orEmpty().sortedByDescending { it.name }

    fun preserveOriginal() {
        if (!config.exists()) return
        dir.mkdirs()
        Files.copy(config.toPath(), File(dir, "original-${UUID.randomUUID()}.json").toPath())
    }

    fun snapshot() {
        dir.mkdirs()
        val existing = files()
        val bytes = config.readBytes()
        if (existing.firstOrNull()?.readBytes()?.contentEquals(bytes) == true) return
        val stamp = maxOf(System.currentTimeMillis(), (existing.firstOrNull()?.nameWithoutExtension?.toLongOrNull() ?: 0L) + 1)
        atomicWrite(File(dir, "$stamp.bak"), bytes)
        existing.drop(4).forEach { it.delete() }
    }

    fun replace(bytes: ByteArray) = atomicWrite(config, bytes)

    private fun atomicWrite(dest: File, bytes: ByteArray) {
        dest.parentFile?.mkdirs()
        val tmp = File.createTempFile("prefs-", ".tmp", dest.parentFile)
        try {
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            try {
                Files.move(tmp.toPath(), dest.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), dest.toPath(), REPLACE_EXISTING)
            }
        } finally {
            tmp.delete()
        }
    }
}
