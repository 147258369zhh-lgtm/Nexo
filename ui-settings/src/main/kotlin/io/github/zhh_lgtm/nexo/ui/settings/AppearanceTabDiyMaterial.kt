package io.github.zhh_lgtm.nexo.ui.settings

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
import io.github.zhh_lgtm.nexo.application.api.AppearancePerformanceMode
import io.github.zhh_lgtm.nexo.application.api.AppearanceSettings
import io.github.zhh_lgtm.nexo.application.api.AppearanceTopBarBlurStyle
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported

@Composable
fun DiyMaterialOpticsSection(
    appearance: AppearanceSettings,
    previewLive: (String, (AppearanceSettings) -> AppearanceSettings) -> Unit,
    update: (String, (AppearanceSettings) -> AppearanceSettings) -> Unit,
    labels: MaterialLabels,
    slots: MaterialSlots,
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
        labels.gaussian,
        labels.progressive,
    )

    slots.Section(
        title = "玻璃材质、圆角、切边与投影",
        badge = "透度 ${opacityDraft.roundToInt()}% · 圆角 ${cornerDraft.roundToInt()}% · 切边 ${borderDraft.roundToInt()}%",
        expanded = expanded,
        onToggle = { expanded = !expanded },
        headerAction = {
            slots.Action(
                text = "重置材质",
                onClick = {
                    update("已重置卡片材质参数") { current ->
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
        slots.Dropdown(
            title = "流畅度与渲染档位",
            items = performanceLabels,
            selectedIndex = appearance.performanceMode.ordinal,
            onSelectedIndexChange = { index ->
                performanceModes.getOrNull(index)?.let { mode ->
                    update("渲染档位 → ${performanceLabels[index]}") { it.copy(performanceMode = mode) }
                }
            },
        )
        slots.Slider(
            title = "全局卡片圆角曲率",
            value = cornerDraft.coerceIn(55f, 150f),
            valueRange = 55f..150f,
            onValueChange = { v -> cornerDraft = v; previewLive("卡片圆角 → ${v.roundToInt()}%") { it.copy(cornerRadiusScale = v / 100f) } },
            onValueChangeFinished = { update("卡片圆角 → ${cornerDraft.roundToInt()}%") { it.copy(cornerRadiusScale = cornerDraft / 100f) } },
            valueText = "${cornerDraft.roundToInt()}%",
            showKeyPoints = true,
            keyPoints = listOf(75f, 100f, 125f),
        )
        slots.Slider(
            title = "卡片透度与浓度",
            value = opacityDraft.coerceIn(20f, 180f),
            valueRange = 20f..180f,
            onValueChange = { v -> opacityDraft = v; previewLive("卡片透度 → ${v.roundToInt()}%") { it.copy(glassOpacityMultiplier = v / 100f) } },
            onValueChangeFinished = { update("卡片透度 → ${opacityDraft.roundToInt()}%") { it.copy(glassOpacityMultiplier = opacityDraft / 100f) } },
            valueText = "${opacityDraft.roundToInt()}%",
            showKeyPoints = true,
            keyPoints = listOf(40f, 75f, 100f, 140f),
        )
        slots.Slider(
            title = "边缘高光切边强度",
            value = borderDraft.coerceIn(0f, 200f),
            valueRange = 0f..200f,
            onValueChange = { v -> borderDraft = v; previewLive("高光切边 → ${v.roundToInt()}%") { it.copy(glassBorderIntensity = v / 100f) } },
            onValueChangeFinished = { update("高光切边 → ${borderDraft.roundToInt()}%") { it.copy(glassBorderIntensity = borderDraft / 100f) } },
            valueText = "${borderDraft.roundToInt()}%",
            showKeyPoints = true,
            keyPoints = listOf(0f, 60f, 100f, 150f),
        )
        slots.Slider(
            title = "背景氛围流光强度",
            value = atmosphereDraft.coerceIn(0f, 180f),
            valueRange = 0f..180f,
            onValueChange = { v -> atmosphereDraft = v; previewLive("氛围流光 → ${v.roundToInt()}%") { it.copy(atmosphereIntensity = v / 100f) } },
            onValueChangeFinished = { update("氛围流光 → ${atmosphereDraft.roundToInt()}%") { it.copy(atmosphereIntensity = atmosphereDraft / 100f) } },
            valueText = "${atmosphereDraft.roundToInt()}%",
        )
        slots.Switch(
            title = "卡片立体投影",
            checked = appearance.surfaceShadowEnabled && appearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH,
            enabled = appearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH,
            onCheckedChange = { enabled -> update("卡片投影 → ${if (enabled) "开启" else "关闭"}") { it.copy(surfaceShadowEnabled = enabled) } },
        )
        AnimatedVisibility(visible = appearance.surfaceShadowEnabled && appearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH) {
            slots.Slider(
                title = "卡片投影深浅扩散度",
                value = shadowDraft.coerceIn(0f, 180f),
                valueRange = 0f..180f,
                onValueChange = { v -> shadowDraft = v; previewLive("投影扩散 → ${v.roundToInt()}%") { it.copy(shadowIntensity = v / 100f) } },
                onValueChangeFinished = { update("投影扩散 → ${shadowDraft.roundToInt()}%") { it.copy(shadowIntensity = shadowDraft / 100f) } },
                valueText = "${shadowDraft.roundToInt()}%",
            )
        }
        slots.Switch(
            title = labels.blur,
            checked = appearance.blurEnabled && blurSupported,
            enabled = blurSupported,
            onCheckedChange = { enabled -> update("实时模糊 → ${if (enabled) "开启" else "关闭"}") { it.copy(blurEnabled = enabled) } },
        )
        AnimatedVisibility(visible = appearance.blurEnabled && blurSupported && appearance.performanceMode != AppearancePerformanceMode.ULTRA_SMOOTH) {
            Column {
                slots.Dropdown(
                    title = labels.blurStyle,
                    items = blurStyleLabels,
                    selectedIndex = appearance.topBarBlurStyle.ordinal,
                    onSelectedIndexChange = { index ->
                        blurStyles.getOrNull(index)?.let { style ->
                            update("顶栏模糊 → ${blurStyleLabels[index]}") { it.copy(topBarBlurStyle = style) }
                        }
                    },
                )
                slots.Slider(
                    title = labels.glassSoftness,
                    value = blurDraft.coerceIn(0f, 220f),
                    valueRange = 0f..220f,
                    onValueChange = { v -> blurDraft = v; previewLive("磨砂半径 → ${v.roundToInt()}%") { it.copy(glassBlurMultiplier = v / 100f) } },
                    onValueChangeFinished = { update("磨砂半径 → ${blurDraft.roundToInt()}%") { it.copy(glassBlurMultiplier = blurDraft / 100f) } },
                    valueText = "${blurDraft.roundToInt()}%",
                )
                slots.Switch(
                    title = labels.glassRefraction,
                    checked = appearance.glassRefractionEnabled,
                    onCheckedChange = { enabled -> update("曲面折射 → ${if (enabled) "开启" else "关闭"}") { it.copy(glassRefractionEnabled = enabled) } },
                )
            }
        }
    }
}
