package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolArgumentSanitizer
import org.json.JSONObject

/** Compatibility bridge for runtime callers during module extraction. */
internal fun stripUnknownKeys(obj: JSONObject, allowed: Set<String>): Boolean =
    AgentToolArgumentSanitizer.stripUnknownKeys(obj, allowed)

internal fun stripNullFields(obj: JSONObject): Boolean = AgentToolArgumentSanitizer.stripNullFields(obj)
