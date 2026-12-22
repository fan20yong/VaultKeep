package com.vaultkeep.app.platform

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*

internal object SafeExport {
    fun write(dest: File, kind: ExportKind, protectedFiles: List<File>, overwrite: Boolean, provider: () -> ByteArray): String {
        require(dest.extension.equals(kind.extension, ignoreCase = true)) { "请使用 .${kind.extension} 扩展名" }
        val path = dest.toPath()
        require(!Files.isSymbolicLink(path) && protectedFiles.none {
            it.canonicalFile == dest.canonicalFile ||
                (dest.exists() && it.exists() && Files.isSameFile(path, it.toPath()))
        }) { "目标文件受保护，请另选位置" }
        require(overwrite || !dest.exists()) { "目标文件已存在，请重新选择" }
        val data = provider()
        try {
            val tmp = Files.createTempFile(path.toAbsolutePath().parent, ".vaultkeep-", ".tmp")
            try {
                FileOutputStream(tmp.toFile()).use { it.write(data); it.fd.sync() }
                if (overwrite) Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING)
                else Files.move(tmp, path)
                if (kind == ExportKind.KEY_FILE) {
                    val restored = dest.readBytes()
                    try { check(restored.contentEquals(data)) { "密钥副本校验失败" } }
                    finally { restored.fill(0) }
                }
            } finally {
                Files.deleteIfExists(tmp)
            }
        } finally {
            data.fill(0)
        }
        return "已导出${kind.description} · ${dest.name}"
    }
}
