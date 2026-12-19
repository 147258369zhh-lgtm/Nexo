package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection

private val LEGACY_GATEWAY_TOKEN_REGEX = Regex("""喜鹊|magpie""", RegexOption.IGNORE_CASE)
private val LEGACY_PARENTHESIZED_REGEX = Regex(
    """\s*[（(]\s*(?:喜鹊|magpie)(?:\s*(?:多账号)?(?:反代)?(?:账号)?(?:网关|gateway|relay))?\s*[)）]""",
    RegexOption.IGNORE_CASE,
)
private val LEGACY_GATEWAY_PHRASE_REGEX = Regex(
    """喜鹊(?:多账号)?(?:反代)?(?:账号)?网关|magpie\s*(?:multi[- ]?account\s*)?(?:relay\s*)?gateway""",
    RegexOption.IGNORE_CASE,
)
private val LEGACY_RELAY_PHRASE_REGEX = Regex("""magpie\s*relay|喜鹊转接""", RegexOption.IGNORE_CASE)
private val LEGACY_LOCAL_URL_REGEX = Regex("""https?://[^\s/]*magpie\.local(?:/[^\s]*)?""", RegexOption.IGNORE_CASE)
private val REPEATED_GATEWAY_REGEX = Regex("""(?:账号)?网关(?:\s*网关)+""")
private val MULTI_WHITESPACE_REGEX = Regex("""\s{2,}""")

internal const val DEFAULT_GATEWAY_DISPLAY_NAME = "账号网关"
internal const val DEFAULT_LOCAL_GATEWAY_URL_LABEL = "本地账号网关"

/**
 * Rewrites persisted or incoming legacy provider names containing "喜鹊" or "Magpie"
 * (including parenthesized variants) into clean gateway terminology while preserving
 * user-customized names that do not carry legacy branding.
 */
fun normalizeGatewayDisplayName(
    id: String,
    endpointMode: String,
    rawName: String,
): String {
    val isGateway = id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID ||
        endpointMode == EmbeddedMagpieConnection.GATEWAY_MODE
    val isRelay = endpointMode == EmbeddedMagpieConnection.MODE
    val trimmed = rawName.trim()
    if (trimmed.isEmpty()) return if (isGateway) DEFAULT_GATEWAY_DISPLAY_NAME else trimmed
    if (!LEGACY_GATEWAY_TOKEN_REGEX.containsMatchIn(trimmed)) return trimmed

    var cleaned = LEGACY_PARENTHESIZED_REGEX.replace(trimmed, "")
    cleaned = LEGACY_GATEWAY_PHRASE_REGEX.replace(cleaned, DEFAULT_GATEWAY_DISPLAY_NAME)
    cleaned = LEGACY_RELAY_PHRASE_REGEX.replace(cleaned, "网关转接")
    cleaned = LEGACY_GATEWAY_TOKEN_REGEX.replace(cleaned, "网关")
    cleaned = REPEATED_GATEWAY_REGEX.replace(cleaned) { match ->
        if (match.value.startsWith("账号")) DEFAULT_GATEWAY_DISPLAY_NAME else "网关"
    }
    cleaned = MULTI_WHITESPACE_REGEX.replace(cleaned, " ")
        .trim()
        .trim('·', '-', '/', ' ')

    if (cleaned.isEmpty()) {
        return when {
            isGateway -> DEFAULT_GATEWAY_DISPLAY_NAME
            isRelay -> "网关转接"
            else -> DEFAULT_GATEWAY_DISPLAY_NAME
        }
    }
    if (isGateway && (cleaned == "网关" || cleaned == "网关转接" || cleaned == "多账号网关" || cleaned == "多账号反代网关")) {
        return DEFAULT_GATEWAY_DISPLAY_NAME
    }
    return cleaned
}

/** Masks internal `magpie.local` loopback URLs so users never see legacy internal hostnames. */
fun maskGatewayDisplayUrl(baseUrl: String): String =
    if (baseUrl.contains("magpie.local", ignoreCase = true)) DEFAULT_LOCAL_GATEWAY_URL_LABEL else baseUrl

/** Sanitizes daemon-originated user-facing labels or status/error strings against legacy branding. */
fun sanitizeGatewayLabel(raw: String): String {
    if (raw.isBlank()) return raw
    var text = LEGACY_LOCAL_URL_REGEX.replace(raw, DEFAULT_LOCAL_GATEWAY_URL_LABEL)
    if (!LEGACY_GATEWAY_TOKEN_REGEX.containsMatchIn(text)) return text
    text = LEGACY_PARENTHESIZED_REGEX.replace(text, "")
    text = LEGACY_GATEWAY_PHRASE_REGEX.replace(text, DEFAULT_GATEWAY_DISPLAY_NAME)
    text = LEGACY_RELAY_PHRASE_REGEX.replace(text, "网关转接")
    text = LEGACY_GATEWAY_TOKEN_REGEX.replace(text, "网关")
    text = REPEATED_GATEWAY_REGEX.replace(text) { match ->
        if (match.value.startsWith("账号")) DEFAULT_GATEWAY_DISPLAY_NAME else "网关"
    }
    return MULTI_WHITESPACE_REGEX.replace(text, " ").trim()
}
