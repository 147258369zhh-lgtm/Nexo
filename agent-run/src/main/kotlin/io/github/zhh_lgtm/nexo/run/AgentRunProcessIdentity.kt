package io.github.zhh_lgtm.nexo.run

import java.util.UUID

/** Process-local owner identity used for run checkpoint diagnostics. */
object AgentRunProcessIdentity {
    val id: String = UUID.randomUUID().toString()
}
