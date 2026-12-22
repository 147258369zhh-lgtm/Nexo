package io.github.zhh_lgtm.nexo.ui.foundation

import android.app.ActivityManager
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.DialogWindowProvider
import io.github.zhh_lgtm.nexo.application.api.AppearancePerformanceMode
import io.github.zhh_lgtm.nexo.application.api.AppearanceSkin
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported

/** The scrolling body is captured once; cards never capture their own descendants. */
val LocalNexoBackdrop = staticCompositionLocalOf<LayerBackdrop?> { null }

@Immutable
data class GlassRenderPolicy(val sampleBackdrop: Boolean, val refract: Boolean)

fun glassRenderPolicy(
    skin: AppearanceSkin,
    blurEnabled: Boolean,
    shaderSupported: Boolean,
    hardwareAccelerated: Boolean,
    lowRamDevice: Boolean,
    refractionEnabled: Boolean = true,
    performanceMode: AppearancePerformanceMode = AppearancePerformanceMode.BALANCED,
): GlassRenderPolicy {
    if (performanceMode == AppearancePerformanceMode.ULTRA_SMOOTH) {
        return GlassRenderPolicy(sampleBackdrop = false, refract = false)
    }
    val sample = skin.isGlass && blurEnabled && shaderSupported && hardwareAccelerated && !lowRamDevice
    return GlassRenderPolicy(sample, sample && skin == AppearanceSkin.LIQUID_GLASS && refractionEnabled)
}

@Composable
fun rememberGlassRenderPolicy(): GlassRenderPolicy {
    val context = LocalContext.current
    val appearance = LocalAppearanceSettings.current
    val skin = LocalNexoDesignTokens.current.skin
    val blurEnabled = LocalBlurEnabled.current
    val hardwareAccelerated = LocalView.current.isHardwareAccelerated
    val lowRam = remember(context.applicationContext) {
        context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true
    }
    val shaderSupported = remember { isRuntimeShaderSupported() }
    return remember(
        skin,
        blurEnabled,
        shaderSupported,
        hardwareAccelerated,
        lowRam,
        appearance.glassRefractionEnabled,
        appearance.performanceMode,
    ) {
        glassRenderPolicy(
            skin = skin,
            blurEnabled = blurEnabled,
            shaderSupported = shaderSupported,
            hardwareAccelerated = hardwareAccelerated,
            lowRamDevice = lowRam,
            refractionEnabled = appearance.glassRefractionEnabled,
            performanceMode = appearance.performanceMode,
        )
    }
}

/** 独立 Dialog 窗口原生高斯后景模糊（FLAG_BLUR_BEHIND）。 */
@Composable
fun ApplyDialogWindowGlassBlur(blurRadius: Dp = LocalNexoDesignTokens.current.blurRadius) {
    val glass = LocalNexoDesignTokens.current.skin.isGlass
    val policy = rememberGlassRenderPolicy()
    val view = LocalView.current
    val density = LocalDensity.current
    val blurPx = with(density) { blurRadius.toPx().toInt() }.coerceIn(12, 84)
    DisposableEffect(view, glass, policy.sampleBackdrop, blurPx) {
        val window = (view.parent as? DialogWindowProvider)?.window
        val applied = if (window != null && glass && policy.sampleBackdrop) {
            runCatching {
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.attributes = window.attributes.apply { blurBehindRadius = blurPx }
                true
            }.getOrDefault(false)
        } else false
        onDispose {
            if (applied && window != null) {
                runCatching {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    window.attributes = window.attributes.apply { blurBehindRadius = 0 }
                }
            }
        }
    }
}
