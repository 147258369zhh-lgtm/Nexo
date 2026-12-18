package io.github.mangi.nexo.agent.model.runtime

import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntime
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSnapshot
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicLong

/** Coordinates model registration, startup ordering, and explicit primary-model selection. */
class LocalTextModelSelectionCoordinator(
    private val registerText: suspend (String) -> Any?,
    private val loadText: suspend (LocalModelRecord, Boolean, suspend () -> Unit) -> LocalModelRuntimeSnapshot,
    private val readSelectionRevision: suspend () -> Long,
    private val selectBuiltInRuntime: suspend (String, Long) -> Any?,
) {
    private val textSelectionIntent = AtomicLong()

    @Suppress("UNUSED_PARAMETER")
    suspend fun start(record: LocalModelRecord, automatic: Boolean): LocalModelRuntimeSnapshot {
        val ticket = textSelectionIntent.incrementAndGet()
        registerText(record.id)
        return loadText(record, false) {
            if (textSelectionIntent.get() != ticket) {
                throw CancellationException("Local model start superseded")
            }
        }
    }

    suspend fun setAsPrimary(record: LocalModelRecord) {
        val revision = readSelectionRevision()
        val alreadyRegistered = record.runtime in setOf(
            LocalModelRuntime.BUILT_IN_LITERT_LM,
            LocalModelRuntime.BUILT_IN_LLAMA_CPP,
            LocalModelRuntime.BUILT_IN_MNN,
        ) && record.boundProviderId != null && record.boundModelSelectionId != null
        if (!alreadyRegistered) {
            registerText(record.id)
        }
        selectBuiltInRuntime(record.id, revision)
    }
}
