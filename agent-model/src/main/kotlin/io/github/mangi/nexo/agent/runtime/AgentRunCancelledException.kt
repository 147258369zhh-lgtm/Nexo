package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import io.github.zhh_lgtm.nexo.run.RunStopSignal

class AgentRunCancelledException(
    val localRuntime: LocalRuntimeMetrics? = null,
) : RuntimeException("Agent run cancelled"), RunStopSignal
