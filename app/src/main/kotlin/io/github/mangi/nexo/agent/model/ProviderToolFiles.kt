package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.repository.NexoArtifactMedia

internal fun List<ProviderMediaOutput.DecodedFile>.toToolFiles(): List<AgentToolProtocol.ToolFile> =
    mapIndexed { index, file ->
        val mime = NexoArtifactMedia.mimeType(file.suppliedMime, file.suppliedName)
        val name = file.suppliedName.ifBlank { "output-${index + 1}.${extensionForMime(mime)}" }
        AgentToolProtocol.ToolFile(name, mime, file.bytes)
    }

private fun extensionForMime(mime: String): String = when (mime) {
    "image/jpeg" -> "jpg"
    "image/svg+xml" -> "svg"
    "audio/mpeg" -> "mp3"
    "audio/mp4" -> "m4a"
    "audio/ogg" -> "ogg"
    "video/quicktime" -> "mov"
    else -> mime.substringAfter('/').substringBefore('+')
}
