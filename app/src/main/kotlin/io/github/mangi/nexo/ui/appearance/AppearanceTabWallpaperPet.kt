package io.github.mangi.nexo.ui.appearance

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.repository.ChatWallpaperStorage
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSliderPreference as SliderPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class ShaderPresetMeta(
    val id: String,
    val title: String,
    val subtitle: String,
    val colors: List<Color>,
)

private val ShaderPresets = listOf(
    ShaderPresetMeta("LIQUID_AURORA", "雾霭极光", "低饱和柔光", listOf(Color(0xFF476C9B), Color(0xFF6B6E9C), Color(0xFF4D8B93))),
    ShaderPresetMeta("PEARL_GLASS", "珍珠云母", "典雅柔白", listOf(Color(0xFFE7ECF5), Color(0xFFF3EBF0), Color(0xFFE3F0ED))),
    ShaderPresetMeta("STARDUST_DRIFT", "静谧深空", "曜石微光", listOf(Color(0xFF141B29), Color(0xFF282E4A), Color(0xFF234B6B))),
    ShaderPresetMeta("SOFT_RIPPLE", "清漪微澜", "低耗水纹", listOf(Color(0xFF3E7B7D), Color(0xFF4C6A92), Color(0xFF5D628B))),
)

internal fun LazyListScope.appearanceTabWallpaperPetItems(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    item(key = "wallpaper_section") {
        WallpaperStudioSection(appearance = appearance, callbacks = callbacks)
    }
    item(key = "clock_overlay_section") {
        ClockOverlaySection(appearance = appearance, callbacks = callbacks)
    }
    item(key = "pet_mascot_section") {
        PetMascotControlSection(appearance = appearance, callbacks = callbacks)
    }
}

@Composable
private fun WallpaperStudioSection(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MiuixTheme.colorScheme
    var importing by remember { mutableStateOf(false) }

    var blurDraft by remember { mutableFloatStateOf(appearance.wallpaperBlurDp) }
    var scrimDraft by remember { mutableFloatStateOf(appearance.wallpaperScrimAlpha * 100f) }
    LaunchedEffect(appearance.wallpaperBlurDp, appearance.wallpaperScrimAlpha) {
        blurDraft = appearance.wallpaperBlurDp
        scrimDraft = appearance.wallpaperScrimAlpha * 100f
    }

    val expectedPickKind = remember(appearance.wallpaperKind) {
        if (appearance.wallpaperKind == "ANIMATED") "ANIMATED" else "IMAGE"
    }
    val pickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        importing = true
        scope.launch {
            val result = ChatWallpaperStorage.importFromUri(context, uri, expectedKind = expectedPickKind)
            importing = false
            result.onSuccess { imported ->
                val kindLabel = if (imported.kind == "ANIMATED") "动态图壁纸" else "静态图片壁纸"
                callbacks.update("已导入$kindLabel") { current ->
                    current.copy(wallpaperKind = imported.kind, wallpaperUri = imported.uri)
                }
            }.onFailure { err ->
                Toast.makeText(context, err.message ?: "壁纸导入失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val modes = remember {
        listOf(
            "NONE" to "关闭",
            "IMAGE" to "静态图片",
            "ANIMATED" to "动态图 WebP·GIF",
            "SHADER" to "实时动态 Shader",
        )
    }

    NexoSettingsSectionTitle("聊天背景与动态壁纸")
    NexoSettingsGroup {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                modes.forEach { (id, label) ->
                    NexoChoiceChip(
                        text = label,
                        selected = appearance.wallpaperKind == id,
                        onClick = {
                            callbacks.update("壁纸模式 → $label") { current ->
                                if (id == "IMAGE" && current.wallpaperUri.isBlank()) {
                                    current.copy(
                                        wallpaperKind = id,
                                        wallpaperUri = io.github.mangi.nexo.ui.components.GalleryWallpaperPresets.first().uri,
                                        wallpaperScrimAlpha = 0.08f,
                                    )
                                } else {
                                    current.copy(wallpaperKind = id)
                                }
                            }
                        },
                    )
                }
            }

            if (appearance.wallpaperKind == "IMAGE") {
                val darkStage = colors.surface.luminance() < 0.42f
                Text(
                    text = "精选典雅静物壁纸（低饱和耐看 · 玻璃折射更清透）",
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    io.github.mangi.nexo.ui.components.GalleryWallpaperPresets.chunked(2).forEach { rowPresets ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowPresets.forEach { preset ->
                                val selected = appearance.wallpaperUri == preset.uri
                                val swatchColors = if (darkStage) preset.darkBase else preset.lightBase
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(62.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Brush.linearGradient(swatchColors))
                                        .border(
                                            width = if (selected) 2.dp else 0.75.dp,
                                            color = if (selected) colors.primary else colors.outline.copy(alpha = 0.28f),
                                            shape = RoundedCornerShape(14.dp),
                                        )
                                        .clickable {
                                            callbacks.update("静态壁纸 → ${preset.title}") { current ->
                                                current.copy(
                                                    wallpaperKind = "IMAGE",
                                                    wallpaperUri = preset.uri,
                                                    wallpaperScrimAlpha = current.wallpaperScrimAlpha.coerceAtMost(0.18f),
                                                )
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    contentAlignment = Alignment.BottomStart,
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        Text(
                                            text = preset.title,
                                            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (darkStage) Color(0xFFF1F5F9) else Color(0xFF1E293B),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = preset.subtitle,
                                            style = MiuixTheme.textStyles.footnote2,
                                            color = if (darkStage) Color(0xFFCBD5E1).copy(alpha = 0.78f) else Color(0xFF475569),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (appearance.wallpaperKind == "IMAGE" || appearance.wallpaperKind == "ANIMATED") {
                val activePreset = io.github.mangi.nexo.ui.components.findGalleryWallpaperPreset(appearance.wallpaperUri)
                val hasFile = ChatWallpaperStorage.resolveLocalFile(appearance.wallpaperUri) != null
                val fileLabel = when {
                    activePreset != null -> "内置典雅壁纸 · ${activePreset.title}"
                    hasFile -> appearance.wallpaperUri.substringAfterLast('/')
                    else -> "尚未选择本地${if (appearance.wallpaperKind == "ANIMATED") " GIF / WebP 动图" else "静态图片"}"
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NexoIconTile(NexoIcons.Image, tone = NexoIconTone.DATA)
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = if (appearance.wallpaperKind == "ANIMATED") "动态图壁纸 (WebP · GIF)" else "静态图片壁纸",
                            style = MiuixTheme.textStyles.main.copy(fontWeight = FontWeight.Medium),
                            color = colors.onSurface,
                        )
                        Text(
                            text = fileLabel,
                            style = MiuixTheme.textStyles.footnote1,
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    NexoCompactAction(
                        text = if (importing) "导入中" else "选择图片",
                        enabled = !importing,
                        onClick = {
                            val mimeTypes = if (appearance.wallpaperKind == "ANIMATED") {
                                arrayOf("image/gif", "image/webp")
                            } else {
                                arrayOf("image/jpeg", "image/png", "image/webp", "image/gif")
                            }
                            pickerLauncher.launch(mimeTypes)
                        },
                    )
                    if (hasFile || appearance.wallpaperUri.isNotBlank()) {
                        NexoCompactAction(
                            text = "清除",
                            icon = NexoIcons.DeleteOutline,
                            onClick = {
                                scope.launch { ChatWallpaperStorage.clearStoredWallpapers(context) }
                                callbacks.update("已清除聊天壁纸") { current ->
                                    current.copy(wallpaperKind = "NONE", wallpaperUri = "")
                                }
                            },
                        )
                    }
                }
            }

            if (appearance.wallpaperKind == "SHADER") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ShaderPresets.chunked(2).forEach { rowPresets ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowPresets.forEach { preset ->
                                val selected = appearance.wallpaperShaderPreset == preset.id
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(64.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Brush.linearGradient(preset.colors))
                                        .border(
                                            width = if (selected) 2.dp else 0.75.dp,
                                            color = if (selected) colors.primary else Color.White.copy(alpha = 0.35f),
                                            shape = RoundedCornerShape(14.dp),
                                        )
                                        .clickable {
                                            callbacks.update("动态 Shader → ${preset.title}") { current ->
                                                current.copy(wallpaperKind = "SHADER", wallpaperShaderPreset = preset.id)
                                            }
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    contentAlignment = Alignment.BottomStart,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(Color.Black.copy(alpha = 0.42f))
                                            .padding(horizontal = 7.dp, vertical = 3.dp),
                                    ) {
                                        Text(
                                            text = "${preset.title} · ${preset.subtitle}",
                                            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                                            color = Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = appearance.wallpaperKind != "NONE",
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
        ) {
            Column {
                SliderPreference(
                    title = "壁纸高斯模糊",
                    value = blurDraft.coerceIn(0f, 24f),
                    valueRange = 0f..24f,
                    onValueChange = { value ->
                        blurDraft = value
                        callbacks.previewLive("壁纸模糊 → ${value.roundToInt()}dp") { it.copy(wallpaperBlurDp = value) }
                    },
                    onValueChangeFinished = {
                        callbacks.update("壁纸模糊 → ${blurDraft.roundToInt()}dp") { it.copy(wallpaperBlurDp = blurDraft) }
                    },
                    valueText = "${blurDraft.roundToInt()} dp",
                    showKeyPoints = true,
                    keyPoints = listOf(0f, 8f, 16f, 24f),
                )
                SliderPreference(
                    title = "壁纸护眼遮罩浓度",
                    value = scrimDraft.coerceIn(0f, 75f),
                    valueRange = 0f..75f,
                    onValueChange = { value ->
                        scrimDraft = value
                        callbacks.previewLive("壁纸遮罩 → ${value.roundToInt()}%") { it.copy(wallpaperScrimAlpha = value / 100f) }
                    },
                    onValueChangeFinished = {
                        callbacks.update("壁纸遮罩 → ${scrimDraft.roundToInt()}%") { it.copy(wallpaperScrimAlpha = scrimDraft / 100f) }
                    },
                    valueText = "${scrimDraft.roundToInt()}%",
                    showKeyPoints = true,
                    keyPoints = listOf(0f, 22f, 45f, 70f),
                )
            }
        }
    }
}

@Composable
private fun ClockOverlaySection(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    var opacityDraft by remember { mutableFloatStateOf(appearance.wallpaperClockOpacity * 100f) }
    var scaleDraft by remember { mutableFloatStateOf(appearance.wallpaperClockScale * 100f) }
    LaunchedEffect(appearance.wallpaperClockOpacity, appearance.wallpaperClockScale) {
        opacityDraft = appearance.wallpaperClockOpacity * 100f
        scaleDraft = appearance.wallpaperClockScale * 100f
    }

    val clockStyles = remember {
        listOf("DIGITAL_MINIMAL" to "极简数字", "FLIP_CARD" to "翻页卡片", "ANALOG_MINIMAL" to "极简表盘")
    }
    val clockPositions = remember {
        listOf("EMPTY_CENTER" to "空会话居中", "TOP_CENTER" to "顶部居中", "TOP_RIGHT" to "右上角")
    }

    NexoSettingsSectionTitle("极简时钟浮层")
    NexoSettingsGroup {
        SwitchPreference(
            title = "启用背景极简时钟",
            summary = "在聊天背景层叠加低干扰数字/翻页/表盘时钟",
            checked = appearance.wallpaperClockEnabled,
            startAction = { NexoIconTile(NexoIcons.Schedule, tone = NexoIconTone.MODEL) },
            onCheckedChange = { enabled ->
                callbacks.update("背景时钟 → ${if (enabled) "开启" else "关闭"}") {
                    it.copy(wallpaperClockEnabled = enabled)
                }
            },
        )
        AnimatedVisibility(
            visible = appearance.wallpaperClockEnabled,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
        ) {
            Column {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "时钟样式",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        clockStyles.forEach { (id, label) ->
                            NexoChoiceChip(
                                text = label,
                                selected = appearance.wallpaperClockStyle == id,
                                onClick = {
                                    callbacks.update("时钟样式 → $label") { it.copy(wallpaperClockStyle = id) }
                                },
                            )
                        }
                    }
                    Text(
                        text = "显示位置",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        clockPositions.forEach { (id, label) ->
                            NexoChoiceChip(
                                text = label,
                                selected = appearance.wallpaperClockPosition == id,
                                onClick = {
                                    callbacks.update("时钟位置 → $label") { it.copy(wallpaperClockPosition = id) }
                                },
                            )
                        }
                    }
                }
                SliderPreference(
                    title = "时钟不透明度",
                    value = opacityDraft.coerceIn(25f, 100f),
                    valueRange = 25f..100f,
                    onValueChange = { value ->
                        opacityDraft = value
                        callbacks.previewLive("时钟不透明度 → ${value.roundToInt()}%") { it.copy(wallpaperClockOpacity = value / 100f) }
                    },
                    onValueChangeFinished = {
                        callbacks.update("时钟不透明度 → ${opacityDraft.roundToInt()}%") { it.copy(wallpaperClockOpacity = opacityDraft / 100f) }
                    },
                    valueText = "${opacityDraft.roundToInt()}%",
                    showKeyPoints = true,
                    keyPoints = listOf(35f, 65f, 85f, 100f),
                )
                SliderPreference(
                    title = "时钟缩放尺寸",
                    value = scaleDraft.coerceIn(75f, 135f),
                    valueRange = 75f..135f,
                    onValueChange = { value ->
                        scaleDraft = value
                        callbacks.previewLive("时钟缩放 → ${value.roundToInt()}%") { it.copy(wallpaperClockScale = value / 100f) }
                    },
                    onValueChangeFinished = {
                        callbacks.update("时钟缩放 → ${scaleDraft.roundToInt()}%") { it.copy(wallpaperClockScale = scaleDraft / 100f) }
                    },
                    valueText = "${scaleDraft.roundToInt()}%",
                    showKeyPoints = true,
                    keyPoints = listOf(80f, 100f, 120f),
                )
            }
        }
    }
}

@Composable
private fun PetMascotControlSection(
    appearance: AppearanceSettings,
    callbacks: AppearanceStudioCallbacks,
) {
    NexoSettingsSectionTitle("小宠物（Nexo 伙伴）控制区")
    NexoSettingsGroup {
        SwitchPreference(
            title = "启用 Nexo 小宠物伙伴",
            summary = "在任务执行与互动节点展示生动状态伙伴",
            checked = appearance.petMascotEnabled,
            startAction = { NexoIconTile(NexoIcons.Pets, tone = NexoIconTone.AUTOMATION) },
            onCheckedChange = { enabled ->
                callbacks.update("小宠物总开关 → ${if (enabled) "开启" else "关闭"}") {
                    it.copy(petMascotEnabled = enabled)
                }
            },
        )
        AnimatedVisibility(
            visible = appearance.petMascotEnabled,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
        ) {
            Column {
                SwitchPreference(
                    title = "悬浮状态胶囊",
                    checked = appearance.petInCapsule,
                    startAction = { NexoIconTile(NexoIcons.SmartToy, tone = NexoIconTone.MODEL) },
                    onCheckedChange = { enabled ->
                        callbacks.update("悬浮状态胶囊伙伴 → ${if (enabled) "开启" else "关闭"}") {
                            it.copy(petInCapsule = enabled)
                        }
                    },
                )
                SwitchPreference(
                    title = "虚拟屏浮层",
                    checked = appearance.petInVirtualDisplay,
                    startAction = { NexoIconTile(NexoIcons.PictureInPictureAlt, tone = NexoIconTone.TOOL) },
                    onCheckedChange = { enabled ->
                        callbacks.update("虚拟屏浮层伙伴 → ${if (enabled) "开启" else "关闭"}") {
                            it.copy(petInVirtualDisplay = enabled)
                        }
                    },
                )
                SwitchPreference(
                    title = "系统通知栏进度",
                    checked = appearance.petInNotifications,
                    startAction = { NexoIconTile(NexoIcons.NotificationsActive, tone = NexoIconTone.MEMORY) },
                    onCheckedChange = { enabled ->
                        callbacks.update("通知栏进度伙伴 → ${if (enabled) "开启" else "关闭"}") {
                            it.copy(petInNotifications = enabled)
                        }
                    },
                )
                SwitchPreference(
                    title = "审批与追问弹窗",
                    checked = appearance.petInDialogs,
                    startAction = { NexoIconTile(NexoIcons.QuestionAnswer, tone = NexoIconTone.DATA) },
                    onCheckedChange = { enabled ->
                        callbacks.update("审批与追问弹窗伙伴 → ${if (enabled) "开启" else "关闭"}") {
                            it.copy(petInDialogs = enabled)
                        }
                    },
                )
            }
        }
    }
}
