package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.agent.prompt.PromptTemplateStore
import org.json.JSONArray
import org.json.JSONObject

class PromptControlProvider(
    private val store: PromptTemplateStore,
) : NexoControlProvider {
    override val providerId = "prompt_templates"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        registerReadOnly(
            id = "state.prompt_templates",
            title = "提示词模板",
            category = "智能",
            summary = "读取提示词模板、作用位置及各会话范围绑定",
        ) { _ ->
            JSONObject()
                .put(
                    "templates",
                    JSONArray(store.templates().map { template ->
                        JSONObject()
                            .put("id", template.id)
                            .put("name", template.name)
                            .put("description", template.description)
                            .put("enabled", template.enabled)
                            .put("source", template.source)
                            .put("characterCount", template.characterCount)
                            .put(
                                "blocks",
                                JSONArray(template.blocks.sortedWith(io.github.mangi.nexo.agent.prompt.PromptTemplate.BLOCK_ORDER).map {
                                    JSONObject()
                                        .put("title", it.title)
                                        .put("position", it.position.wireValue)
                                        .put("enabled", it.enabled)
                                }),
                            )
                    }),
                )
                .put(
                    "bindings",
                    JSONArray(store.bindings().map { binding ->
                        binding.toJson()
                    }),
                )
        }
    }
}
