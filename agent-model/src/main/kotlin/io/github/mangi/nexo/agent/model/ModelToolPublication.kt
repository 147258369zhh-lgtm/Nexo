package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

/** Owns the server-facing tool catalog and the system-prefix boundary of a model run. */
class ModelToolPublication<Capabilities>(
    private val messages: JSONArray,
    initialSystemCount: Int,
    initialRootAvailable: Boolean,
    initialTools: JSONArray,
    private val hasDiscoveryCatalog: Boolean,
    private val rootAvailable: (Capabilities) -> Boolean,
    private val buildSystemMessages: suspend (Capabilities) -> JSONArray,
    private val candidateTools: (Capabilities) -> JSONArray,
    private val prepare: (JSONArray, Int, JSONArray) -> JSONArray,
    private val extensionTools: (JSONArray) -> JSONArray,
    private val revalidatePublished: (JSONArray) -> JSONArray,
) {
    var systemCount: Int = initialSystemCount
        private set
    private var promptRootAvailable = initialRootAvailable
    private var publishedTools = initialTools

    suspend fun forRound(capabilities: Capabilities): JSONArray {
        val hasRoot = rootAvailable(capabilities)
        if (hasRoot != promptRootAvailable) {
            val prefix = buildSystemMessages(capabilities)
            // The loop and context session share this array. Keep each existing turn object intact.
            val history = (systemCount until messages.length()).map(messages::getJSONObject)
            while (messages.length() > 0) messages.remove(messages.length() - 1)
            for (index in 0 until prefix.length()) messages.put(prefix.getJSONObject(index))
            history.forEach(messages::put)
            systemCount = prefix.length()
            promptRootAvailable = hasRoot
            publishedTools = prepare(messages, systemCount, candidateTools(capabilities))
            return publishedTools
        }
        if (hasDiscoveryCatalog) {
            val fresh = extensionTools(candidateTools(capabilities))
            val byName = (0 until fresh.length()).map(fresh::getJSONObject)
                .associateBy(::toolName).toMutableMap()
            publishedTools = JSONArray().also { ordered ->
                for (index in 0 until publishedTools.length()) {
                    byName.remove(toolName(publishedTools.getJSONObject(index)))?.let(ordered::put)
                }
                for (index in 0 until fresh.length()) {
                    byName.remove(toolName(fresh.getJSONObject(index)))?.let(ordered::put)
                }
            }
            return publishedTools
        }

        // Transient capability losses must not reshuffle the prefix. Live restrictions still apply.
        val published = (0 until publishedTools.length()).mapNotNullTo(mutableSetOf()) {
            toolName(publishedTools.getJSONObject(it))
        }
        val fresh = candidateTools(capabilities)
        val added = (0 until fresh.length()).map(fresh::getJSONObject).filter { toolName(it) !in published }
        if (added.isNotEmpty()) {
            publishedTools = JSONArray(publishedTools.toString()).also { merged -> added.forEach(merged::put) }
        }
        publishedTools = ProviderToolSchemas.sanitize(revalidatePublished(publishedTools))
        return extensionTools(publishedTools)
    }

    companion object {
        fun exceedsToolLimit(built: JSONArray, additional: JSONArray, limit: Int = 64): Boolean {
            val names = mutableSetOf<String>()
            for (schemas in listOf(built, additional)) {
                for (index in 0 until schemas.length()) {
                    val schema = schemas.optJSONObject(index) ?: continue
                    if (!ProviderToolSchemas.isPublishable(schema)) continue
                    val name = toolName(schema) ?: continue
                    names.add(name)
                    if (names.size > limit) return true
                }
            }
            return false
        }

        fun candidates(
            built: JSONArray,
            additional: JSONArray,
            discover: Boolean,
            localSchemas: ((JSONArray) -> JSONArray)?,
            authorizedSchemas: ((JSONArray) -> JSONArray)?,
            appendDiscovery: ((JSONArray) -> JSONArray)?,
            filter: ((JSONArray) -> JSONArray)?,
            boundaryFilter: (JSONArray) -> JSONArray,
        ): JSONArray {
            val candidateTools = if (discover) {
                checkNotNull(localSchemas)(built)
            } else {
                for (index in 0 until additional.length()) built.put(additional.opt(index))
                authorizedSchemas?.invoke(built) ?: built
            }
            val policyFiltered = filter?.invoke(candidateTools) ?: candidateTools
            val withDiscovery = if (discover) checkNotNull(appendDiscovery)(policyFiltered) else policyFiltered
            return ProviderToolSchemas.sanitize(boundaryFilter(withDiscovery))
        }

        private fun toolName(tool: JSONObject): String? = tool.optJSONObject("function")?.optString("name")
    }
}
