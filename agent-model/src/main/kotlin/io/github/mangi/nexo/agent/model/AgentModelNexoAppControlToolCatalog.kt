package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

object AgentModelNexoAppControlToolCatalog {
    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "nexo_control",
                description = "Discover and operate every public Nexo capability through stable ids (Software Steward / 软件管家). Use list/search or nexo.guide.search/nexo.guide.inspect_app before guessing where a Nexo feature or setting lives. " +
                    "When the user gives an API Key/Base URL to configure a model, call settings.provider.upsert_connection -> settings.provider.fetch_models -> settings.provider.probe_and_activate; use settings.token_price.configure to save discovered pricing, free-tier overrides, or peak/off-peak schedules. " +
                    "get reads current values; execute performs the declared operation; audit returns recent software-butler calls with " +
                    "credentials redacted; undo restores an eligible settings auditId after checking for later changes. " +
                    "Use plugins.list/plugins.get/plugins.open or navigation.plugin_app to locate and open installed plugins and Mini Apps directly, and use the plugin tool for scaffolding, validation, inspection, and installation. " +
                    "Parameters are schema-validated. CONFIRM capabilities follow the Run's approval policy: full access executes within its task; smart uses deterministic rules; manual asks the user. Agents cannot change the approval mode or issue their own authority.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "action",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray(listOf("list", "search", "get", "execute", "audit", "undo"))),
                            )
                            .put("id", JSONObject().put("type", "string"))
                            .put("auditId", JSONObject().put("type", "string"))
                            .put("query", JSONObject().put("type", "string"))
                            .put("category", JSONObject().put("type", "string"))
                            .put("parameters", JSONObject().put("type", "object"))
                            .put(
                                "limit",
                                JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 300),
                            ),
                    )
                    .put("required", JSONArray().put("action")),
            ),
        )
    }
}
