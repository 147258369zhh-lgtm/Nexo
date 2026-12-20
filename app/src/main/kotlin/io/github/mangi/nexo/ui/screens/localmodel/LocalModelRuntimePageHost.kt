package io.github.mangi.nexo.ui.screens.localmodel

import io.github.mangi.nexo.agent.model.LocalModelApplicationService
import io.github.mangi.nexo.agent.model.policy.LocalModelLaunchPolicy
import io.github.mangi.nexo.agent.voice.localSpeechKind
import io.github.mangi.nexo.application.localmodel.LocalModelCatalogService
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.zhh_lgtm.nexo.ui.providers.LocalCatalogKind
import io.github.zhh_lgtm.nexo.ui.providers.LocalRuntimeOperations
import io.github.zhh_lgtm.nexo.ui.providers.LocalRuntimeOperations.Route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class LocalModelRuntimePageHost(
    private val service: LocalModelApplicationService,
    private val kind: (LocalModelRecord) -> LocalCatalogKind,
) : LocalRuntimeOperations.Host<LocalModelRecord> {
    override fun id(record: LocalModelRecord) = record.id
    override fun name(record: LocalModelRecord) = record.displayName
    override fun route(record: LocalModelRecord): Route = when (kind(record)) {
        LocalCatalogKind.EMBEDDING -> Route.VECTOR
        LocalCatalogKind.TTS, LocalCatalogKind.ASR -> if (record.format == LocalModelFormat.LITERT_LM || record.format == LocalModelFormat.ONNX)
            Route.SPEECH else Route.UNSUPPORTED_SPEECH
        else -> if (LocalModelLaunchPolicy.supportsBuiltInRuntime(record.format)) Route.TEXT else Route.EXTERNAL
    }

    override fun canRegister(record: LocalModelRecord) = LocalModelLaunchPolicy.supportsBuiltInRuntime(record.format) &&
        kind(record) in setOf(LocalCatalogKind.TEXT, LocalCatalogKind.VISION)

    override suspend fun startText(record: LocalModelRecord, automatic: Boolean) { service.startText(record, automatic) }
    override suspend fun startSpeech(record: LocalModelRecord): String? = startSpeech(record, automatic = false)
    override suspend fun startSpeech(record: LocalModelRecord, automatic: Boolean): String? {
        service.startSpeech(record, automatic)
        return service.speechStates.value[localSpeechKind(record)]?.activeBackend
    }
    override suspend fun startVector(record: LocalModelRecord) { service.startEmbedding(record) }
    override suspend fun probeVector(record: LocalModelRecord): LocalRuntimeOperations.Notice.VectorReady {
        val result = service.embed(record.id, "请检查这是一条本地向量推理测试。")
        return LocalRuntimeOperations.Notice.VectorReady(result.dimension, result.elapsedMs, result.backend)
    }
    override suspend fun register(record: LocalModelRecord) { service.registerText(record.id) }
    override suspend fun stop(record: LocalModelRecord) { service.stop(record) }
    override suspend fun attach(record: LocalModelRecord): String = withContext(Dispatchers.IO) {
        LocalModelCatalogService.discoverAndBindLocalService(record, record.runtimeSettings.contextWindow)
    }
    override suspend fun refresh() { LocalModelCatalogService.refresh() }
}
