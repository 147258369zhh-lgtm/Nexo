package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.repository.LocalModelRecord

class LocalModelLifecycle(
    private val isSpeech: (LocalModelRecord) -> Boolean,
    private val stopSpeech: suspend (String) -> Unit,
    private val withSpeechStopped: suspend (String, suspend () -> Unit) -> Unit,
    private val blockInference: (String) -> AutoCloseable,
    private val stopEngine: suspend (LocalEngineKind, String) -> Unit,
    private val detachSpeech: suspend (String) -> Unit,
) {
    internal suspend fun stopEmbedding(recordId: String) = stopEngine(LocalEngineKind.EMBEDDING, recordId)

    internal suspend fun stop(record: LocalModelRecord) {
        if ("embedding" in record.outputModalities) return stopEmbedding(record.id)
        if (isSpeech(record)) return stopSpeech(record.id)
        val kind = LocalEngineKind.fromFormat(record.format) ?: return
        stopEngine(kind, record.id)
    }

    internal suspend fun delete(record: LocalModelRecord, remove: suspend () -> Unit) {
        suspend fun removeRecord() {
            detachSpeech(record.id)
            remove()
        }
        if ("embedding" !in record.outputModalities && isSpeech(record)) {
            withSpeechStopped(record.id) { removeRecord() }
        } else {
            blockInference(record.id).use {
                stop(record)
                removeRecord()
            }
        }
    }
}
