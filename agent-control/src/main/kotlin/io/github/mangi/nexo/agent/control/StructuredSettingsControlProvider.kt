package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettings
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore
import io.github.mangi.nexo.agent.skill.SkillEvolutionService
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.SubagentSettings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject

class StructuredSettingsControlProvider(
    private val storage: SettingsStorage,
    private val saveAutomation: (Context, MemoryAutomationSettings) -> Unit,
    private val evolution: SkillEvolutionService<*>,
) : NexoControlProvider {
    override val providerId = "structured_settings"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        val codec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun setting(
            id: String, title: String, read: suspend (Context) -> JSONObject, save: suspend (Context, JSONObject) -> Unit,
            saveAtRevision: (suspend (JSONObject, Long) -> Boolean)? = null,
        ) {
            add(NexoControlRegistration(
                info = NexoControlCapabilityInfo(id, title, "设置", "读取或更新$title", NexoControlDanger.WRITE,
                    JSONObject().put("type", "object").put("properties", JSONObject().put("value", JSONObject().put("type", "object")))
                        .put("required", JSONArray().put("value")).put("additionalProperties", false), true),
                read = read, rollback = { context, before -> save(context, before); read(context) },
                execute = { context, parameters ->
                    val value = parameters.getJSONObject("value")
                    val revision = currentCoroutineContext()[SettingsWarmupRevision]?.takeIf { it.settingId == id }?.expected
                    val applied = if (revision != null && saveAtRevision != null) saveAtRevision(value, revision)
                        else { save(context, value); true }
                    read(context).apply { if (!applied) put("warmupSkipped", true) }
                },
            ))
        }
        setting("settings.speech", "语音设置",
            read = { JSONObject(codec.encodeToString(storage.speechSettings())) },
            save = { _, value -> storage.setSpeechSettings(codec.decodeFromString<SpeechSettings>(value.toString())) },
            saveAtRevision = { value, revision ->
                storage.setSpeechSettingsIfRevision(codec.decodeFromString<SpeechSettings>(value.toString()), revision)
            })
        setting("settings.subagents", "子 Agent 设置",
            read = { JSONObject(codec.encodeToString(storage.subagentSettings())) },
            save = { _, value -> storage.setSubagentSettings(codec.decodeFromString<SubagentSettings>(value.toString())) })
        setting("settings.memory.automation", "记忆整理策略",
            read = { context -> JSONObject(codec.encodeToString(MemoryAutomationSettingsStore.read(context))) },
            save = { context, value -> saveAutomation(context, codec.decodeFromString<MemoryAutomationSettings>(value.toString())) })
        setting("settings.skill.evolution", "技能提炼设置",
            read = { context -> JSONObject().put("enabled", evolution.enabled(context))
                .put("autoPublish", evolution.autoPublish(context)) },
            save = { context, value ->
                val enabled = value.getBoolean("enabled")
                val autoPublish = value.optBoolean("autoPublish", evolution.autoPublish(context))
                evolution.setAutoPublish(context, autoPublish)
                evolution.setEnabled(context, enabled)
            })
    }
}
