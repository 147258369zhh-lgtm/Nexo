package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.AgentPhoneToolMetadata
import io.github.mangi.nexo.agent.model.AgentVoiceToolCatalog
import io.github.zhh_lgtm.nexo.toolpermissions.ToolAvailability
import io.github.zhh_lgtm.nexo.toolpermissions.ToolCapabilityFacts
import org.json.JSONArray

/** Project a frozen set of device facts. The host owns capture and resolves speech lazily. */
interface PhoneToolCapabilities : ToolCapabilityFacts {
    val nfcAvailable: Boolean
    val nightLightAvailable: Boolean
    val voiceAvailable: Boolean

    fun unavailableCode(name: String): String? =
        ToolAvailability.unavailableCode(name, this, AgentToolRequirements::find)
            ?: "VOICE_SYNTHESIS_UNAVAILABLE".takeIf { name == AgentVoiceToolCatalog.SYNTHESIZE && !voiceAvailable }

    fun denial(name: String): ToolCapabilityDenial? = unavailableCode(name)?.let(ToolCapabilityDenial::from)

    fun project(tools: JSONArray): JSONArray {
        val rootProjected = AgentToolRequirements.project(tools, rootAvailable)
        return JSONArray().also { visible ->
            for (index in 0 until rootProjected.length()) {
                val tool = rootProjected.getJSONObject(index)
                val name = tool.getJSONObject("function").getString("name")
                if (unavailableCode(name) == null) {
                    if (name in setOf("get_device_state", "set_device_state") && (!nfcAvailable || !nightLightAvailable)) {
                        val target = tool.getJSONObject("function").getJSONObject("parameters").getJSONObject("properties").getJSONObject("target")
                        target.put("enum", JSONArray(AgentPhoneToolMetadata.stateTargets.filterNot { it == "nfc" && !nfcAvailable || it == "night_light" && !nightLightAvailable }))
                    }
                    visible.put(tool)
                }
            }
        }
    }
}
