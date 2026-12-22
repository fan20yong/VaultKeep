package com.vaultkeep.core.sync

import com.vaultkeep.core.crypto.KeyFileGenerator
import com.vaultkeep.core.model.VaultCredentials
import com.vaultkeep.core.model.VaultData

/**
 * Explicit, single-version credential migration. No changes to the ordinary sync
 * decoder, no stored previous credentials, no merge or blind overwrite on failure.
 */
class CredentialMigration private constructor(
    private val provider: SyncProvider,
    val original: RemoteVaultSnapshot,
    private val remote: VaultData,
    val needsUpload: Boolean
) {
    companion object {
        /** A null previous credential means follow-only. Never issue a PUT in that mode. */
        suspend fun prepare(
            provider: SyncProvider,
            codec: VaultCodec,
            previous: VaultCredentials?,
            target: VaultCredentials
        ): CredentialMigration {
            val snapshot = provider.download().getOrElse {
                error("读取远端库失败，请检查网络和同步授权")
            } ?: error("未找到远端库，请核对同步目标并先完成首次同步")
            require(KeyFileGenerator.hasValidKdbxMagic(snapshot.bytes)) { "远端文件无效，已停止换密" }
            val current = runCatching { codec.decodeBytes(snapshot.bytes, target) }.getOrNull()
            if (current != null) return CredentialMigration(provider, snapshot, current, false)

            requireNotNull(previous) { "无法用新凭据打开远端库，请核对新主密码和同一份密钥文件" }
            val prior = runCatching { codec.decodeBytes(snapshot.bytes, previous) }.getOrNull()
                ?: error("无法解锁远端库，请检查原主密码、原密钥文件及同步目标")
            val tag = snapshot.etag.orEmpty()
            // A single strong entity tag for HTTP, or a local folder content digest.
            require(tag.matches(Regex("\"[!#-~]+\"|[a-fA-F0-9]{64}"))) {
                "远端未提供有效版本标识，无法安全更新，请勿强制覆盖"
            }
            return CredentialMigration(provider, snapshot, prior, true)
        }
    }

    fun requireMatching(local: VaultData) {
        require(local.rootGroupUuid == remote.rootGroupUuid) { "远端与本机不是同一个库，请检查同步目标" }
        require(local.hasSameSemanticContentAs(remote)) {
            "两端数据不同，已停止换密。请保留两端备份，先核对并同步数据"
        }
    }

    /** Only submit the verified, already committed local ciphertext, once, against the tested version. */
    suspend fun confirm(
        verifiedLocal: VaultData,
        localBytes: ByteArray,
        stillCurrent: () -> Boolean
    ): RemoteVaultSnapshot {
        requireMatching(verifiedLocal)
        require(KeyFileGenerator.hasValidKdbxMagic(localBytes)) { "本机库文件无效" }
        check(stillCurrent()) { "会话、同步目标或本机文件已变化" }
        if (needsUpload) {
            provider.upload(localBytes, expectedEtag = original.etag).getOrElse { failure ->
                if (failure.message?.contains("SYNC_CONFLICT") == true) error("远端版本已变化，已停止覆盖")
                error("上传结果未确认，请检查网络和同步授权")
            }
        }
        val confirmed = provider.download().getOrNull()
        val expected = if (needsUpload) localBytes else original.bytes
        check(confirmed != null && confirmed.bytes.contentEquals(expected)) { "远端回读不一致，请核对两端版本" }
        check(stillCurrent()) { "会话、同步目标或本机文件已变化" }
        return confirmed
    }
}
