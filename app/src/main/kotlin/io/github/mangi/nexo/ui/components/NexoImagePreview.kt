package io.github.mangi.nexo.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import io.github.mangi.nexo.data.repository.NexoArtifactAccess
import io.github.mangi.nexo.ui.markdown.ImageLoadState
import io.github.mangi.nexo.ui.markdown.MarkdownImageLoader
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun NexoImagePreview(
    uri: String,
    label: String,
    show: Boolean,
    onDismiss: () -> Unit,
    artifactId: String? = null,
    attachmentSource: NexoAttachmentSource? = null,
) {
    if (!show) return
    val context = LocalContext.current
    val access = remember(context) { NexoArtifactAccess(context) }
    val resolvedSource = remember(uri, label, artifactId, attachmentSource) {
        attachmentSource ?: NexoAttachmentSource(uri, label, "image/*", artifactId = artifactId)
    }
    val scope = rememberCoroutineScope()
    var saving by remember(artifactId, uri) { mutableStateOf(false) }
    var chromeVisible by remember(uri) { mutableStateOf(true) }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/*")) { target ->
        if (target != null) scope.launch {
            saving = true
            try {
                if (artifactId != null) access.exportTo(artifactId, target)
                else MarkdownImageLoader.exportOriginal(context, uri, target)
                toast(context, "图片已保存")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                toast(context, "图片保存失败")
            } finally {
                saving = false
            }
        }
    }
    val state by produceState<ImageLoadState>(ImageLoadState.Loading, uri) {
        value = MarkdownImageLoader.load(context, uri)
    }
    val previewReady = state is ImageLoadState.Ready
    val regionInfo by produceState<NexoRegionImageLoader.Info?>(null, uri, previewReady) {
        if (previewReady) value = NexoRegionImageLoader.info(context, uri)
    }
    var requestedScale by remember(uri) { mutableStateOf<Float?>(null) }
    val horizontal = rememberScrollState()
    val vertical = rememberScrollState()
    val colors = MiuixTheme.colorScheme
    NexoMediaPreviewWindow(onDismiss) {
        Box(Modifier.fillMaxSize().background(Color(0xF00B0D11))) {
            when (val current = state) {
                ImageLoadState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(160.dp, 120.dp).clip(RoundedCornerShape(16.dp)).background(Color.White.copy(alpha = 0.08f)))
                }
                is ImageLoadState.Failed -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(current.reason, color = Color(0xFFFF6B6B), style = MiuixTheme.textStyles.footnote1)
                }
                is ImageLoadState.Ready -> BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = LocalDensity.current
                    val viewportWidth = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
                    val viewportHeight = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
                    val fitScale = minOf(viewportWidth / current.bitmap.width, viewportHeight / current.bitmap.height)
                    val original = regionInfo?.takeIf {
                        val originalRatio = it.width.toDouble() / it.height
                        val previewRatio = current.bitmap.width.toDouble() / current.bitmap.height
                        kotlin.math.abs(originalRatio / previewRatio - 1.0) < .01
                    }
                    val nativeSizeAvailable = original != null && maxOf(original.width, original.height) <= 32_000
                    val nativeScale = if (nativeSizeAvailable) original!!.width.toFloat() / current.bitmap.width else 1f
                    val minScale = minOf(fitScale, 1f)
                    val maxScale = minOf(32_000f / maxOf(current.bitmap.width, current.bitmap.height), maxOf(fitScale, nativeScale, 4f))
                    val scale = requestedScale?.coerceIn(minScale, maxScale) ?: fitScale
                    val liveScale by rememberUpdatedState(scale)
                    fun resetImage() {
                        requestedScale = null
                        scope.launch { horizontal.scrollTo(0); vertical.scrollTo(0) }
                    }
                    val displayWidth = current.bitmap.width * scale
                    val displayHeight = current.bitmap.height * scale
                    Box(Modifier.fillMaxSize().clipToBounds()
                        .pointerInput(uri, fitScale, minScale, maxScale) {
                            detectTapGestures(
                                onTap = { chromeVisible = !chromeVisible },
                                onDoubleTap = {
                                    if (liveScale > fitScale * 1.05f) resetImage()
                                    else requestedScale = (fitScale * 2.4f).coerceIn(minScale, maxScale)
                                },
                            )
                        }.pointerInput(uri, minScale, maxScale) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                var zoom: Float? = null
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    if (event.changes.count { it.pressed } >= 2) {
                                        zoom = ((zoom ?: liveScale) * event.calculateZoom()).coerceIn(minScale, maxScale)
                                        requestedScale = zoom
                                        event.changes.forEach { it.consume() }
                                    }
                                } while (event.changes.any { it.pressed })
                            }
                        }) {
                        val imageBitmap = remember(current.bitmap) { current.bitmap.asImageBitmap() }
                        Box(Modifier.fillMaxSize().horizontalScroll(horizontal).verticalScroll(vertical)
                            .sizeIn(minWidth = with(density) { viewportWidth.toDp() }, minHeight = with(density) { viewportHeight.toDp() }),
                            contentAlignment = Alignment.Center) {
                            Image(imageBitmap, label,
                                Modifier.size(with(density) { displayWidth.toDp() }, with(density) { displayHeight.toDp() }),
                                contentScale = ContentScale.FillBounds)
                        }
                        if (original != null && scale > 1f && (original.width > current.bitmap.width || original.height > current.bitmap.height)) {
                            val visibleWidth = minOf(viewportWidth, displayWidth)
                            val visibleHeight = minOf(viewportHeight, displayHeight)
                            val detail by produceState<android.graphics.Bitmap?>(
                                null, uri, original, displayWidth, displayHeight, visibleWidth, visibleHeight,
                            ) {
                                snapshotFlow {
                                    val left = (horizontal.value / displayWidth * original.width).toInt().coerceIn(0, original.width - 1)
                                    val top = (vertical.value / displayHeight * original.height).toInt().coerceIn(0, original.height - 1)
                                    val right = kotlin.math.ceil((horizontal.value + visibleWidth) / displayWidth * original.width).toInt().coerceIn(left + 1, original.width)
                                    val bottom = kotlin.math.ceil((vertical.value + visibleHeight) / displayHeight * original.height).toInt().coerceIn(top + 1, original.height)
                                    android.graphics.Rect(left, top, right, bottom)
                                }.collectLatest { rect ->
                                    value = null
                                    delay(120)
                                    value = NexoRegionImageLoader.region(context, uri, rect, visibleWidth.toInt(), visibleHeight.toInt())
                                }
                            }
                            detail?.let { bitmap ->
                                val detailBitmap = remember(bitmap) { bitmap.asImageBitmap() }
                                Image(
                                    detailBitmap,
                                    null,
                                    Modifier.offset {
                                        IntOffset(
                                            ((viewportWidth - displayWidth).coerceAtLeast(0f) / 2f).roundToInt(),
                                            ((viewportHeight - displayHeight).coerceAtLeast(0f) / 2f).roundToInt(),
                                        )
                                    }.size(with(density) { visibleWidth.toDp() }, with(density) { visibleHeight.toDp() }),
                                    contentScale = ContentScale.FillBounds,
                                )
                            }
                        }
                        Canvas(Modifier.fillMaxSize()) {
                            val thickness = 3.dp.toPx()
                            if (horizontal.maxValue > 0) {
                                val track = size.width
                                val thumb = (track * track / (track + horizontal.maxValue)).coerceAtLeast(20.dp.toPx()).coerceAtMost(track)
                                val x = (track - thumb) * horizontal.value / horizontal.maxValue
                                drawRoundRect(Color.White.copy(alpha = .55f), Offset(x, size.height - thickness), Size(thumb, thickness))
                            }
                            if (vertical.maxValue > 0) {
                                val track = size.height
                                val thumb = (track * track / (track + vertical.maxValue)).coerceAtLeast(20.dp.toPx()).coerceAtMost(track)
                                val y = (track - thumb) * vertical.value / vertical.maxValue
                                drawRoundRect(Color.White.copy(alpha = .55f), Offset(size.width - thickness, y), Size(thickness, thumb))
                            }
                        }
                    }
                    AnimatedVisibility(
                        visible = chromeVisible,
                        enter = fadeIn(tween(160)),
                        exit = fadeOut(tween(180)),
                        modifier = Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        Box(
                            Modifier.nexoGlassSurface(cornerRadius = 22.dp, elevated = true).padding(horizontal = 6.dp, vertical = 2.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(
                                Modifier.horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                NexoMediaPill("适屏", ::resetImage, selected = requestedScale == null)
                                NexoMediaPill(if (nativeSizeAvailable) "原尺寸" else "1:1", {
                                    requestedScale = nativeScale
                                    scope.launch { horizontal.scrollTo(0); vertical.scrollTo(0) }
                                }, selected = requestedScale == nativeScale)
                                NexoMediaPill("缩小图片", { requestedScale = (scale / 1.5f).coerceIn(minScale, maxScale) },
                                    icon = NexoIcons.ZoomOut, iconOnly = true, enabled = scale > minScale + .001f)
                                Text("${(scale * 100).toInt()}%", modifier = Modifier.widthIn(min = 38.dp),
                                    style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                                NexoMediaPill("放大图片", { requestedScale = (scale * 1.5f).coerceIn(minScale, maxScale) },
                                    icon = NexoIcons.ZoomIn, iconOnly = true, enabled = scale < maxScale - .001f)
                            }
                        }
                    }
                }
            }
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(tween(160)),
                exit = fadeOut(tween(180)),
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().safeDrawingPadding().padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .nexoGlassSurface(cornerRadius = 22.dp, elevated = true)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, Modifier.weight(1f).padding(start = 8.dp),
                        style = MiuixTheme.textStyles.footnote1, color = colors.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
                        if (artifactId != null) {
                            ImageFileAction(NexoIcons.ContentCopy, "复制图片") {
                                scope.launch {
                                    runCatching { access.shareUri(artifactId) }.onSuccess { (shared, _) ->
                                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, label, shared))
                                        toast(context, "图片已复制")
                                    }.onFailure { toast(context, "无法复制图片") }
                                }
                            }
                        }
                        ImageFileAction(NexoIcons.Download, if (saving) "保存中" else "保存图片", enabled = !saving) {
                            saveLauncher.launch(safeMediaName(label, if (artifactId != null) "png" else extensionFor(context, uri)))
                        }
                        ImageFileAction(NexoIcons.Share, "分享图片") {
                            scope.launch {
                                runCatching {
                                    if (artifactId != null) access.launch(artifactId, share = true)
                                    else resolvedSource.launch(context, share = true)
                                }.onFailure { toast(context, "无法分享图片") }
                            }
                        }
                        ImageFileAction(NexoIcons.OpenInNew, "外部打开") {
                            scope.launch {
                                runCatching {
                                    if (artifactId != null) access.launch(artifactId, share = false)
                                    else resolvedSource.launch(context, share = false)
                                }.onFailure { toast(context, "没有可打开图片的应用") }
                            }
                        }
                    }
                    PreviewAction(NexoIcons.Close, "关闭预览", onClick = onDismiss)
                }
            }
        }
    }
}

@Composable
private fun ImageFileAction(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, enabled: Boolean = true, onClick: () -> Unit) {
    NexoCompactAction(text = "", icon = icon, enabled = enabled, onClick = onClick,
        modifier = Modifier.size(44.dp).semantics { contentDescription = description })
}

@Composable
private fun PreviewAction(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(44.dp)) {
        Icon(icon, description, Modifier.size(20.dp), tint = MiuixTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .38f))
    }
}

private fun toast(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

private fun safeMediaName(label: String, fallbackExtension: String): String {
    val name = label.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim('.', ' ').take(160)
    if (name.isBlank()) return "Nexo-media.$fallbackExtension"
    return if (name.substringAfterLast('.', "").isBlank()) "$name.$fallbackExtension" else name
}

private fun extensionFor(context: Context, uri: String): String = when (android.net.Uri.parse(uri).scheme?.lowercase()) {
    "data" -> uri.substringBefore(',').substringAfter("data:image/", "img").substringBefore(';').takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) }?.lowercase() ?: "img"
    "content" -> context.contentResolver.getType(android.net.Uri.parse(uri))?.substringAfter('/', "img")
        ?.takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) }?.lowercase() ?: "img"
    else -> uri.substringBefore('?').substringBefore('#').substringAfterLast('.', "img").takeIf { it.matches(Regex("[A-Za-z0-9]{1,8}")) }?.lowercase() ?: "img"
}
