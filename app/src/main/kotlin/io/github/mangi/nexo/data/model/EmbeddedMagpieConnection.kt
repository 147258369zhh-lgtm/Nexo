package io.github.mangi.nexo.data.model

import java.net.URI

/** Magpie's embedded chat relay is an API-key transport, while GATEWAY_MODE runs the full local daemon pool. */
internal object EmbeddedMagpieConnection {
    const val MODE = "embedded_magpie"
    const val GATEWAY_MODE = OpenAiEndpointMode.MAGPIE_GATEWAY
    const val GATEWAY_PROVIDER_ID = "nexo_magpie_gateway"
    const val GATEWAY_DEFAULT_BASE_URL = "https://magpie.local/v1"
    const val REVISION = "v0.1.6224"
    const val MODEL_PREFIX = "nexo-upstream/"

    fun validEndpoint(value: String): Boolean {
        val url = value.trim()
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        return url.length <= 2048 && uri.scheme == "https" && !uri.host.isNullOrEmpty() &&
            uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
            uri.port in setOf(-1, 443) && !ProviderEndpoint.isLocalOrPrivate(url)
    }

    fun validKey(key: String): Boolean = key.length in 1..8192 && key.all { it in '!'..'~' }

    fun validModel(id: String): Boolean = id.isNotEmpty() && id.toByteArray(Charsets.UTF_8).size <= 256 &&
        id == id.trim() && id.none { it.isISOControl() }

    fun portFromHandshake(line: String): Int? = parsePort(line, "NEXO_MAGPIE $REVISION 127.0.0.1:")

    fun daemonPortFromHandshake(line: String): Int? = parsePort(line, "NEXO_MAGPIE_DAEMON $REVISION 127.0.0.1:")

    private fun parsePort(line: String, prefix: String): Int? {
        if (!line.startsWith(prefix)) return null
        val port = line.removePrefix(prefix)
        return port.toIntOrNull()?.takeIf { it in 1..65535 && it.toString() == port }
    }
}

internal val ProviderSetting.usesEmbeddedMagpie: Boolean
    get() = when (this) {
        is OpenAiCompatibleProviderSetting -> endpointMode == EmbeddedMagpieConnection.MODE
        is CustomProviderSetting -> endpointMode == EmbeddedMagpieConnection.MODE
        else -> false
    }

internal val ProviderSetting.usesMagpieGateway: Boolean
    get() = when (this) {
        is OpenAiCompatibleProviderSetting -> endpointMode == EmbeddedMagpieConnection.GATEWAY_MODE
        is CustomProviderSetting -> endpointMode == EmbeddedMagpieConnection.GATEWAY_MODE
        else -> false
    }

internal fun ProviderSetting.isMagpieModelCompatible(model: Model): Boolean {
    if (!usesEmbeddedMagpie && !usesMagpieGateway) return true
    if (!EmbeddedMagpieConnection.validModel(model.modelId) || model.customBody.isNotEmpty()) return false
    if (usesMagpieGateway) {
        return model.customHeaders.all { header ->
            header.name.equals("X-Nexo-Account", ignoreCase = true) ||
                header.name.equals("X-Magpie-Account", ignoreCase = true)
        }
    }
    return model.customHeaders.isEmpty()
}
