package io.github.mangi.nexo.data.repository

object CredentialVaultKind {
    const val WEB_SESSION: String = "WEB_SESSION"
    const val PASSWORD: String = "PASSWORD"
    const val API_TOKEN: String = "API_TOKEN"
    const val OAUTH_TOKEN: String = "OAUTH_TOKEN"
    const val CUSTOM_HEADER: String = "CUSTOM_HEADER"

    val values: Set<String> = setOf(
        WEB_SESSION,
        PASSWORD,
        API_TOKEN,
        OAUTH_TOKEN,
        CUSTOM_HEADER,
    )
}

data class CredentialVaultPayload(
    val cookies: String = "",
    val authorization: String = "",
    val password: String = "",
    val bearerToken: String = "",
    val headers: Map<String, String> = emptyMap(),
    val storageTokens: Map<String, String> = emptyMap(),
) {
    override fun toString(): String = "CredentialVaultPayload(<redacted>)"

    fun hasAnySecret(): Boolean =
        cookies.isNotBlank() ||
            authorization.isNotBlank() ||
            password.isNotBlank() ||
            bearerToken.isNotBlank() ||
            headers.isNotEmpty() ||
            storageTokens.isNotEmpty()
}

data class CredentialVaultEntry(
    val id: String,
    val label: String,
    val kind: String,
    val host: String,
    val originUrl: String,
    val username: String,
    val cookieCount: Int,
    val notes: String,
    val createdAt: Long,
    val updatedAt: Long,
    val lastUsedAt: Long,
)

data class CredentialVaultInspection(
    val entry: CredentialVaultEntry,
    val hasCookies: Boolean,
    val hasAuthorization: Boolean,
    val hasBearerToken: Boolean,
    val hasPassword: Boolean,
    val headerNames: List<String>,
    val storageTokenKeys: List<String>,
    val secretReadable: Boolean,
)

data class CredentialVaultDraft(
    val id: String = "",
    val label: String,
    val kind: String,
    val hostOrUrl: String,
    val originUrl: String = "",
    val username: String = "",
    val payload: CredentialVaultPayload,
    val cookieCount: Int = 0,
    val notes: String = "",
) {
    override fun toString(): String = "CredentialVaultDraft(<redacted>)"
}

class CredentialVaultUnavailable :
    IllegalStateException("凭证保险箱密钥不可用，请重新登录或重新填写凭证") {
    val code: String = "CREDENTIAL_VAULT_UNAVAILABLE"
}
