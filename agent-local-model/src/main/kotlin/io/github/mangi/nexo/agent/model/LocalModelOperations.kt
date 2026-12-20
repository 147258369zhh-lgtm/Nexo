package io.github.mangi.nexo.agent.model

import android.content.Context
import io.github.mangi.nexo.agent.model.runtime.LocalTextModelSelectionCoordinator
import io.github.mangi.nexo.data.repository.LocalModelPerformanceResult
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSnapshot
import io.github.mangi.nexo.data.repository.LocalModelStore
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

abstract class LocalModelOperations(
    private val registerTextAction: suspend (String) -> Any?,
    selectBuiltInRuntime: suspend (String, Long) -> Any?,
    readSelectionRevision: suspend () -> Long,
    loadText: (suspend (LocalModelRecord, Boolean, suspend () -> Unit) -> LocalModelRuntimeSnapshot)?,
    private val applicationContext: () -> Context,
    private val store: () -> LocalModelStore,
    private val measure: suspend (LocalModelRecord) -> LocalModelPerformanceResult,
    private val bindContext: (Context) -> Unit,
    private val embeddings: () -> LocalEmbeddingRuntime,
    private val warmUp: suspend (String, suspend () -> LocalModelRuntimeSnapshot) -> LocalModelRuntimeSnapshot,
    private val arbiter: () -> LocalEngineSlotArbiter,
    private val snapshot: () -> LocalModelRuntimeSnapshot,
    private val lifecycle: LocalModelLifecycle,
) {
    private val textSelectionCoordinator = LocalTextModelSelectionCoordinator(
        registerText = registerTextAction,
        loadText = loadText ?: { record, _, beforeLoad -> loadTextModel(record, beforeLoad) },
        readSelectionRevision = readSelectionRevision,
        selectBuiltInRuntime = selectBuiltInRuntime,
    )

    val embeddingState get() = embeddings().state

    suspend fun startEmbedding(record: LocalModelRecord) {
        val context = applicationContext()
        bindContext(context)
        embeddings().warmUp(context, record)
    }

    suspend fun embed(
        recordId: String,
        text: String,
        requestId: String = UUID.randomUUID().toString(),
    ): LocalEmbeddingResult {
        val record = store().record(recordId) ?: throw IllegalArgumentException("本地向量模型记录不存在")
        return embeddings().embed(applicationContext(), record, text, requestId)
    }

    suspend fun stopEmbedding(recordId: String) = lifecycle.stopEmbedding(recordId)

    /** Make the model available without loading it or changing the default selection. */
    suspend fun registerText(recordId: String) = registerTextAction(recordId)

    suspend fun refreshCatalog(context: Context) {
        withContext(Dispatchers.IO) { store().init(context.applicationContext) }
        store().refresh()
    }

    suspend fun benchmark(record: LocalModelRecord) {
        val result = measure(record)
        store().recordBenchmark(record.id, result)
    }

    /**
     * Starts a built-in local text model and registers it in the model picker WITHOUT overwriting
     * the user's current primary model (`SELECTED_PROVIDER_ID` / `SELECTED_MODEL_ID`).
     */
    suspend fun startText(record: LocalModelRecord, automatic: Boolean = false): LocalModelRuntimeSnapshot {
        return textSelectionCoordinator.start(record, automatic)
    }

    /** Explicitly promotes a built-in local text model to the global primary chat model. */
    suspend fun setAsPrimary(record: LocalModelRecord) {
        textSelectionCoordinator.setAsPrimary(record)
    }

    private suspend fun loadTextModel(
        record: LocalModelRecord,
        beforeLoad: suspend () -> Unit,
    ): LocalModelRuntimeSnapshot {
        val kind = LocalEngineKind.fromFormat(record.format)
            ?: throw IllegalArgumentException("LOCAL_TEXT_FORMAT_UNSUPPORTED")
        return warmUp(record.id) {
            beforeLoad()
            arbiter().acquireText(kind, record.id, NativeLaunchKind.USER)
            snapshot()
        }
    }

    suspend fun stop(record: LocalModelRecord) = lifecycle.stop(record)

    suspend fun delete(context: Context, record: LocalModelRecord) {
        lifecycle.delete(record) { store().delete(context, record.id) }
    }
}
