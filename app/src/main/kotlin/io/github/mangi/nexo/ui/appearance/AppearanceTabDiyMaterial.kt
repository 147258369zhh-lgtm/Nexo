package io.github.mangi.nexo.ui.appearance

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Column
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AppearancePerformanceMode
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.AppearanceTopBarBlurStyle
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSliderPreference as SliderPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported

@Composable
internal fun DiyMaterialOpticsSection(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val blurSupported = isRuntimeShaderSupported()

    var opacityDraft by remember { mutableFloatStateOf(appearance.glassOpacityMultiplier * 100f) }
    var blurDraft by remember { mutableFloatStateOf(appearance.glassBlurMultiplier * 100f) }
    var borderDraft by remember { mutableFloatStateOf(appearance.glassBorderIntensity * 100f) }
    var atmosphereDraft by remember { mutableFloatStateOf(appearance.atmosphereIntensity * 100f) }
    var shadowDraft by remember { mutableFloatStateOf(appearance.shadowIntensity * 100f) }
    var cornerDraft by remember { mutableFloatStateOf(appearance.cornerRadiusScale * 100f) }

    LaunchedEffect(
        appearance.glassOpacityMultiplier,
        appearance.glassBlurMultiplier,
        appearance.glassBorderIntensity,
        appearance.atmosphereIntensity,
        appearance.shadowIntensity,
        appearance.cornerRadiusScale,
    ) {
        opacityDraft = appearance.glassOpacityMultiplier * 100f
        blurDraft = appearance.glassBlurMultiplier * 100f
        borderDraft = appearance.glassBorderIntensity * 100f
        atmosphereDraft = appearance.atmosphereIntensity * 100f
        shadowDraft = appearance.shadowIntensity * 100f
        cornerDraft = appearance.cornerRadiusScale * 100f
    }

    val performanceModes = AppearancePerformanceMode.entries
    val performanceLabels = listOf("极致顺滑（零模糊满帧）", "均衡流畅（推荐）", "旗舰全特效")
    val blurStyles = AppearanceTopBarBlurStyle.entries
    val blurStyleLabels = listOf(
        stringResource(R.string.appearance_blur_style_gaussian),
        stringResource(R.string.appearance_blur_style_progressive),
    )

    DiyCollapsibleSection(
        title = "玻璃材质、圆角、切边与投影",
        badge = "透度 ${opacityDraft.roundToInt()}% · 圆角 ${cornerDraft.roundToInt()}% · 切边 ${borderDraft.roundToInt()}%",
        icon = NexoIcons.Palette,
        tone = NexoIconTone.TOOL,
        expanded = expanded,
        onToggle = { expanded = !expanded },
        headerAction = {
            NexoCompactAction(
                text = "重置材质",
                icon = NexoIcons.RestartAlt,
                onClick = {
                    callbacks.update("已重置卡片材质参数") { current ->
                        current.copy(
                            performanceMode = AppearancePerformanceMode.BALANCED,
                            glassOpacityMultiplier = 1f,
                            glassBlurMultiplier = 1f,
                            glassBorderIntensity = 1f,
                            atmosphereIntensity = 1f,
                            shadowIntensity = 1f,
                            cornerRadiusScale = 1f,
                            glassRefractionEnabled = true,
                            surfaceShadowEnabled = true,
                        )
                    }
                },
            )
        },
    ) {
        OverlayDropdownPreference(
            title = "流畅度与渲染档位",
            items = performanceLabels,
            selectedIndex = appearance.performanceMode.ordinal,
            onSelectedIndexChange = { index ->
                performanceModes.getOrNull(index)?.let { mode ->
                    callbacks.update("渲染档位 → ${performanceLabels[index]}") { it.copy(performanceMode = mode) }
                }
            },
        )
        SliderPreference(
            title = "全局卡片圆角曲率",
            value = cornerDraft.coerceIn(55f, 150f),
            valueRange = 55f..150f,
            onValueChange = { v -> cornerDraft = v; callbacks.previewLive("卡片圆角 → ${v.roundToInt()}%") { it.copy(cornerRadiusScale = v / 100f) } },
            onValueChangeFinished = { callbacks.update("卡片圆角 → ${cornerDraft.roundToInt()}%") { it.copy(cornerRadiusScale = cornerDraft / 100f) } },
            valueText = "${cornerDraft.roundToInt()}%",
            showKeyPoints = true,
            keyPoints = listOf(75f, 100f, 125f),
        )
        SliderPreference(
            title = "卡片透度与浓度",
            value = opacityDraft.coerceIn(20f, 180f),
            valueRange = 20f..180f,
            onValueChange = { v -> opacityDraft = v; callbacks.previewLive("卡片透度 → ${v.roundToInt()}%") { it.copy(glassOpacityMultiplier = v / 100f) } },
            onValueChangeFinished = { callbacks.update("卡片透度 → ${opacityDraft.roundToInt()}%") { it.copy(glassOpacityMultiplier = opacityDraft / 100f) } },
            valueText = "${opacityDraft.roundToInt()}%",
            showKeyPoints = true,
            keyPoints = listOf(40f, 75f, 100f, 140f),
        )
        SliderPreference(
            title = "边缘高光切边强度",
            value = borderDraft.coerceIn(0f, 200f),
            valueRange = 0f..200f,
            onValueChange = { v -> borderDraft = v; callbacks.previewLive("高光切边 → ${v.roundToInt()}%") { it.copy(glassBorderIntensity = v / 100f) } },
            onValueChangeFinished = { callbacks.update("高光切边 → ${borderDraft.roundToInt()}%") { it.copy(glassBorderIntensity = borderDraft / 100f) } },
            valueText = "${borderDraft.roundToInt()}%",
            showKeyPoints = true,
            keyPoints = listOf(0f, 60f, 100f, 150f),
        )
        SliderPreference(
            title = "背景氛围流光强度",
            value = atmosphereDraft.coerceIn(0f, 180f),
            valueRange = 0f..180f,
            onValueChange = { v -> atmosphereDraft = v; callbacks.previewLive("氛围流光 → ${v.roundToInt()}%") { it.copy(atmosphereIntensity = v / 100f) } },
            onValueChangeFinished = { callbacks.update("氛围流光 → ${atmosphereDraft.roundToInt()}%") { it.copy(atmosphereIntensity = atmosphereDraft / 100f) } },
            valueText = "${atmosphereDraft.roundToInt()}%",
        )
        SwitchPreference(
            title = "卡片立体投影",
            checked = appearance.surfaceShadowEnabled && appearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH,
            enabled = appearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH,
            onCheckedChange = { enabled -> callbacks.update("卡片投影 → ${if (enabled) "开启" else "关闭"}") { it.copy(surfaceShadowEnabled = enabled) } },
        )
        AnimatedVisibility(visible = appearance.surfaceShadowEnabled && appearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH) {
            SliderPreference(
                title = "卡片投影深浅扩散度",
                value = shadowDraft.coerceIn(0f, 180f),
                valueRange = 0f..180f,
                onValueChange = { v -> shadowDraft = v; callbacks.previewLive("投影扩散 → ${v.roundToInt()}%") { it.copy(shadowIntensity = v / 100f) } },
                onValueChangeFinished = { callbacks.update("投影扩散 → ${shadowDraft.roundToInt()}%") { it.copy(shadowIntensity = shadowDraft / 100f) } },
                valueText = "${shadowDraft.roundToInt()}%",
            )
        }
        SwitchPreference(
            title = stringResource(R.string.appearance_blur),
            checked = appearance.blurEnabled && blurSupported,
            enabled = blurSupported,
            onCheckedChange = { enabled -> callbacks.update("实时模糊 → ${if (enabled) "开启" else "关闭"}") { it.copy(blurEnabled = enabled) } },
        )
        AnimatedVisibility(visible = appearance.blurEnabled && blurSupported && appearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH) {
            Column {
                OverlayDropdownPreference(
                    title = stringResource(R.string.appearance_blur_style),
                    items = blurStyleLabels,
                    selectedIndex = appearance.topBarBlurStyle.ordinal,
                    onSelectedIndexChange = { index ->
                        blurStyles.getOrNull(index)?.let { style ->
                            callbacks.update("顶栏模糊 → ${blurStyleLabels[index]}") { it.copy(topBarBlurStyle = style) }
                        }
                    },
                )
                SliderPreference(
                    title = stringResource(R.string.appearance_glass_softness),
                    value = blurDraft.coerceIn(0f, 220f),
                    valueRange = 0f..220f,
                    onValueChange = { v -> blurDraft = v; callbacks.previewLive("磨砂半径 → ${v.roundToInt()}%") { it.copy(glassBlurMultiplier = v / 100f) } },
                    onValueChangeFinished = { callbacks.update("磨砂半径 → ${blurDraft.roundToInt()}%") { it.copy(glassBlurMultiplier = blurDraft / 100f) } },
                    valueText = "${blurDraft.roundToInt()}%",
                )
                SwitchPreference(
                    title = stringResource(R.string.appearance_glass_refraction),
                    checked = appearance.glassRefractionEnabled,
                    onCheckedChange = { enabled -> callbacks.update("曲面折射 → ${if (enabled) "开启" else "关闭"}") { it.copy(glassRefractionEnabled = enabled) } },
                )
            }
        }
    }
}
