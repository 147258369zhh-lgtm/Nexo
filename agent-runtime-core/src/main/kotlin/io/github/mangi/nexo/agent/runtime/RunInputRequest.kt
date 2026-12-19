package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.UserInputPart

const val REQUEST_USER_INPUT_TOOL = "request_user_input"

data class RunInputRequest(
    val runId: String,
    val source: RunSource,
    val part: UserInputPart,
    val conversationId: String? = null,
    val targetId: String? = null,
    val actorId: String? = null,
    val recovered: Boolean = false,
    val payloadRef: String? = null,
)
