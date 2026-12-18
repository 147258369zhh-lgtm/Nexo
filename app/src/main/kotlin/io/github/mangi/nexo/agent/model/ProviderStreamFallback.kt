package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.model.AgentModelProviderStreamFallback

/** Only transport failures before visible output are safe to replay as a non-stream request. */
internal fun Throwable.canRetryAsNonStreaming(): Boolean =
    AgentModelProviderStreamFallback.canRetryAsNonStreaming(this)
