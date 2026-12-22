package com.vaultkeep.app.platform

import com.sun.jna.platform.win32.Crypt32Util
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.*
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec

/** The file stores a user-bound DPAPI blob on Windows. Never fall back to raw bytes on DPAPI failure. */
internal object LocalProtectionKey {
    private val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    private val magic = "VKDP01".toByteArray()

    private fun open(bytes: ByteArray): ByteArray {
        if (bytes.size == 32) return bytes
        check(windows && bytes.size > 32 && bytes.take(magic.size) == magic.toList()) { "本机密钥格式损坏" }
        return Crypt32Util.cryptUnprotectData(bytes.copyOfRange(magic.size, bytes.size))
            .also { check(it.size == 32) }
    }

    private fun restrict(file: File) {
        val path = file.toPath()
        if (!windows) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
            return
        }
        val acl = checkNotNull(Files.getFileAttributeView(path, AclFileAttributeView::class.java))
        val owner = acl.owner
        val rule = AclEntry.newBuilder().setPrincipal(owner).setType(AclEntryType.ALLOW)
            .setPermissions(AclEntryPermission.values().toSet()).build()
        acl.acl = listOf(rule)
        check(acl.acl.any { it.principal() == owner && it.type() == AclEntryType.ALLOW })
    }

    @Synchronized
    fun load(target: File, legacy: File, create: Boolean): SecretKeySpec {
        val dir = target.parentFile.toPath()
        Files.createDirectories(dir)
        FileChannel.open(dir.resolve(".key.lock"), CREATE, WRITE).use { channel ->
            channel.lock().use {
                val source = when {
                    target.exists() -> target
                    legacy.exists() -> legacy
                    else -> null
                }
                check(create || source != null) { "本机保护密钥缺失" }
                val raw = source?.let { open(it.readBytes()) } ?: ByteArray(32).also(SecureRandom()::nextBytes)
                try {
                    if (source != target || (windows && source.length() == 32L)) {
                        val temp = Files.createTempFile(dir, "vk-key-", ".tmp").toFile()
                        try {
                            restrict(temp)
                            val data = if (windows) magic + Crypt32Util.cryptProtectData(raw) else raw
                            FileOutputStream(temp).use { it.write(data); it.fd.sync() }
                            val verified = open(temp.readBytes())
                            try { check(MessageDigest.isEqual(verified, raw)) } finally { verified.fill(0) }
                            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                        } finally { temp.delete() }
                    }
                    if (legacy.isFile && legacy.length() == 32L && legacy.canonicalFile != target.canonicalFile) {
                        val old = legacy.readBytes()
                        try {
                            if (MessageDigest.isEqual(old, raw)) Files.delete(legacy.toPath())
                        } finally { old.fill(0) }
                    }
                    return SecretKeySpec(raw, "AES")
                } finally { raw.fill(0) }
            }
        }
    }
}
