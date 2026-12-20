package io.github.mangi.nexo.ui.components

import androidx.compose.runtime.Immutable

/**
 * 缩放后传递至 AGSL Shader 的透镜几何参数。
 */
@Immutable
internal data class ScaledLensUniforms(
    val extentWidth: Float,
    val extentHeight: Float,
    val inset: Float,
    val radius: Float,
    val rim: Float,
    val bend: Float,
)

/**
 * 将未缩放组件尺寸与 Miuix `BackdropEffectScope.downscaleFactor` 同步换算为纹理空间坐标，
 * 避免真机开启高半径高斯模糊降采样后 Shader 越界采样产生黑块与白角。
 */
internal fun computeScaledLensUniforms(
    widthPx: Float,
    heightPx: Float,
    paddingPx: Float,
    radiusPx: Float,
    rimPx: Float,
    bendPx: Float,
    downscaleFactor: Float,
): ScaledLensUniforms? {
    val scale = downscaleFactor.coerceAtLeast(1f)
    val w = widthPx / scale
    val h = heightPx / scale
    if (w <= 2f || h <= 2f) return null
    val inset = if (scale > 1f) (paddingPx / scale).toInt().toFloat().coerceAtLeast(0f) else paddingPx.coerceAtLeast(0f)
    val minHalf = minOf(w, h) * 0.5f
    val safeRadius = (radiusPx / scale).coerceIn(0.5f, minHalf)
    val safeRim = (rimPx / scale).coerceIn(0.8f, minHalf)
    val maxBendFromInset = if (inset >= 1f) inset * 0.85f else minHalf * 0.24f
    val safeBend = (bendPx / scale).coerceIn(0f, minOf(maxBendFromInset, minHalf * 0.45f))
    return ScaledLensUniforms(
        extentWidth = w,
        extentHeight = h,
        inset = inset,
        radius = safeRadius,
        rim = safeRim,
        bend = safeBend,
    )
}

/**
 * 物理光学曲面透镜 Shader（iOS 26 边缘液态折射 + 色散 + 对角双峰高光）：
 * 1. 中心平直区（`sd < -rim`）走 1-tap 极速直采通路，保证大面积容器高帧率与文字清晰；
 * 2. 所有采样点严格钳位到 `[texMin, texMax]` 并输出合法预乘透明通道，彻底根除越界黑块；
 * 3. 保持 `(extent, inset, radius, rim, bend)` 契约不变以兼容既有单测。
 */
internal const val NexoLensShader = """
uniform shader source;
uniform float2 extent;
uniform float inset;
uniform float radius;
uniform float rim;
uniform float bend;
half4 main(float2 p) {
    float2 uv = p - float2(inset);
    float2 texMin = float2(inset) + float2(0.5);
    float2 texMax = max(float2(inset) + extent - float2(0.5), texMin);
    float2 halfSize = extent * 0.5;
    float2 centered = uv - halfSize;
    float2 q = abs(centered) - (halfSize - float2(radius));
    float2 outside = max(q, float2(0.0));
    float sd = length(outside) + min(max(q.x, q.y), 0.0) - radius;
    if (sd < -rim) {
        return source.eval(clamp(p, texMin, texMax));
    }
    float2 axis = q.x > q.y ? float2(1.0, 0.0) : float2(0.0, 1.0);
    float2 normal = length(outside) > 0.001 ? normalize(outside) : axis;
    normal *= sign(centered);
    float dist = clamp(abs(sd) / max(rim, 0.001), 0.0, 1.0);
    float curve = 1.0 - dist;
    float lens = curve * curve * (3.0 - 2.0 * curve);
    float2 baseSample = uv - normal * lens * bend;
    float2 chroma = normal * (lens * bend * 0.14);
    float2 sampleR = clamp(baseSample + float2(inset) + chroma, texMin, texMax);
    float2 sampleG = clamp(baseSample + float2(inset), texMin, texMax);
    float2 sampleB = clamp(baseSample + float2(inset) - chroma, texMin, texMax);
    half r = source.eval(sampleR).r;
    half4 g4 = source.eval(sampleG);
    half b = source.eval(sampleB).b;
    half4 color = half4(r, g4.g, b, g4.a);
    float2 lightVec = normalize(float2(-0.55, -0.83));
    float lightDir = dot(normal, lightVec);
    float primarySpec = pow(max(lightDir, 0.0), 1.8) * lens * 0.145;
    float secondarySpec = pow(max(-lightDir, 0.0), 2.4) * lens * 0.065;
    color.rgb = clamp(color.rgb + half3(primarySpec + secondarySpec) * g4.a, half3(0.0), half3(g4.a));
    return color;
}
"""
