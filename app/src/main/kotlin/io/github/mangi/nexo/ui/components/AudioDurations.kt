package io.github.mangi.nexo.ui.components

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal class AudioDurationCache(private val capacity: Int = 128) {
    private val values = object : LinkedHashMap<String, Long>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > capacity
    }

    @Synchronized fun get(path: String): Long? = values[path]
    @Synchronized fun put(path: String, duration: Long) {
        if (duration > 0) values[path] = duration
    }
}

internal object AudioDurations {
    private val cache = AudioDurationCache()
    private val limit = Semaphore(1)

    suspend fun load(context: Context, source: NexoAttachmentSource): Long? = withContext(Dispatchers.IO) {
        if (!source.validate()) return@withContext null
        cache.get(source.uri)?.let { return@withContext it }
        limit.withPermit {
            currentCoroutineContext().ensureActive()
            if (!source.validate()) return@withPermit null
            cache.get(source.uri)?.let { return@withPermit it }
            val duration = try {
                MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(context, Uri.parse(source.uri))
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
                }
            } catch (error: Exception) {
                AndroidAgentLogger.warnThrottled("audio_duration_${error.safeLogType()}") {
                    "Audio duration read failed: type=${error.safeLogType()}"
                }
                null
            }
            currentCoroutineContext().ensureActive()
            duration?.also { cache.put(source.uri, it) }
        }
    }
}
