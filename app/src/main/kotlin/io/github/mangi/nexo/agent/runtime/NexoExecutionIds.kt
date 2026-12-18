package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.run.AgentRunExecutionIds

internal object NexoExecutionIds {
    fun item(runId: RunId, key: String): String = AgentRunExecutionIds.item(runId, key)

    fun tool(legacyRunId: String, round: Int, callId: String, hosted: Boolean = false): String =
        item(NexoRunMapper.canonicalRunId(legacyRunId), "${if (hosted) "hosted" else "tool"}:$round:$callId")
}
