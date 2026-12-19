package io.github.mangi.nexo.agent.auth

import io.github.mangi.nexo.agent.model.ModelCallControl
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.zhh_lgtm.nexo.run.RunResourceScope

internal class OAuthTestControl : ModelCallControl {
    private val scope = RunResourceScope { AgentRunCancelledException() }
    override val isCancelled get() = scope.isClosed
    override fun cancel() = scope.close()
    override fun throwIfCancelled() = scope.checkActive()
    override fun registerCancel(cancel: () -> Unit) = scope.register(cancel)
}
