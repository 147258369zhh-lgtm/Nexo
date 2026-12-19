package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.agent.model.LocalModelRuntimeStateHost
import io.github.mangi.nexo.data.repository.LocalModelStore
import org.json.JSONArray
import org.json.JSONObject

class LocalModelsControlProvider(
    private val models: LocalModelStore,
) : NexoControlProvider {
    override val providerId = "local_models"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        registerReadOnly(
            id = "state.local_models",
            title = "本地模型",
            category = "模型",
            summary = "读取本地文本、视觉、语音与向量模型的安装、绑定和运行状态",
        ) { context ->
            models.init(context)
            val runtime = LocalModelRuntimeStateHost.runtime.value
            val download = models.download.value
            JSONObject()
                .put(
                    "models",
                    JSONArray().also { array ->
                        models.models.value.forEach { model ->
                            array.put(
                                JSONObject()
                                    .put("id", model.id)
                                    .put("name", model.displayName)
                                    .put("format", model.format.name)
                                    .put("runtime", model.runtime.name)
                                    .put("sizeBytes", model.sizeBytes)
                                    .put("inputModalities", JSONArray(model.inputModalities))
                                    .put("outputModalities", JSONArray(model.outputModalities))
                                    .put("supportsTools", model.supportsTools)
                                    .put("supportsVision", model.supportsVision)
                                    .put("boundProviderId", model.boundProviderId ?: JSONObject.NULL)
                                    .put("boundModelSelectionId", model.boundModelSelectionId ?: JSONObject.NULL)
                                    .put("contextWindow", model.contextWindow)
                                    .put("backend", model.runtimeSettings.backend.name),
                            )
                        }
                    },
                )
                .put(
                    "runtime",
                    JSONObject()
                        .put("recordId", runtime.recordId ?: JSONObject.NULL)
                        .put("state", runtime.state.name)
                        .put("backend", runtime.backend)
                        .put("message", runtime.message),
                )
                .put(
                    "download",
                    JSONObject()
                        .put("id", download.id ?: JSONObject.NULL)
                        .put("name", download.displayName)
                        .put("stage", download.stage?.name ?: JSONObject.NULL)
                        .put("bytesDownloaded", download.bytesDownloaded)
                        .put("totalBytes", download.totalBytes ?: JSONObject.NULL),
                )
                .put("textScheduling", io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling.snapshot())
                .put("embeddingRuntime", io.github.mangi.nexo.agent.model.LocalEmbeddingRuntime.state.value.json())
                .put("speechRuntime", JSONArray(io.github.mangi.nexo.agent.voice.LocalSpeechRuntime.states.value.values.map { speech ->
                    JSONObject().put("kind", speech.kind.name).put("recordId", speech.recordId ?: JSONObject.NULL)
                        .put("phase", speech.phase.name).put("requestedBackend", speech.requestedBackend)
                        .put("activeBackend", speech.activeBackend).put("updatedAt", speech.updatedAt)
                        .put("metrics", speech.metrics?.json() ?: JSONObject.NULL)
                }))
        }
    }
}
