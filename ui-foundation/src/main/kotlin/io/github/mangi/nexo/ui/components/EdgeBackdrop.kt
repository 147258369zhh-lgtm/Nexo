package io.github.mangi.nexo.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop

// Match the maximum supported material blur. Leave a margin on the content-facing edge.
private val SampleMargin = 32.dp

internal fun edgeTranslation(sourceHeight: Int, sampleHeight: Float, bottom: Boolean): Float =
    if (bottom) (sampleHeight - sourceHeight).coerceAtMost(0f) else 0f

/**
 * Reference the existing display list over an opaque theme canvas underlay.
 * Without an opaque underlay, dark text recorded on transparent pixels blurs with premultiplied
 * rgba(0,0,0,0) into dark smudges beneath light Liquid Glass surfaces.
 */
@Composable
private fun rememberEdgeSample(source: GraphicsLayer, bottom: Boolean): LayerBackdrop {
    val underlay = LocalNexoThemeTokens.current.surface.canvas
    return rememberLayerBackdrop(onDrawUnderlay = {
        clipRect {
            drawRect(underlay)
            translate(top = edgeTranslation(source.size.height, size.height, bottom)) { drawLayer(source) }
        }
    })
}

/** Chat bubbles still use the full wallpaper. Only the bar and its controls see this strip. */
@Composable
fun HeaderBackdropRegion(
    source: LayerBackdrop?,
    enabled: Boolean,
    content: @Composable (LayerBackdrop?) -> Unit,
) {
    if (source == null || !enabled) {
        content(source)
        return
    }
    val sample = rememberEdgeSample(source.graphicsLayer, bottom = false)
    Box {
        Box(Modifier.matchParentSize().layout { measurable, constraints ->
            val height = constraints.maxHeight
            val capture = height + SampleMargin.roundToPx()
            val layer = measurable.measure(constraints.copy(minHeight = capture, maxHeight = capture))
            layout(layer.width, height) { layer.place(0, 0) }
        }.layerBackdrop(sample))
        content(sample)
    }
}

class BottomBackdropRegion internal constructor(
    internal val source: GraphicsLayer,
    val sample: LayerBackdrop,
)

@Composable
fun rememberBottomBackdropRegion(enabled: Boolean): BottomBackdropRegion? {
    if (!enabled) return null
    val source = rememberGraphicsLayer()
    val sample = rememberEdgeSample(source, bottom = true)
    return androidx.compose.runtime.remember(source, sample) { BottomBackdropRegion(source, sample) }
}

@Composable
fun BottomBackdropContent(
    region: BottomBackdropRegion?,
    bottomInset: Dp,
    content: @Composable BoxScope.() -> Unit,
) {
    if (region == null) {
        Box(Modifier.fillMaxSize(), content = content)
        return
    }
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.matchParentSize().drawWithContent {
            if (drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                region.source.record { this@drawWithContent.drawContent() }
                drawLayer(region.source)
            } else {
                drawContent()
            }
        }, content = content)
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .height(bottomInset + SampleMargin).layerBackdrop(region.sample))
    }
}
