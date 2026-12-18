package io.github.mangi.nexo.agent.runtime

import android.os.SystemClock
import io.github.mangi.nexo.core.AgentLogger
import io.github.zhh_lgtm.nexo.run.RunTimingTracker

/** 记录首请求关键边界，区分本地准备、网络握手和模型首 Token 延迟。 */
internal class AgentRunTiming(
    private val logger: AgentLogger,
) {
    private val tracker = RunTimingTracker(SystemClock.elapsedRealtime())

    fun preparationFinished(skillCount: Int) {
        val elapsed = tracker.preparationElapsed(SystemClock.elapsedRealtime())
        logger.debug {
            "Agent runtime preparation finished: elapsed_ms=$elapsed, " +
                "skills=$skillCount"
        }
    }

    fun accept(event: AgentEvent) {
        when (event) {
            is AgentEvent.ProviderRequestStarted -> {
                val runElapsed = tracker.requestStarted(event.round, SystemClock.elapsedRealtime())
                logger.debug {
                    "Agent provider request started: round=${event.round}, " +
                        "run_elapsed_ms=$runElapsed"
                }
            }

            is AgentEvent.ProviderResponseStarted -> {
                val requestElapsed = tracker.responseStarted(event.round, SystemClock.elapsedRealtime())
                logger.debug {
                    "Agent provider response headers received: round=${event.round}, " +
                        "request_elapsed_ms=$requestElapsed"
                }
            }

            is AgentEvent.AssistantBlockDelta -> {
                val timing = tracker.firstDelta(event.round, SystemClock.elapsedRealtime())
                if (timing != null) {
                    logger.debug {
                        "Agent provider first delta received: round=${event.round}, " +
                            "request_elapsed_ms=${timing.requestElapsedMs}, " +
                            "headers_elapsed_ms=${timing.headersElapsedMs}"
                    }
                }
            }

            else -> Unit
        }
    }

}
