package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs
import kotlin.math.ceil
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.material.GlassShadow
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.material.createGlassShadowShader
import top.yukonga.miuix.kmp.material.drawGlassShadowForSize
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported

/**
 * Draws the Miuix glass shadow from a cached draw record. The runtime shader is created once per
 * cache record, so scrolling surfaces do not allocate a shader for every frame.
 */
fun Modifier.nexoGlassShadow(
    cornerRadius: Dp,
    shadow: GlassShadow,
    hardwareAccelerated: Boolean,
    quality: androidx.compose.runtime.State<Float>,
): Modifier {
    if (!hardwareAccelerated || !isRuntimeShaderSupported()) return this
    return drawWithCache {
        val component = size
        // LayoutNodeDrawScope delegates density to its current canvas. Passing the scope
        // back as the recording density creates a cycle when the shader reads a dp value.
        val recordingDensity = Density(density, fontScale)
        val direction = layoutDirection
        val scale = density / GlassDefaults.SourceDensity
        val reach = (shadow.radius * scale).coerceAtLeast(1f)
        val insetX = ceil(reach + abs(shadow.offsetX) * scale)
        val insetY = ceil(reach + abs(shadow.offsetY) * scale)
        val expanded = IntSize(
            ceil(component.width + 2f * insetX).toInt(),
            ceil(component.height + 2f * insetY).toInt(),
        )
        val layer = obtainGraphicsLayer()
        layer.compositingStrategy = CompositingStrategy.Offscreen
        val shape = GlassShape(cornerRadius)
        val interior = Path().apply {
            addRoundRect(RoundRect(0f, 0f, component.width, component.height,
                CornerRadius(cornerRadius.toPx().coerceAtMost(component.minDimension / 2f))))
        }
        var recorded = false
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(width = 2f * density)
        val radius = CornerRadius(cornerRadius.toPx().coerceAtMost(component.minDimension / 2f))
        onDrawWithContent {
            val weight = quality.value
            if (weight < 1f) {
                clipPath(interior, clipOp = ClipOp.Difference) {
                    drawRoundRect(
                        shadow.color.copy(alpha = shadow.color.alpha * (1f - weight) * 0.48f),
                        cornerRadius = radius,
                        style = stroke,
                    )
                }
            }
            if (weight > 0f && drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                // Rows first composed during a fling never allocate a shader until they settle.
                if (!recorded) {
                    val shader = createGlassShadowShader()
                    layer.record(recordingDensity, direction, expanded) {
                        translate(insetX, insetY) {
                            clipPath(interior, clipOp = ClipOp.Difference) {
                                drawGlassShadowForSize(component, shape, shadow, shader = shader)
                            }
                        }
                    }
                    recorded = true
                }
                layer.alpha = weight
                translate(-insetX, -insetY) { drawLayer(layer) }
            }
            drawContent()
        }
    }
}
