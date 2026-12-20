package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.repository.NexoArtifactAccess
import io.github.mangi.nexo.data.repository.NexoArtifactMedia
import io.github.mangi.nexo.ui.screens.artwork.NexoWebArtworkActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.data.repository.ChatArtifactVersions
import io.github.zhh_lgtm.nexo.ui.chat.ArtifactCanvas
import io.github.zhh_lgtm.nexo.ui.chat.ArtifactSelection

/** Subject files share the same bounded viewers as message attachments. */
@Composable
internal fun SubjectArtifactPreview(artifactId: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var active by remember(artifactId) { mutableStateOf(artifactId) }
    var versions by remember(artifactId) { mutableStateOf(listOf(artifactId)) }
    var failure by remember(artifactId) { mutableStateOf<String?>(null) }
    val source by produceState<NexoAttachmentSource?>(null, active) {
        value = null
        failure = null
        try {
            value = withContext(Dispatchers.IO) {
                val access = NexoArtifactAccess(context)
                val record = access.record(active) ?: error("文件记录已不存在")
                val id = record.id
                val uri = access.readableUri(id) ?: error("文件已不可读取")
                val mime = NexoArtifactMedia.mimeType(record.mediaType, record.label, record.path)
                NexoAttachmentSource(uri, record.label, mime, record.sizeBytes, id,
                    validate = { NexoArtifactAccess(context).readableUri(id) == uri })
            }
            versions = withContext(Dispatchers.IO) { ChatArtifactVersions.siblings(context, active) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) { failure = e.localizedMessage ?: "文件暂不可预览" }
    }
    val loaded = source
    val selection = ArtifactSelection(versions, active) { active = it }
    if (loaded == null || loaded.artifactId != active) {
        ArtifactCanvas("文件预览", onDismiss, selection) { Text(failure ?: "正在读取文件…", Modifier.padding(16.dp)) }
    } else {
        key(active) { NexoBoundedFilePreview(loaded, onDismiss, selection) }
    }
}

@Composable
internal fun ProjectFilePreview(file: java.io.File, onDismiss: () -> Unit) {
    val source = remember(file) {
        val mime = NexoArtifactMedia.mimeType(null, file.name, file.path)
        NexoAttachmentSource(android.net.Uri.fromFile(file).toString(), file.name, mime,
            validate = { file.isFile && file.canRead() && file.canonicalFile == file.absoluteFile })
    }
    NexoBoundedFilePreview(source, onDismiss)
}

@Composable
internal fun IsolatedArtworkPreview(source: NexoAttachmentSource, dismiss: () -> Unit) {
    val context = LocalContext.current
    val colors = artworkPalette()
    val close by rememberUpdatedState(dismiss)
    var failure by remember(source.uri) { mutableStateOf<String?>(null) }
    LaunchedEffect(source.uri) {
        try {
            if (source.artifactId != null) NexoWebArtworkActivity.openArtifact(context, source.artifactId, colors)
            else {
                val html = withContext(Dispatchers.IO) {
                    val bytes = source.input(context).use { it.readNBytes(2 * 1024 * 1024 + 1) }
                    require(bytes.size <= 2 * 1024 * 1024) { "作品超出交互预览限额" }
                    val code = bytes.toString(Charsets.UTF_8)
                    val ext = source.label.substringAfterLast('.', "")
                    val kind = classifyRichCodeBlock(ext, code) ?: ChatRichBlockKind.HTML
                    artworkHtml(kind, code, ext, colors)
                }
                NexoWebArtworkActivity.openSource(context, html, "html")
            }
            close()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) { failure = e.localizedMessage ?: "作品无法预览" }
    }
    failure?.let { ArtifactCanvas(source.label, dismiss) { Text(it, Modifier.padding(16.dp)) } }
}
