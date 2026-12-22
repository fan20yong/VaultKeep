package com.vaultkeep.core.crypto

import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 生成标准 KeePass 2.0 XML 密钥文件（.keyx），完全兼容 KeePassXC / KeePassDX / Kotpass。
 *
 * 安全保证：
 * - generateAndSave 采用排他创建（CREATE_NEW），绝不覆盖已存在的密钥文件，防止误操作导致永久丢失原密钥！
 * - 如需生成新密钥文件，可使用 generateUniqueKeyFile 自动分配独立时间戳文件名。
 */
object KeyFileGenerator {
    private val secureRandom = SecureRandom()
    private val nameFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
        .withZone(ZoneId.systemDefault())

    fun generateKeyFileXmlBytes(): ByteArray {
        val rawKey = ByteArray(32)
        secureRandom.nextBytes(rawKey)

        val sha256 = MessageDigest.getInstance("SHA-256").digest(rawKey)
        val hashPrefixHex = sha256.take(4).joinToString("") { "%02X".format(it) }

        val hexChunks = rawKey.joinToString("") { "%02X".format(it) }
            .chunked(8)
            .chunked(4)
            .joinToString("\n            ") { it.joinToString(" ") }

        val xml = """
            |<?xml version="1.0" encoding="UTF-8"?>
            |<KeyFile>
            |    <Meta>
            |        <Version>2.0</Version>
            |    </Meta>
            |    <Key>
            |        <Data Hash="$hashPrefixHex">
            |            $hexChunks
            |        </Data>
            |    </Key>
            |</KeyFile>
            |
        """.trimMargin()

        return xml.toByteArray(Charsets.UTF_8)
    }

    /**
     * 排他创建并保存新密钥文件；若目标文件已存在则直接抛出 FileAlreadyExistsException，绝不覆写原密钥。
     */
    fun generateAndSave(targetFile: File): ByteArray {
        if (targetFile.exists()) {
            throw FileAlreadyExistsException(
                targetFile.absolutePath,
                null,
                "拒绝覆盖已存在的密钥文件，请指定新的文件名以防丢失原密码库密钥"
            )
        }
        val bytes = generateKeyFileXmlBytes()
        targetFile.parentFile?.mkdirs()
        Files.write(
            targetFile.toPath(),
            bytes,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE
        )
        return bytes
    }

    /**
     * 在指定目录下生成带时间戳与随机后缀的唯一密钥文件，确保绝不覆盖已有文件。
     */
    fun generateUniqueKeyFile(directory: File, prefix: String = "vaultkeep_key"): Pair<File, ByteArray> {
        directory.mkdirs()
        val stamp = nameFormatter.format(Instant.now())
        val suffix = "%04x".format(secureRandom.nextInt(0x10000))
        val target = File(directory, "${prefix}_${stamp}_${suffix}.keyx")
        val bytes = generateAndSave(target)
        return target to bytes
    }

    /**
     * 校验是否为标准 KDBX 文件头魔数（03 D9 A2 9A）。
     */
    fun hasValidKdbxMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        return bytes[0] == 0x03.toByte() &&
            bytes[1] == 0xD9.toByte() &&
            bytes[2] == 0xA2.toByte() &&
            bytes[3] == 0x9A.toByte()
    }
}
