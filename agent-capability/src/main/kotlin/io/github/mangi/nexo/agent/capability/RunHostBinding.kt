package io.github.mangi.nexo.agent.capability

import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import org.json.JSONArray

data class RunHostBinding(val id: HostId, val tools: List<ToolDescriptor>, val schemas: JSONArray,
    val executor: CapabilityToolProvider, val available: (String) -> Boolean = { true },
    val maxConcurrentCalls: Int = 2, val displayName: String = id.value,
    val recipient: (String) -> String? = { null }) {
    init { require(maxConcurrentCalls in 1..8) }
}

object RunHostIdentity {
    fun of(namespace: String, id: String): HostId = HostId("$namespace-" + java.security.MessageDigest.getInstance("SHA-256")
        .digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 0xff) })
}
