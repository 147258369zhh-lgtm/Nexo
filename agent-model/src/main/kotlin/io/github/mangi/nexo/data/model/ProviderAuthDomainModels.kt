package io.github.mangi.nexo.data.model

data class ProviderAccountSummary(
    val email: String?,
    val displayName: String?,
    val needsReauthentication: Boolean,
    val planEnabled: Boolean,
)

data class ProviderCredentialBinding(
    val providerId: String,
    val authMode: String,
    val generation: Long,
)

class ProviderLoginPrompt(
    val authorizationUrl: String,
    val userCode: String? = null,
) {
    override fun toString(): String = "ProviderLoginPrompt(redacted)"
}
