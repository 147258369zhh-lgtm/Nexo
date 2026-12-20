package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.data.model.ProviderAccountSummary
import io.github.mangi.nexo.data.model.ProviderAuthException
import io.github.mangi.nexo.agent.auth.ProviderCredentialSessions
import io.github.mangi.nexo.data.model.ProviderCredentialBinding
import io.github.mangi.nexo.data.model.ProviderLoginPrompt
import io.github.mangi.nexo.agent.runtime.AgentRunController

/** 仅由 Nexo 主进程初始化和访问；调用方在 I/O 线程执行，不将返回的令牌写入配置。 */
internal object ProviderCredentialRepository {
    private var appContext: Context? = null
    @Volatile private var sessions: ProviderCredentialSessions? = null

    @Synchronized
    fun init(context: Context) {
        val app = context.applicationContext ?: context
        if (sessions != null && appContext === app) return
        val current = ProviderCredentialSessions(app)
        appContext = app
        sessions = current
    }

    fun account(providerId: String, authMode: String): ProviderAccountSummary? =
        sessions().account(providerId, authMode)

    fun binding(providerId: String, authMode: String): ProviderCredentialBinding = sessions().binding(providerId, authMode)

    fun isCurrent(binding: ProviderCredentialBinding): Boolean = sessions().isCurrent(binding)

    fun login(providerId: String, authMode: String, controller: AgentRunController,
        onPrompt: (ProviderLoginPrompt) -> Unit): ProviderAccountSummary =
        sessions().login(providerId, authMode, controller, controller::awaitRetryDelay, onPrompt).also { clearConnectionEvidence(providerId) }

    fun accessToken(binding: ProviderCredentialBinding, controller: AgentRunController,
        rejectedAccessToken: String? = null): String =
        sessions().accessToken(binding, controller, rejectedAccessToken)

    fun disconnect(providerId: String, authMode: String, controller: AgentRunController): Boolean? = try {
        sessions().disconnect(providerId, authMode, controller)
    } finally {
        clearConnectionEvidence(providerId)
    }

    fun forget(providerId: String) {
        sessions().forget(providerId)
        clearConnectionEvidence(providerId)
    }

    private fun clearConnectionEvidence(providerId: String) {
        appContext?.let { ProviderConnectionHealthStore.clear(it, providerId) }
    }

    private fun sessions(): ProviderCredentialSessions = sessions
        ?: throw ProviderAuthException("oauth_not_initialized", "登录服务尚未就绪，请重新打开 Nexo")
}
