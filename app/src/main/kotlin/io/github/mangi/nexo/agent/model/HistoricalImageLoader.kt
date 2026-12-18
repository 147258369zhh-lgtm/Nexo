package io.github.mangi.nexo.agent.model

import android.content.Context
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.data.repository.NexoArtifactAccess
import io.github.mangi.nexo.storage.MediaArtifactStore

internal object HistoricalImageLoader {
    private const val HISTORICAL_IMAGE_TARGET_BYTES = 320 * 1024

    fun hydrateReference(context: Context, ref: String): String? {
        val trimmed = ref.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true)) return null
        val resolvedRef = when {
            trimmed.startsWith("artifact://", ignoreCase = true) -> {
                val artifactId = trimmed.removePrefix("artifact://").trim()
                if (artifactId.isEmpty()) return null
                NexoArtifactAccess(context).readableUri(artifactId) ?: return null
            }
            MediaArtifactStore.isMediaRef(trimmed) -> {
                MediaArtifactStore.resolveToFile(context, trimmed)?.toURI()?.toString() ?: return null
            }
            else -> trimmed
        }
        return runCatching {
            val encoded = AgentImageCodec.fromReference(
                context = context,
                value = resolvedRef,
                source = "history_image",
                preserveOriginal = false,
            ) ?: return@runCatching null
            // Keep historical image payloads compact so multi-turn vision context stays within limits.
            if (encoded.bytes > HISTORICAL_IMAGE_TARGET_BYTES && encoded.reference.startsWith("data:", true)) {
                val base64 = encoded.reference.substringAfter("base64,", "")
                if (base64.isNotBlank()) {
                    val rawBytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                    AgentImageCodec.fromAttachmentBytes(
                        bytes = rawBytes,
                        source = "history_image",
                        mimeHint = encoded.mimeType,
                        targetBytes = HISTORICAL_IMAGE_TARGET_BYTES,
                    ).reference
                } else encoded.reference
            } else {
                encoded.reference
            }
        }.getOrNull()
    }
}
