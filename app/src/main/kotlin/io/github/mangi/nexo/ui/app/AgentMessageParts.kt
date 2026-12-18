package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.agent.runtime.AgentTokenUsage
import io.github.mangi.nexo.ui.model.TokenUsageUi
import io.github.mangi.nexo.data.repository.NexoArtifactMedia
import io.github.zhh_lgtm.nexo.kernel.api.AudioPart
import io.github.zhh_lgtm.nexo.kernel.api.ContentPart
import io.github.zhh_lgtm.nexo.kernel.api.FilePart
import io.github.zhh_lgtm.nexo.kernel.api.ImagePart
import io.github.zhh_lgtm.nexo.kernel.api.VideoPart

/** Shared by chat and meeting projections so produced media stays native in both surfaces. */
internal fun nexoArtifactContentPart(messageId: String, artifactId: String, name: String, mediaType: String? = null, path: String? = null): ContentPart {
    val artifact = io.github.zhh_lgtm.nexo.kernel.api.ArtifactId(artifactId)
    val mime = NexoArtifactMedia.mimeType(mediaType, name, path)
    return when (NexoArtifactMedia.kind(mime, name, path)) {
        NexoArtifactMedia.Kind.IMAGE -> ImagePart("$messageId:image", artifact, mime)
        NexoArtifactMedia.Kind.AUDIO -> AudioPart("$messageId:audio", artifact, mime, null)
        NexoArtifactMedia.Kind.VIDEO -> VideoPart("$messageId:video", artifact, mime, null)
        else -> FilePart("$messageId:file", artifact, name)
    }
}

internal fun AgentTokenUsage.toUi(): TokenUsageUi =
    TokenUsageUi(
        contextTokens = contextTokens,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        reasoningTokens = reasoningTokens,
        cachedTokens = cachedTokens,
    )
