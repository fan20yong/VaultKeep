package com.vaultkeep.app.platform

import com.vaultkeep.core.VaultVersion
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.ZipFile

/** Only stages a verified, newer portable image. Never executes or replaces the running app. */
object OfflineUpdate {
    private const val MAX_ZIP = 512L * 1024 * 1024
    private const val MAX_IMAGE = 1024L * 1024 * 1024
    private val folder = Regex("""VaultKeep-Windows-v((?:0|[1-9]\d{0,8})(?:\.(?:0|[1-9]\d{0,8})){2})""")
    private val component = Regex("""[A-Za-z0-9_.-]{1,180}""")
    private val reserved = Regex("""(?i)(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])""")

    private class Rejected(message: String) : IllegalArgumentException(message)
    private fun checkPackage(ok: Boolean, message: String) {
        if (!ok) throw Rejected(message)
    }

    fun install(zip: File, sha256: String, parent: File): File {
        val expected = sha256.trim()
        checkPackage(expected.matches(Regex("[0-9a-fA-F]{64}")), "请输入独立核实的 64 位 SHA-256 摘要")
        checkPackage(zip.isFile && zip.length() in 1..MAX_ZIP, "更新包不存在、为空或超过 512 MiB")
        checkPackage(parent.isDirectory, "请选择已存在的安装父目录")
        try {
            val target = parent.toPath().toRealPath()
            val work = Files.createTempDirectory(target, ".vaultkeep-update-")
            try {
                // Snapshot while hashing. Only open the verified bytes, even if the original changes.
                val snapshot = work.resolve("update.zip")
                val digest = MessageDigest.getInstance("SHA-256")
                zip.inputStream().use { input ->
                    DigestOutputStream(Files.newOutputStream(snapshot, StandardOpenOption.CREATE_NEW), digest).use {
                        copyLimited(input, it, MAX_ZIP)
                    }
                }
                checkPackage(MessageDigest.isEqual(digest.digest(), HexFormat.of().parseHex(expected)),
                    "更新包 SHA-256 不匹配，已停止导入")
                val image = ZipFile(snapshot.toFile()).use { unpack(it, work, target) }
                return Files.move(image, target.resolve(image.fileName)).toFile()
            } finally {
                work.toFile().deleteRecursively()
            }
        } catch (e: Rejected) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("更新导入失败，请检查 ZIP 完整性、目标目录权限和可用空间", e)
        }
    }

    private fun copyLimited(input: InputStream, output: OutputStream, limit: Long): Long {
        val buffer = ByteArray(65536)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            checkPackage(total <= limit, "更新包数据大小异常")
            output.write(buffer, 0, read)
        }
        return total
    }

    private fun unpack(archive: ZipFile, work: Path, target: Path): Path {
        checkPackage(archive.size() in 1..4096, "更新包文件数量异常")
        val entries = archive.entries().asSequence().toList()
        val name = entries.first().name.substringBefore('/')
        val version = folder.matchEntire(name)?.groupValues?.get(1)
            ?: throw Rejected("更新包顶层目录或版本号无效")
        val comparison = version.split('.').zip(VaultVersion.NAME.split('.'))
            .firstOrNull { (a, b) -> a != b }
        checkPackage(comparison != null && comparison.first.toInt() > comparison.second.toInt(),
            "仅可导入比当前版本更新的 Windows 包")
        checkPackage(Files.notExists(target.resolve(name), LinkOption.NOFOLLOW_LINKS), "新版目录已存在，未覆盖任何文件")
        val image = work.resolve(name)
        val seen = mutableSetOf<String>()
        var remaining = MAX_IMAGE
        for (entry in entries) {
            val path = entry.name.removeSuffix("/")
            val parts = path.split('/')
            checkPackage(parts.first() == name && path.length <= 240 && parts.size <= 24 &&
                parts.all { component.matches(it) && !it.endsWith('.') && !reserved.matches(it.substringBefore('.')) },
                "更新包包含不安全的文件路径")
            checkPackage(seen.add(path.lowercase()), "更新包中存在重名文件")
            checkPackage(entry.size in 0..remaining && (!entry.isDirectory || entry.size == 0L),
                "更新包解压大小异常")
            val out = work.resolve(path)
            if (entry.isDirectory) {
                Files.createDirectories(out)
            } else {
                Files.createDirectories(out.parent)
                archive.getInputStream(entry).use { input ->
                    Files.newOutputStream(out, StandardOpenOption.CREATE_NEW).use { output ->
                        checkPackage(copyLimited(input, output, entry.size) == entry.size, "更新包文件长度不符")
                    }
                }
                remaining -= entry.size
            }
        }
        verifyImage(image.toFile(), version)
        return image
    }

    private fun verifyImage(image: File, version: String) {
        val exe = image.resolve("VaultKeep.exe")
        val cfg = image.resolve("app/VaultKeep.cfg")
        checkPackage(exe.isFile && exe.length() >= 64 && cfg.isFile && cfg.length() in 1..131072L,
            "更新包缺少有效的 Windows 启动程序或配置")
        RandomAccessFile(exe, "r").use {
            val mz = it.readUnsignedShort()
            it.seek(60)
            val offset = Integer.reverseBytes(it.readInt()).toLong()
            checkPackage(mz == 0x4D5A && offset in 64..(it.length() - 6), "启动程序格式无效")
            it.seek(offset)
            checkPackage(it.readInt() == 0x50450000 && it.readUnsignedShort() == 0x6486,
                "需要 Windows x64 启动程序")
        }
        val lines = cfg.readLines().map { it.trim() }
        val option = "java-options=-Djpackage.app-version="
        checkPackage(lines.filter { it.startsWith(option) } == listOf(option + version) &&
            lines.filter { it.startsWith("app.mainclass=") } == listOf("app.mainclass=com.vaultkeep.app.MainKt"),
            "启动配置中的版本或主类与更新包不符")
        val prefix = "app.classpath=\$APPDIR\\"
        val jars = lines.filter { it.startsWith("app.classpath=") }
        checkPackage(jars.isNotEmpty() && jars.all {
            val file = it.removePrefix(prefix)
            it.startsWith(prefix) && component.matches(file) && file.endsWith(".jar") &&
                image.resolve("app").resolve(file).isFile
        } && image.resolve("runtime/bin/server/jvm.dll").isFile, "更新包缺少应用依赖或运行环境")
    }
}
