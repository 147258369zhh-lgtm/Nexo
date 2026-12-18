package io.github.zhh_lgtm.nexo.run

import io.github.zhh_lgtm.nexo.kernel.api.RunId
import java.security.MessageDigest

/** Stable identifiers shared by durable run records and their execution items. */
object AgentRunExecutionIds {
    fun item(runId: RunId, key: String): String = "item-" + MessageDigest.getInstance("SHA-256")
        .digest("${runId.value}:$key".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
