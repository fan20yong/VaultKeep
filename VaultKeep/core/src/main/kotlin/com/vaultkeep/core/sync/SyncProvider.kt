package com.vaultkeep.core.sync

/**
 * 远端密文快照（同步层永远只接触加密后的 .kdbx 字节流，保持零知识边界）。
 */
data class RemoteVaultSnapshot(
    val bytes: ByteArray,
    val etag: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RemoteVaultSnapshot) return false
        return etag == other.etag && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + (etag?.hashCode() ?: 0)
}

/**
 * 可插拔同步提供者接口：支持本地目录、WebDAV、2C2G 自建零知识服务器、局域网 Wi-Fi 直连等。
 */
interface SyncProvider {
    val providerName: String

    /** 测试连接与鉴权是否正常 */
    suspend fun testConnection(): Result<String>

    /**
     * 轻量元信息探针（通常为 HTTP HEAD，仅几百字节），返回远端 ETag 或版本指纹。
     * 返回 null 表示远端文件不存在或该同步方式不支持 HEAD 预检。
     */
    suspend fun headEtag(): Result<String?> = Result.success(null)

    /**
     * 下载远端加密密码库字节流。
     * 返回 Result.success(null) 表示远端尚无文件（首次同步）。
     */
    suspend fun download(): Result<RemoteVaultSnapshot?>

    /**
     * 上传合并后的加密密码库字节流，返回新的 ETag（若服务端提供）。
     */
    suspend fun upload(bytes: ByteArray, expectedEtag: String? = null): Result<String?>
}
