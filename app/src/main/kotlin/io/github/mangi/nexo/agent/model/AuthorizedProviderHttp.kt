package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.auth.CodexOAuth
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.provider.requireRequestTarget
import io.github.mangi.nexo.data.repository.ProviderCredentialRepository
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Host adapter binding [ModelAuthorizedHttp] to Android credential storage and Codex OAuth account parsing. */
internal object AuthorizedProviderHttp {
    fun <T> execute(
        client: OkHttpClient,
        providerId: String,
        authMode: String,
        request: Request,
        controller: AgentRunController,
        accessToken: (String, String, AgentRunController, String?) -> String =
            { id, mode, run, rejected -> ProviderCredentialRepository.accessToken(id, mode, run, rejected) },
        onAuthenticationRetry: () -> Unit = {},
        consume: (Response) -> T,
    ): T = ModelAuthorizedHttp.execute(
        client = client,
        providerId = providerId,
        authMode = authMode,
        request = request,
        controller = controller,
        accessToken = { id, mode, _, rejected -> accessToken(id, mode, controller, rejected) },
        codexAccountId = CodexOAuth::accountId,
        validateTarget = { profile, url -> profile.requireRequestTarget(url) },
        onAuthenticationRetry = onAuthenticationRetry,
        consume = consume,
    )
}
