package io.github.mangi.nexo.ui.components

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.mangi.nexo.agent.network.NexoHttpClient
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.MediaExtractor
import android.media.MediaCodecList
import android.media.MediaFormat
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalView
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import io.github.mangi.nexo.data.repository.NexoArtifactAccess
import io.github.mangi.nexo.data.repository.NexoArtifactMedia
import io.github.mangi.nexo.ui.markdown.MarkdownImage
import io.github.mangi.nexo.ui.markdown.MarkdownImageBlock
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Created only after the caller validates a sent path or resolves a verified ledger record. */
internal data class NexoAttachmentSource(
    val uri: String,
    val label: String,
    val mime: String,
    val byteCount: Long? = null,
    val artifactId: String? = null,
    val validate: () -> Boolean = { true },
) {
    fun input(context: Context): InputStream {
        check(validate()) { "文件已不可读取" }
        val parsed = Uri.parse(uri)
        return when (parsed.scheme?.lowercase()) {
            "file", "content" -> context.contentResolver.openInputStream(parsed) ?: error("无法读取文件")
            "http", "https" -> {
                val response = AttachmentNetwork.client.newCall(okhttp3.Request.Builder().url(uri).build()).execute()
                if (!response.isSuccessful) { response.close(); error("文件请求失败") }
                object : java.io.FilterInputStream(response.body.byteStream()) {
                    override fun close() { try { super.close() } finally { response.close() } }
                }
            }
            "data" -> {
                require(uri.length <= 18 * 1024 * 1024 && uri.startsWith("data:image/", true)) { "不支持的内嵌文件" }
                val comma = uri.indexOf(','); require(comma > 0)
                val bytes = if (uri.substring(0, comma).endsWith(";base64", true)) android.util.Base64.decode(uri.substring(comma + 1), android.util.Base64.DEFAULT)
                    else Uri.decode(uri.substring(comma + 1)).toByteArray(Charsets.UTF_8)
                require(bytes.size <= 12 * 1024 * 1024)
                bytes.inputStream()
            }
            else -> error("不支持的文件地址")
        }
    }
    suspend fun export(context: Context, destination: Uri) = withContext(Dispatchers.IO) {
        try {
            val output = context.contentResolver.openOutputStream(destination, "wt") ?: error("无法保存文件")
            output.use { sink -> input(context).use { stream ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = stream.read(buffer); if (count < 0) break
                    total += count
                    if (uri.startsWith("http://") || uri.startsWith("https://")) require(total <= 256L * 1024 * 1024) { "网络文件超过保存限额" }
                    sink.write(buffer, 0, count)
                }
            } }
        } catch (failure: Throwable) { runCatching { context.contentResolver.delete(destination, null, null) }; throw failure }
    }
    private suspend fun shareUri(context: Context): Uri = withContext(Dispatchers.IO) {
        if (artifactId != null) return@withContext NexoArtifactAccess(context).prepareShare(artifactId)
        val root = File(context.cacheDir, "workspace-share").apply { check(isDirectory || mkdirs()) }
        val expiry = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        root.listFiles()?.filter { it.isFile && it.lastModified() < expiry }?.forEach { it.delete() }
        val file = File(root, "${UUID.randomUUID()}-${safeAttachmentName(label)}")
        try {
            file.outputStream().use { output -> input(context).use { stream ->
                val buffer = ByteArray(64 * 1024); var bytes = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = stream.read(buffer); if (count < 0) break
                    bytes += count; check(bytes <= 256L * 1024 * 1024) { "分享上限 256 MiB，可保存到文件" }
                    output.write(buffer, 0, count)
                }
            } }
            FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        } catch (failure: Throwable) { file.delete(); throw failure }
    }
    suspend fun launch(context: Context, share: Boolean = false) {
        val uri = shareUri(context)
        withContext(Dispatchers.Main) {
            if (!share && mime == "application/vnd.android.package-archive" && !context.packageManager.canRequestPackageInstalls()) {
                // The system owns this permission. The card remains available for the next explicit click.
                context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                NexoNotice.show(context, "允许此来源后，返回并再次点打开交给系统安装器", NexoNotice.LONG)
                return@withContext
            }
            val intent = if (share) Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
                else Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = ClipData.newRawUri(label, uri)
            context.startActivity((if (share) Intent.createChooser(intent, null) else intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

internal fun safeAttachmentName(label: String): String = label.substringAfterLast('/').substringAfterLast('\\')
    .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim('.', ' ').take(160).ifBlank { "Nexo-file" }

@Composable
internal fun rememberArtifactSource(uri: String, artifactId: String, mime: String, fallbackLabel: String): NexoAttachmentSource {
    val context = LocalContext.current
    val record by produceState<io.github.zhh_lgtm.nexo.application.api.ArtifactRecord?>(null, artifactId) {
        value = withContext(Dispatchers.IO) { NexoArtifactAccess(context).record(artifactId) }
    }
    return remember(uri, artifactId, mime, record) { NexoAttachmentSource(uri, record?.label ?: fallbackLabel, mime,
        artifactId = artifactId.takeIf { record != null }, validate = { record == null || NexoArtifactAccess(context).readableUri(artifactId) == uri }) }
}

@Composable
internal fun NexoAttachmentContent(source: NexoAttachmentSource, modifier: Modifier = Modifier, durationMs: Long? = null,
    width: Int? = null, height: Int? = null, onOpenImage: (() -> Unit)? = null) {
    val kind = NexoArtifactMedia.kind(source.mime, source.label)
    when (kind) {
        NexoArtifactMedia.Kind.IMAGE -> {
            var localPreview by remember(source.uri) { mutableStateOf(false) }
            MarkdownImageBlock(
                block = MarkdownImage(0, source.uri, source.label),
                modifier = modifier,
                onInternalOpen = onOpenImage ?: { localPreview = true },
            )
            if (localPreview) {
                NexoImagePreview(
                    uri = source.uri,
                    label = source.label,
                    show = true,
                    onDismiss = { localPreview = false },
                    artifactId = source.artifactId,
                    attachmentSource = source,
                )
            }
        }
        NexoArtifactMedia.Kind.AUDIO, NexoArtifactMedia.Kind.VIDEO -> NexoPlayableAttachment(source, kind == NexoArtifactMedia.Kind.VIDEO, modifier, durationMs, width, height)
        else -> NexoFileCard(source, modifier)
    }
}

private object VideoFrames {
    private val limit = Semaphore(1)
    private val cache = object : android.util.LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    suspend fun load(context: Context, source: NexoAttachmentSource): Bitmap? = withContext(Dispatchers.IO) {
        cache.get(source.uri)?.let { return@withContext it }
        limit.withPermit {
            cache.get(source.uri)?.let { return@withPermit it }
            currentCoroutineContext().ensureActive()
            if (!source.validate()) return@withPermit null
            runCatching {
                MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(context, Uri.parse(source.uri))
                    val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()?.coerceAtLeast(1) ?: 640
                    val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()?.coerceAtLeast(1) ?: 360
                    val scale = minOf(1f, 720f / maxOf(width, height))
                    retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, (width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
                }
            }.getOrNull()?.also { currentCoroutineContext().ensureActive(); cache.put(source.uri, it) }
        }
    }
}

/** Same on-demand player and lifecycle release for sent files and output artifacts. */
@Composable
private fun NexoPlayableAttachment(source: NexoAttachmentSource, video: Boolean, modifier: Modifier, durationMs: Long?, width: Int?, height: Int?) {
    val context = LocalContext.current
    val playback = rememberNexoMediaPlayback(source.uri, durationMs)
    LaunchedEffect(source.uri, video, playback) {
        if (!video && playback.duration <= 0) {
            AudioDurations.load(context, source)?.let(playback::setPrefetchedDuration)
        }
    }
    val scope = rememberCoroutineScope()
    val hostView = LocalView.current
    var visible by remember(source.uri) { mutableStateOf(false) }
    var capacityFailure by remember(source.uri) { mutableStateOf<String?>(null) }
    var checking by remember(source.uri) { mutableStateOf(false) }
    val frame by produceState<Bitmap?>(null, source.uri, video, visible) {
        if (video && visible && value == null) value = VideoFrames.load(context, source)
    }
    val actions = rememberNexoMediaFileActions(source)
    LaunchedEffect(visible) { if (!visible) playback.pause() }
    fun toggle() {
        if (checking) return
        if (playback.player != null && playback.failure == null) { playback.toggle(); return }
        scope.launch {
            checking = true
            try {
                capacityFailure = probeMediaDecoder(context, source, video)
                if (capacityFailure == null) playback.toggle()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { capacityFailure = "文件已不可读取，可从原文件位置恢复" }
            finally { checking = false }
        }
    }
    val fullscreen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) result.data?.extras?.mediaSnapshot()?.let { state ->
            scope.launch {
                val accessible = withContext(Dispatchers.IO) { runCatching { source.validate() }.getOrDefault(false) }
                if (accessible) playback.restore(if (visible) state else state.copy(play = false), prepare = visible)
            }
        }
    }
    fun openFullscreen() {
        val snapshot = playback.snapshot()
        val intent = NexoVideoSession.create(context, NexoVideoSession.Request(
            source, playback.duration.takeIf { it > 0 }, snapshot, frame,
        ))
        playback.release() // Only the visible player owns a video decoder.
        try { fullscreen.launch(intent) }
        catch (_: Exception) {
            NexoVideoSession.clear(intent.getStringExtra(NexoVideoSession.KEY))
            playback.restore(snapshot)
            NexoNotice.show(context, "无法打开全屏播放器", NexoNotice.SHORT)
        }
    }
    val cardShape = RoundedCornerShape(14.dp)
    val visibilityMod = modifier.onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        visible = coordinates.isAttached && bounds.width > 0 && bounds.height > 0 && bounds.right > 0 && bounds.bottom > 0 && bounds.left < hostView.rootView.width && bounds.top < hostView.rootView.height
    }
    val error = capacityFailure ?: playback.failure
    if (!video) {
        Column(
            modifier = visibilityMod
                .fillMaxWidth()
                .clip(cardShape)
                .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f))
                .border(0.5.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.30f), cardShape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            NexoAudioPlayerBar(
                label = source.label,
                playback = playback,
                checking = checking,
                onPlayPause = ::toggle,
                onSave = actions.save,
                onShare = actions.share,
                saving = actions.saving,
            )
            error?.let {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(it, Modifier.weight(1f), style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.error)
                    NexoMediaPill("外部打开", actions.open, icon = NexoIcons.OpenInNew)
                }
            }
        }
        return
    }
    Column(
        modifier = visibilityMod
            .fillMaxWidth()
            .clip(cardShape)
            .background(MiuixTheme.colorScheme.surfaceContainer.copy(alpha = 0.72f))
            .border(0.5.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.30f), cardShape),
    ) {
        val ratio = if (width != null && height != null && width > 0 && height > 0) width.toFloat() / height
            else frame?.let { it.width.toFloat() / it.height } ?: 16f / 9f
        val frameShape = RoundedCornerShape(14.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 300.dp)
                .aspectRatio(ratio.coerceIn(0.35f, 3.2f))
                .clip(frameShape)
                .background(Color.Black)
                .clickable(enabled = !checking, onClick = ::toggle),
            contentAlignment = Alignment.Center,
        ) {
            NexoVideoSurface(playback, frame, source.label)
            if ((frame == null && !playback.ready && !playback.playing) || checking || playback.loading) {
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.52f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = NexoIcons.HourglassTop,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = Color.White.copy(alpha = 0.85f),
                    )
                }
            } else if (!playback.playRequested) {
                Box(
                    Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.56f))
                        .border(0.5.dp, Color.White.copy(alpha = 0.28f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = NexoIcons.PlayArrow,
                        contentDescription = "播放视频",
                        modifier = Modifier.size(28.dp),
                        tint = Color.White,
                    )
                }
            }
            if (!playback.playing && playback.duration > 0L) {
                Text(
                    text = mediaTime(playback.duration),
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = "tnum",
                    ),
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                )
            }
        }
        NexoPlaybackControls(
            playback = playback,
            checking = checking,
            onPlayPause = ::toggle,
            onFullscreen = ::openFullscreen,
            onSave = actions.save,
            onShare = actions.share,
            saving = actions.saving,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
        )
        error?.let {
            Row(
                Modifier.fillMaxWidth().padding(start = 10.dp, end = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(it, Modifier.weight(1f), style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.error)
                NexoMediaPill("外部打开", actions.open, icon = NexoIcons.OpenInNew)
            }
        }
    }
}

/** Track MIME and device codecs are probed together; failed probes defer to the player, never claim success. */
private suspend fun probeMediaDecoder(context: Context, source: NexoAttachmentSource, video: Boolean): String? = withContext(Dispatchers.IO) {
    check(source.validate()) { "文件已不可读取" }
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(context, Uri.parse(source.uri), null)
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val prefix = if (video) "video/" else "audio/"
        val tracks = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }.filter { it.getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true }
        if (tracks.isEmpty()) return@withContext null // Some supported containers are handled by ExoPlayer's extractors.
        val supported = tracks.any { format -> format.getString(MediaFormat.KEY_MIME) == "audio/raw" || codecs.findDecoderForFormat(format) != null }
        if (supported) null else "设备没有匹配的${if (video) "视频" else "音频"}解码器，可保存或外部打开"
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null }
    finally { extractor.release() }
}

private object AttachmentNetwork {
    val client = NexoHttpClient.base.newBuilder().connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS).callTimeout(30, java.util.concurrent.TimeUnit.SECONDS).build()
}
