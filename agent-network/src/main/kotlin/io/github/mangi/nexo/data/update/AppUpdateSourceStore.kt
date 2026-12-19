package io.github.mangi.nexo.data.update

import java.net.URI

internal object AppUpdateSourceStore {
    const val DEFAULT = "https://api.github.com/repositories/1452204811/releases/latest"
    fun normalize(raw: String): String {
        val value = raw.trim(); require(value.length in 1..2048)
        val uri = runCatching { URI(value) }.getOrElse { throw IllegalArgumentException("更新源地址无效") }
        require(uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null && uri.port in setOf(-1,443)) {
            "更新源必须使用无凭据的 HTTPS 地址"
        }
        return uri.toASCIIString()
    }
}
