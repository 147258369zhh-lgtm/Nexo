package io.github.mangi.nexo.agent.model

/** Only transport failures before visible output are safe to replay as a non-stream request. */
object AgentModelProviderStreamFallback {
    fun canRetryAsNonStreaming(failure: Throwable): Boolean {
        val exception = failure as? Exception ?: return false
        val modelFailure = AgentModelFailure.transport(exception) ?: return false
        return modelFailure.retryable && modelFailure.code in setOf(
            "MODEL_TIMEOUT",
            "MODEL_CONNECTION_FAILED",
            "STREAM_INCOMPLETE",
        )
    }
}
