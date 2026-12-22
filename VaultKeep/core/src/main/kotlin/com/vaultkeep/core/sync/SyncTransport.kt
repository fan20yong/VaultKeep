package com.vaultkeep.core.sync

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Use the HTTP client's own parser, never compare URL prefixes for authority. */
internal fun checkedSyncBase(input: String): String {
    val raw = input.trim()
    require(raw.none { it.isISOControl() || it == '\\' } && raw.substringAfter("://").substringBefore('/').let {
        it.isNotBlank() && '@' !in it && '%' !in it
    }) { "同步地址格式无效，请将账号密码填入独立字段" }
    val url = requireNotNull(raw.toHttpUrlOrNull()) { "请输入有效的 https:// 同步地址" }
    require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
    require(url.isHttps || url.host in setOf("127.0.0.1", "::1", "localhost")) {
        "同步地址必须使用 https://，只有本机回环地址可用于 HTTP 自测"
    }
    return url.toString().removeSuffix("/")
}
