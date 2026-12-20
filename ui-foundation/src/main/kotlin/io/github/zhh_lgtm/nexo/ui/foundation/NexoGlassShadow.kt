package io.github.zhh_lgtm.nexo.ui.foundation

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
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
): Modifier {
    if (!hardwareAccelerated || !isRuntimeShaderSupported()) return this
    return drawWithCache {
        val component = size
        val scale = density / GlassDefaults.SourceDensity
        val reach = (shadow.radius * scale).coerceAtLeast(1f)
        val insetX = ceil(reach + abs(shadow.offsetX) * scale)
        val insetY = ceil(reach + abs(shadow.offsetY) * scale)
        val expanded = IntSize(
            ceil(component.width + 2f * insetX).toInt(),
            ceil(component.height + 2f * insetY).toInt(),
        )
        val layer = obtainGraphicsLayer()
        val shader = createGlassShadowShader()
        val shape = GlassShape(cornerRadius)
        layer.record(size = expanded) {
            translate(insetX, insetY) {
                drawGlassShadowForSize(component, shape, shadow, shader = shader)
            }
        }
        onDrawWithContent {
            if (drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
                translate(-insetX, -insetY) { drawLayer(layer) }
            }
            drawContent()
        }
    }
}
