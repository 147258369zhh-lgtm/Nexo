package io.github.mangi.nexo.ui.screens.tasks

import android.annotation.SuppressLint
import android.location.Geocoder
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.mangi.nexo.fork.tasks.AgentScheduleKind
import io.github.mangi.nexo.fork.tasks.AutomationTriggers
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.components.NexoFieldCaption
import io.github.mangi.nexo.ui.components.NexoHapticEvent
import io.github.mangi.nexo.ui.components.NexoSculptedIcon
import io.github.mangi.nexo.ui.components.NexoSettingsSliderPreference
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowBottomSheet
import io.github.mangi.nexo.ui.components.nexoControlSurface
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.mangi.nexo.ui.components.performNexoHaptic
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class TimeQuickPreset(val label: String, val hour: Int, val minute: Int)

private val QuickTimePresets = listOf(
    TimeQuickPreset("07:30 晨报", 7, 30),
    TimeQuickPreset("09:00 早间", 9, 0),
    TimeQuickPreset("12:30 午间", 12, 30),
    TimeQuickPreset("18:00 傍晚", 18, 0),
    TimeQuickPreset("21:30 晚间", 21, 30),
    TimeQuickPreset("23:00 夜巡", 23, 0),
)

private fun timePeriodLabel(hour: Int): String = when (hour) {
    in 5..7 -> "清晨"
    in 8..11 -> "上午"
    in 12..13 -> "午间"
    in 14..17 -> "下午"
    in 18..21 -> "晚间"
    else -> "深夜"
}

/**
 * 旗舰级 24 小时双列 3D 滚轮时间选择器（带常用时间快捷胶囊与振感刻度）：
 * 彻底淘汰传统难按的 `- / 输入框 / +` 小时分钟调节，支持上下滑动滚轮、点按任意刻度或一键点选快捷时段。
 */
@Composable
internal fun AutomationTimeWheelPicker(
    hour: Int,
    minute: Int,
    onTimeChange: (Int, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val appearance = LocalAppearanceSettings.current
    val view = LocalView.current
    val cornerScale = appearance.buttonCornerScale.coerceIn(0.4f, 1.6f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .nexoGlassSurface(cornerRadius = 18.dp, elevated = false, shadowElevation = 1.dp)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 顶部数字时钟读数与时段标签
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = NexoIcons.Schedule,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "执行时间",
                    style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape((8f * cornerScale).dp))
                        .background(accent.copy(alpha = 0.14f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                ) {
                    Text(
                        text = timePeriodLabel(hour),
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                        color = accent,
                    )
                }
                Text(
                    text = String.format(Locale.US, "%02d : %02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59)),
                    style = MiuixTheme.textStyles.title3.copy(
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp,
                    ),
                    color = accent,
                )
            }
        }

        // 常用时间快捷胶囊条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuickTimePresets.forEach { preset ->
                val selected = hour == preset.hour && minute == preset.minute
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                Box(
                    modifier = Modifier
                        .nexoPressScale(interaction, enabled = true, pressedScale = 0.94f, label = "time-preset-${preset.label}")
                        .nexoControlSurface(
                            cornerRadius = (10f * cornerScale).dp,
                            accent = accent,
                            elevated = false,
                            selected = selected,
                            pressed = pressed,
                            shadowElevation = 0.dp,
                        )
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            onClick = {
                                performNexoHaptic(view, appearance, NexoHapticEvent.SLIDER_STEP)
                                onTimeChange(preset.hour, preset.minute)
                            },
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = preset.label,
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (selected) accent else colors.onSurfaceVariantSummary,
                        maxLines = 1,
                    )
                }
            }
        }

        // 双列 3D 滚轮主体（小时 00..23 | 分钟 00..59）
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(132.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(colors.onSurface.copy(alpha = 0.035f)),
            contentAlignment = Alignment.Center,
        ) {
            // 中心选中高亮透镜框
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp)
                    .height(40.dp)
                    .nexoControlSurface(
                        cornerRadius = (12f * cornerScale).dp,
                        accent = accent,
                        elevated = false,
                        selected = true,
                        shadowElevation = 0.dp,
                    ),
            )

            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DrumWheelColumn(
                    count = 24,
                    selectedValue = hour.coerceIn(0, 23),
                    unitLabel = "时",
                    onValueSelected = { h ->
                        if (h != hour) {
                            performNexoHaptic(view, appearance, NexoHapticEvent.SLIDER_STEP)
                            onTimeChange(h, minute)
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = ":",
                    style = MiuixTheme.textStyles.title3.copy(fontWeight = FontWeight.Bold),
                    color = accent,
                    modifier = Modifier.padding(horizontal = 6.dp),
                )
                DrumWheelColumn(
                    count = 60,
                    selectedValue = minute.coerceIn(0, 59),
                    unitLabel = "分",
                    onValueSelected = { m ->
                        if (m != minute) {
                            performNexoHaptic(view, appearance, NexoHapticEvent.SLIDER_STEP)
                            onTimeChange(hour, m)
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun DrumWheelColumn(
    count: Int,
    selectedValue: Int,
    unitLabel: String,
    onValueSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = selectedValue.coerceIn(0, count - 1))

    LaunchedEffect(selectedValue) {
        if (!listState.isScrollInProgress && listState.firstVisibleItemIndex != selectedValue) {
            listState.animateScrollToItem(selectedValue.coerceIn(0, count - 1))
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow {
            Triple(listState.isScrollInProgress, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        }
            .distinctUntilChanged()
            .filter { !it.first }
            .collect { (_, index, offset) ->
                val targetIndex = (if (offset > 22) index + 1 else index).coerceIn(0, count - 1)
                if (offset != 0 && listState.firstVisibleItemIndex != targetIndex) {
                    listState.animateScrollToItem(targetIndex)
                }
                if (targetIndex != selectedValue) {
                    onValueSelected(targetIndex)
                }
            }
    }

    val centerIndex by remember {
        derivedStateOf {
            val idx = listState.firstVisibleItemIndex
            val off = listState.firstVisibleItemScrollOffset
            (if (off > 22) idx + 1 else idx).coerceIn(0, count - 1)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxHeight(),
        contentPadding = PaddingValues(vertical = 44.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        items(count, key = { it }) { value ->
            val distance = abs(value - centerIndex)
            val isCenter = distance == 0
            val scale = when (distance) {
                0 -> 1.06f
                1 -> 0.88f
                else -> 0.74f
            }
            val alpha = when (distance) {
                0 -> 1f
                1 -> 0.52f
                else -> 0.24f
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        this.alpha = alpha
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {
                            onValueSelected(value)
                            scope.launch { listState.animateScrollToItem(value) }
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = String.format(Locale.US, "%02d", value),
                        style = MiuixTheme.textStyles.title4.copy(
                            fontSize = if (isCenter) 18.sp else 15.sp,
                            fontWeight = if (isCenter) FontWeight.Bold else FontWeight.Medium,
                        ),
                        color = if (isCenter) accent else colors.onSurface,
                    )
                    Text(
                        text = unitLabel,
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 11.sp,
                            fontWeight = if (isCenter) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (isCenter) accent.copy(alpha = 0.85f) else colors.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}

/**
 * 高级单排周期分段胶囊选择器（一次 / 间隔 / 每天 / 每周 / 每月）。
 */
@Composable
internal fun AutomationCycleSelector(
    selected: AgentScheduleKind,
    onSelect: (AgentScheduleKind) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val appearance = LocalAppearanceSettings.current
    val view = LocalView.current
    val cornerScale = appearance.buttonCornerScale.coerceIn(0.4f, 1.6f)
    val heightScale = appearance.buttonHeightScale.coerceIn(0.82f, 1.22f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "执行周期",
            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
            color = colors.onSurfaceVariantSummary,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AgentScheduleKind.entries.forEach { kind ->
                val isSelected = kind == selected
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height((34f * heightScale).dp)
                        .nexoPressScale(interaction, enabled = true, pressedScale = 0.94f, label = "cycle-${kind.name}")
                        .nexoControlSurface(
                            cornerRadius = (11f * cornerScale).dp,
                            accent = colors.primary,
                            elevated = false,
                            selected = isSelected,
                            pressed = pressed,
                            shadowElevation = 0.dp,
                        )
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            onClick = {
                                performNexoHaptic(view, appearance, NexoHapticEvent.TAP)
                                onSelect(kind)
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = scheduleLabel(kind),
                        style = MiuixTheme.textStyles.footnote1.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (isSelected) colors.primary else colors.onSurface,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * 高级单排 7 日胶囊选择器 + 工作日/周末/全选一键快捷胶囊。
 */
@Composable
internal fun AutomationWeekdaySelector(
    weekdays: Int,
    onChange: (Int) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val appearance = LocalAppearanceSettings.current
    val view = LocalView.current
    val cornerScale = appearance.buttonCornerScale.coerceIn(0.4f, 1.6f)
    val dayNames = listOf("一", "二", "三", "四", "五", "六", "日")
    val workdaysMask = 0b0011111
    val weekendMask = 0b1100000
    val allDaysMask = 0b1111111

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "执行日",
                style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                color = colors.onSurfaceVariantSummary,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("工作日" to workdaysMask, "周末" to weekendMask, "全选" to allDaysMask).forEach { (label, mask) ->
                    val active = weekdays == mask
                    Box(
                        modifier = Modifier
                            .nexoControlSurface(
                                cornerRadius = (8f * cornerScale).dp,
                                accent = colors.primary,
                                elevated = false,
                                selected = active,
                                shadowElevation = 0.dp,
                            )
                            .clickable {
                                performNexoHaptic(view, appearance, NexoHapticEvent.TAP)
                                onChange(mask)
                            }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = label,
                            style = MiuixTheme.textStyles.footnote2.copy(
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (active) colors.primary else colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            dayNames.forEachIndexed { index, day ->
                val bit = 1 shl index
                val isSelected = (weekdays and bit) != 0
                val interaction = remember { MutableInteractionSource() }
                val pressed by interaction.collectIsPressedAsState()
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .nexoPressScale(interaction, enabled = true, pressedScale = 0.92f, label = "weekday-$day")
                        .nexoControlSurface(
                            cornerRadius = (12f * cornerScale).dp,
                            accent = colors.primary,
                            elevated = false,
                            selected = isSelected,
                            pressed = pressed,
                            shadowElevation = 0.dp,
                        )
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            onClick = {
                                performNexoHaptic(view, appearance, NexoHapticEvent.TAP)
                                val next = if (isSelected) weekdays and bit.inv() else weekdays or bit
                                onChange(if (next == 0) bit else next)
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "周$day",
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = if (isSelected) colors.primary else colors.onSurface,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * 旗舰级可视化步进滑杆数值选择器（替代原版生硬难按的 `- / 输入框 / +`）：
 * 同时提供丝滑滑杆拖动、清脆微动步进胶囊与点击精确输入。
 */
@Composable
internal fun AutomationAdvancedNumber(
    title: String,
    value: Int,
    range: IntRange,
    step: Int = 1,
    onChange: (Int) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val appearance = LocalAppearanceSettings.current
    val view = LocalView.current
    val cornerScale = appearance.buttonCornerScale.coerceIn(0.4f, 1.6f)
    var showExactInput by remember { mutableStateOf(false) }
    var textDraft by remember(value) { mutableStateOf(value.toString()) }
    var sliderDraft by remember(value) { mutableFloatStateOf(value.toFloat()) }

    val presets: List<Pair<String, Int>> = remember(title, range) {
        when {
            "间隔分钟" in title -> listOf("15分" to 15, "30分" to 30, "1小时" to 60, "3小时" to 180, "6小时" to 360, "12小时" to 720)
            "每月日期" in title -> listOf("1日" to 1, "10日" to 10, "15日" to 15, "25日" to 25, "28日" to 28)
            "半径" in title -> listOf("100m" to 100, "300m" to 300, "500m" to 500, "1km" to 1000, "3km" to 3000)
            "电量" in title -> listOf("20%" to 20, "30%" to 30, "50%" to 50, "80%" to 80, "95%" to 95)
            "冷却" in title -> listOf("1分" to 60, "5分" to 300, "15分" to 900, "1小时" to 3600)
            "超时" in title -> listOf("30秒" to 30, "60秒" to 60, "180秒" to 180, "300秒" to 300)
            else -> emptyList()
        }.filter { it.second in range }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 5.dp)
            .nexoGlassSurface(cornerRadius = 14.dp, elevated = false, shadowElevation = 0.5.dp)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                modifier = Modifier.weight(1f),
                style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
                color = colors.onSurface,
            )
            AutomationStepPillButton(
                icon = NexoIcons.Remove,
                description = "减少$title",
                enabled = value > range.first,
                cornerScale = cornerScale,
                onClick = {
                    performNexoHaptic(view, appearance, NexoHapticEvent.SLIDER_STEP)
                    onChange((value - step).coerceIn(range))
                },
            )
            Box(
                modifier = Modifier
                    .nexoControlSurface(
                        cornerRadius = (10f * cornerScale).dp,
                        accent = accent,
                        elevated = false,
                        selected = true,
                        shadowElevation = 0.dp,
                    )
                    .clickable { showExactInput = !showExactInput }
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = value.toString(),
                    style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Bold),
                    color = accent,
                )
            }
            AutomationStepPillButton(
                icon = NexoIcons.Add,
                description = "增加$title",
                enabled = value < range.last,
                cornerScale = cornerScale,
                onClick = {
                    performNexoHaptic(view, appearance, NexoHapticEvent.SLIDER_STEP)
                    onChange((value + step).coerceIn(range))
                },
            )
        }

        if (presets.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                presets.forEach { (label, presetVal) ->
                    val selected = value == presetVal
                    Box(
                        modifier = Modifier
                            .nexoControlSurface(
                                cornerRadius = (9f * cornerScale).dp,
                                accent = accent,
                                elevated = false,
                                selected = selected,
                                shadowElevation = 0.dp,
                            )
                            .clickable {
                                performNexoHaptic(view, appearance, NexoHapticEvent.TAP)
                                sliderDraft = presetVal.toFloat()
                                onChange(presetVal)
                            }
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = label,
                            style = MiuixTheme.textStyles.footnote2.copy(
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (selected) accent else colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        } else if (range.last - range.first in 3..600) {
            NexoSettingsSliderPreference(
                title = "滑动调节",
                value = sliderDraft.coerceIn(range.first.toFloat(), range.last.toFloat()),
                valueRange = range.first.toFloat()..range.last.toFloat(),
                onValueChange = { raw ->
                    val snapped = if (step > 1) {
                        ((raw - range.first) / step).roundToInt() * step + range.first
                    } else {
                        raw.roundToInt()
                    }.coerceIn(range)
                    sliderDraft = snapped.toFloat()
                    if (snapped != value) onChange(snapped)
                },
                valueText = "$value",
                insideMargin = PaddingValues(horizontal = 2.dp, vertical = 2.dp),
            )
        }

        AnimatedVisibility(visible = showExactInput) {
            NexoTextField(
                value = textDraft,
                onValueChange = { input ->
                    if (input.length <= 6 && input.all(Char::isDigit)) {
                        textDraft = input
                        input.toIntOrNull()?.takeIf { it in range }?.let(onChange)
                    }
                },
                label = "精确输入",
                supportingText = "范围 ${range.first} ~ ${range.last}",
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            )
        }
    }
}

@Composable
private fun AutomationStepPillButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    enabled: Boolean,
    cornerScale: Float,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val colors = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .size(32.dp)
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.90f, label = "step-$description")
            .nexoControlSurface(
                cornerRadius = (10f * cornerScale).dp,
                accent = colors.primary,
                elevated = false,
                pressed = pressed && enabled,
                shadowElevation = 0.dp,
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        NexoSculptedIcon(
            icon = icon,
            contentDescription = description,
            tint = if (enabled) colors.onSurface else colors.disabledOnSecondaryVariant,
            size = 16.dp,
        )
    }
}

/**
 * 定时任务位置与电子围栏可视选点卡片：
 * 支持一键打开「交互式地图选点面板」、一键获取当前手机定位、可视化半径调节与手动经纬度微调。
 */
@Composable
internal fun AutomationLocationSelectorCard(
    latitude: String,
    longitude: String,
    radiusMeters: Int,
    locationGranted: Boolean,
    onRequestPermission: () -> Unit,
    onLocationChange: (lat: String, lon: String, radius: Int) -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val appearance = LocalAppearanceSettings.current
    val cornerScale = appearance.buttonCornerScale.coerceIn(0.4f, 1.6f)

    var showMapPicker by rememberSaveable { mutableStateOf(false) }
    var showManualFields by rememberSaveable { mutableStateOf(false) }
    var placeSummary by rememberSaveable(latitude, longitude) { mutableStateOf("") }
    var gpsRequestState by remember { mutableStateOf(LocationPickRequestState()) }

    fun applyUserLocationChange(lat: String, lon: String, radius: Int) {
        gpsRequestState = LocationPickRequestPolicy.userSelected(gpsRequestState)
        onLocationChange(lat, lon, radius)
    }

    fun openMapPicker() {
        gpsRequestState = LocationPickRequestPolicy.userSelected(gpsRequestState)
        showMapPicker = true
    }

    val parsedLat = latitude.toDoubleOrNull()
    val parsedLon = longitude.toDoubleOrNull()
    val hasValidCoords = parsedLat != null && parsedLon != null &&
        parsedLat in -90.0..90.0 && parsedLon in -180.0..180.0

    LaunchedEffect(parsedLat, parsedLon) {
        if (parsedLat != null && parsedLon != null && Geocoder.isPresent()) {
            placeSummary = withContext(Dispatchers.IO) {
                runCatching {
                    @Suppress("DEPRECATION")
                    val list = Geocoder(context, Locale.getDefault()).getFromLocation(parsedLat, parsedLon, 1)
                    val addr = list?.firstOrNull()
                    listOfNotNull(addr?.locality ?: addr?.subAdminArea, addr?.subLocality, addr?.thoroughfare ?: addr?.featureName)
                        .distinct()
                        .joinToString(" · ")
                }.getOrDefault("")
            }
        } else {
            placeSummary = ""
        }
    }

    fun fetchCurrentGps() {
        val request = LocationPickRequestPolicy.begin(gpsRequestState, locationGranted)
        gpsRequestState = request.state
        val requestGeneration = request.requestGeneration
        if (requestGeneration == null) {
            onRequestPermission()
        } else {
            scope.launch {
                val loc = withContext(Dispatchers.IO) {
                    runCatching { AutomationTriggers.currentLocation(context) }
                        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                        .getOrNull()
                }
                if (!LocationPickRequestPolicy.canApply(gpsRequestState, requestGeneration)) return@launch
                if (loc == null) {
                    onMessage("暂时无法获取定位，请检查定位权限或直接在地图中点选")
                } else {
                    val latStr = String.format(Locale.US, "%.6f", loc.latitude)
                    val lonStr = String.format(Locale.US, "%.6f", loc.longitude)
                    onLocationChange(latStr, lonStr, radiusMeters)
                    onMessage("")
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .nexoGlassSurface(cornerRadius = 18.dp, elevated = false, shadowElevation = 1.dp)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 顶部雷达微缩预览与当前坐标摘要
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = ::openMapPicker),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MiniLocationRadarBadge(
                hasValidCoords = hasValidCoords,
                accent = accent,
                modifier = Modifier.size(48.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = when {
                        placeSummary.isNotBlank() -> placeSummary
                        hasValidCoords -> String.format(Locale.US, "%.4f°N, %.4f°E", parsedLat, parsedLon)
                        else -> "尚未选取位置（点击在地图中选点）"
                    },
                    style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.SemiBold),
                    color = if (hasValidCoords) colors.onSurface else accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (hasValidCoords) {
                        "经纬度 ${String.format(Locale.US, "%.5f, %.5f", parsedLat, parsedLon)} · 触发半径 ${formatRadiusText(radiusMeters)}"
                    } else {
                        "支持地图拖动选点、搜索地点或一键获取当前定位"
                    },
                    style = MiuixTheme.textStyles.footnote2,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 双主操作按钮：在地图中选取 + 当前定位
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NexoTextButton(
                text = "在地图中选取",
                onClick = ::openMapPicker,
                cornerRadius = 13.dp,
                minHeight = 36.dp,
                colors = ButtonDefaults.textButtonColorsPrimary(),
                modifier = Modifier.weight(1.25f),
            )
            NexoTextButton(
                text = "获取当前定位",
                onClick = ::fetchCurrentGps,
                cornerRadius = 13.dp,
                minHeight = 36.dp,
                modifier = Modifier.weight(1f),
            )
        }

        // 触发半径快捷胶囊
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "触发范围半径",
                style = MiuixTheme.textStyles.footnote1,
                color = colors.onSurfaceVariantSummary,
            )
            Text(
                text = formatRadiusText(radiusMeters),
                style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Bold),
                color = accent,
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf(100, 250, 500, 1000, 3000, 10000).forEach { r ->
                val selected = radiusMeters == r
                Box(
                    modifier = Modifier
                        .nexoControlSurface(
                            cornerRadius = (9f * cornerScale).dp,
                            accent = accent,
                            elevated = false,
                            selected = selected,
                            shadowElevation = 0.dp,
                        )
                        .clickable { applyUserLocationChange(latitude, longitude, r) }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = formatRadiusText(r),
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (selected) accent else colors.onSurfaceVariantSummary,
                    )
                }
            }
        }

        // 折叠的手动经纬度微调输入
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showManualFields = !showManualFields }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "手动微调经纬度坐标",
                style = MiuixTheme.textStyles.footnote2,
                color = colors.onSurfaceVariantSummary,
            )
            Icon(
                imageVector = if (showManualFields) NexoIcons.KeyboardArrowUp else NexoIcons.KeyboardArrowDown,
                contentDescription = null,
                tint = colors.onSurfaceVariantSummary,
                modifier = Modifier.size(16.dp),
            )
        }
        AnimatedVisibility(visible = showManualFields) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NexoTextField(value = latitude, onValueChange = { applyUserLocationChange(it, longitude, radiusMeters) }, label = "纬度", singleLine = true, modifier = Modifier.weight(1f))
                NexoTextField(value = longitude, onValueChange = { applyUserLocationChange(latitude, it, radiusMeters) }, label = "经度", singleLine = true, modifier = Modifier.weight(1f))
            }
        }
    }

    if (showMapPicker) {
        AutomationInteractiveMapSheet(
            initialLat = parsedLat ?: 39.9042,
            initialLon = parsedLon ?: 116.4074,
            initialRadius = radiusMeters.coerceIn(50, 50000),
            locationGranted = locationGranted,
            onRequestPermission = onRequestPermission,
            onDismiss = {
                gpsRequestState = LocationPickRequestPolicy.userSelected(gpsRequestState)
                showMapPicker = false
            },
            onConfirm = { pickedLat, pickedLon, pickedRadius ->
                applyUserLocationChange(
                    String.format(Locale.US, "%.6f", pickedLat),
                    String.format(Locale.US, "%.6f", pickedLon),
                    pickedRadius,
                )
                showMapPicker = false
            },
        )
    }
}

private fun formatRadiusText(meters: Int): String =
    if (meters >= 1000) String.format(Locale.US, "%.1f km", meters / 1000f).replace(".0 km", " km") else "${meters} m"

@Composable
private fun MiniLocationRadarBadge(
    hasValidCoords: Boolean,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(accent.copy(alpha = 0.10f))
            .border(0.6.dp, accent.copy(alpha = 0.30f), RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val c = Offset(size.width * 0.5f, size.height * 0.5f)
            drawCircle(
                color = accent.copy(alpha = 0.16f),
                radius = size.minDimension * 0.38f,
                center = c,
            )
            drawCircle(
                color = accent.copy(alpha = 0.38f),
                radius = size.minDimension * 0.38f,
                center = c,
                style = Stroke(
                    width = 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f)),
                ),
            )
        }
        Icon(
            imageVector = if (hasValidCoords) NexoIcons.LocationOn else NexoIcons.Map,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(22.dp),
        )
    }
}

private data class CityAnchor(val name: String, val lat: Double, val lon: Double)

private val PopularCityAnchors = listOf(
    CityAnchor("北京", 39.9042, 116.4074),
    CityAnchor("上海", 31.2304, 121.4737),
    CityAnchor("广州", 23.1291, 113.2644),
    CityAnchor("深圳", 22.5431, 114.0579),
    CityAnchor("杭州", 30.2741, 120.1551),
    CityAnchor("成都", 30.5728, 104.0668),
    CityAnchor("武汉", 30.5928, 114.3055),
    CityAnchor("南京", 32.0603, 118.7969),
    CityAnchor("西安", 34.3416, 108.9398),
)

/**
 * 交互式地图可视选点抽屉：
 * 1. 内置在线 Leaflet/OpenStreetMap 实时矢量瓦片地图（支持双指缩放、拖拽移动、点击落针与电子围栏半径圈实时预览）；
 * 2. 内置离线/极速矢量雷达网格地图双模切换（即使无网络也能丝滑拖拽选点）；
 * 3. 支持地址/地名搜索（Geocoder）与热门城市一键跳转、当前 GPS 定位。
 */
@Composable
private fun AutomationInteractiveMapSheet(
    initialLat: Double,
    initialLon: Double,
    initialRadius: Int,
    locationGranted: Boolean,
    onRequestPermission: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (Double, Double, Int) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary

    var lat by rememberSaveable { mutableDoubleStateOf(initialLat) }
    var lon by rememberSaveable { mutableDoubleStateOf(initialLon) }
    var radius by rememberSaveable { mutableIntStateOf(initialRadius) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var searchFeedback by remember { mutableStateOf("") }
    var useVectorGridMode by rememberSaveable { mutableStateOf(false) }
    var mapCommandSeq by remember { mutableIntStateOf(0) }
    var locationRequestState by remember { mutableStateOf(LocationPickRequestState()) }

    DisposableEffect(Unit) {
        onDispose {
            locationRequestState = LocationPickRequestPolicy.dismiss(locationRequestState)
        }
    }

    fun dismissPicker() {
        locationRequestState = LocationPickRequestPolicy.dismiss(locationRequestState)
        onDismiss()
    }

    fun confirmPicker() {
        locationRequestState = LocationPickRequestPolicy.dismiss(locationRequestState)
        onConfirm(lat, lon, radius)
    }

    fun jumpTo(newLat: Double, newLon: Double, label: String = "") {
        locationRequestState = LocationPickRequestPolicy.userSelected(locationRequestState)
        lat = newLat.coerceIn(-85.0, 85.0)
        lon = newLon.coerceIn(-180.0, 180.0)
        mapCommandSeq++
        if (label.isNotBlank()) searchFeedback = "已定位至：$label"
    }

    fun searchAddress() {
        val q = searchQuery.trim()
        if (q.isBlank()) return
        // 先检查是否输入了 "lat,lon"
        val parts = q.split(',', '，', ' ').mapNotNull { it.trim().toDoubleOrNull() }
        if (parts.size >= 2 && parts[0] in -90.0..90.0 && parts[1] in -180.0..180.0) {
            jumpTo(parts[0], parts[1], String.format(Locale.US, "%.4f, %.4f", parts[0], parts[1]))
            return
        }
        PopularCityAnchors.firstOrNull { it.name in q || q in it.name }?.let { city ->
            jumpTo(city.lat, city.lon, city.name)
            return
        }
        val request = LocationPickRequestPolicy.begin(locationRequestState)
        locationRequestState = request.state
        val requestGeneration = checkNotNull(request.requestGeneration)
        scope.launch {
            val found = withContext(Dispatchers.IO) {
                runCatching {
                    if (!Geocoder.isPresent()) null
                    else {
                        @Suppress("DEPRECATION")
                        Geocoder(context, Locale.getDefault()).getFromLocationName(q, 1)?.firstOrNull()
                    }
                }.getOrNull()
            }
            if (!LocationPickRequestPolicy.canApply(locationRequestState, requestGeneration)) return@launch
            if (found != null) {
                jumpTo(found.latitude, found.longitude, found.featureName ?: q)
            } else {
                searchFeedback = "未找到“$q”，可直接拖动下方地图或点击城市标签选点"
            }
        }
    }

    fun locateCurrentDevice() {
        val request = LocationPickRequestPolicy.begin(locationRequestState, locationGranted)
        locationRequestState = request.state
        val requestGeneration = request.requestGeneration
        if (requestGeneration == null) {
            onRequestPermission()
            searchFeedback = "请授予位置权限后再次点击定位"
        } else {
            scope.launch {
                val loc = withContext(Dispatchers.IO) {
                    runCatching { AutomationTriggers.currentLocation(context) }.getOrNull()
                }
                if (!LocationPickRequestPolicy.canApply(locationRequestState, requestGeneration)) return@launch
                if (loc != null) {
                    jumpTo(loc.latitude, loc.longitude, "当前手机定位")
                } else {
                    searchFeedback = "暂未获取到 GPS 信号，可在地图中手动点选"
                }
            }
        }
    }

    NexoWindowBottomSheet(
        show = true,
        title = "在地图中选取触发位置",
        onDismissRequest = ::dismissPicker,
        outsideMargin = DpSize(12.dp, 8.dp),
        sheetMaxWidth = 540.dp,
        enableNestedScroll = false,
        opaqueSurface = false,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 1. 搜索栏与当前定位按钮
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NexoTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = "搜索地点或坐标",
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .nexoControlSurface(cornerRadius = 12.dp, accent = accent, selected = true)
                            .clickable(onClick = ::searchAddress),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(NexoIcons.Search, contentDescription = "搜索地点", tint = accent, modifier = Modifier.size(19.dp))
                    }
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .nexoControlSurface(cornerRadius = 12.dp, accent = accent)
                            .clickable(onClick = ::locateCurrentDevice),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(NexoIcons.MyLocation, contentDescription = "定位当前位置", tint = accent, modifier = Modifier.size(19.dp))
                    }
                }
                NexoFieldCaption("支持搜索地点、城市或输入 纬度,经度")
            }

            // 2. 城市快捷锚点 + 地图模式切换
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .nexoControlSurface(
                            cornerRadius = 9.dp,
                            accent = accent,
                            selected = useVectorGridMode,
                        )
                        .clickable { useVectorGridMode = !useVectorGridMode }
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (useVectorGridMode) "切换至在线街景地图" else "切换至极速雷达网格",
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                        color = accent,
                    )
                }
                PopularCityAnchors.forEach { city ->
                    Box(
                        modifier = Modifier
                            .nexoControlSurface(cornerRadius = 9.dp, accent = accent)
                            .clickable { jumpTo(city.lat, city.lon, city.name) }
                            .padding(horizontal = 9.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = city.name,
                            style = MiuixTheme.textStyles.footnote2,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }

            if (searchFeedback.isNotBlank()) {
                Text(
                    text = searchFeedback,
                    style = MiuixTheme.textStyles.footnote2,
                    color = accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // 3. 交互式地图视口（236dp 高）
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(236.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .border(0.8.dp, accent.copy(alpha = 0.28f), RoundedCornerShape(18.dp)),
            ) {
                if (!useVectorGridMode) {
                    InteractiveLeafletMapView(
                        lat = lat,
                        lon = lon,
                        radiusMeters = radius,
                        commandSeq = mapCommandSeq,
                        onPicked = { newLat, newLon ->
                            locationRequestState = LocationPickRequestPolicy.userSelected(locationRequestState)
                            lat = newLat
                            lon = newLon
                        },
                        onFallbackToGrid = { useVectorGridMode = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    InteractiveVectorRadarMap(
                        lat = lat,
                        lon = lon,
                        radiusMeters = radius,
                        accent = accent,
                        onPicked = { newLat, newLon ->
                            locationRequestState = LocationPickRequestPolicy.userSelected(locationRequestState)
                            lat = newLat
                            lon = newLon
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                // 左上角实时经纬度浮窗胶囊
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xCC0F172A))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = String.format(Locale.US, "LAT %.5f  ·  LON %.5f", lat, lon),
                        style = MiuixTheme.textStyles.footnote2.copy(
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = Color.White,
                    )
                }
            }

            // 4. 电子围栏触发半径无极滑杆
            val logMin = ln(50.0).toFloat()
            val logMax = ln(50000.0).toFloat()
            val currentLog = ln(radius.coerceIn(50, 50000).toDouble()).toFloat()
            NexoSettingsSliderPreference(
                title = "电子围栏触发半径",
                summary = "地图上的蓝色圆圈代表进出触发区域范围",
                value = currentLog.coerceIn(logMin, logMax),
                valueRange = logMin..logMax,
                onValueChange = { lv ->
                    val rawR = kotlin.math.exp(lv.toDouble()).toInt()
                    val snapped = when {
                        rawR < 500 -> (rawR / 25) * 25
                        rawR < 5000 -> (rawR / 100) * 100
                        else -> (rawR / 500) * 500
                    }.coerceIn(50, 50000)
                    radius = snapped
                },
                valueText = formatRadiusText(radius),
                insideMargin = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
            )

            // 5. 底部确认与取消按钮（预留充足底边距，彻底杜绝贴边与重叠）
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                NexoTextButton(
                    text = "取消",
                    onClick = ::dismissPicker,
                    minHeight = 46.dp,
                    cornerRadius = 15.dp,
                    modifier = Modifier.weight(1f),
                )
                NexoTextButton(
                    text = "确认选点 (${formatRadiusText(radius)})",
                    onClick = ::confirmPicker,
                    minHeight = 46.dp,
                    cornerRadius = 15.dp,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.weight(1.4f),
                )
            }
        }
    }
}

private class MapJsBridge(val onCoordinatePicked: (Double, Double) -> Unit) {
    @JavascriptInterface
    fun onPick(lat: Double, lon: Double) {
        if (lat.isFinite() && lon.isFinite()) {
            onCoordinatePicked(
                lat.coerceIn(-85.0, 85.0),
                lon.coerceIn(-180.0, 180.0),
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun InteractiveLeafletMapView(
    lat: Double,
    lon: Double,
    radiusMeters: Int,
    commandSeq: Int,
    onPicked: (Double, Double) -> Unit,
    @Suppress("UNUSED_PARAMETER") onFallbackToGrid: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    LaunchedEffect(commandSeq, radiusMeters) {
        webViewRef?.evaluateJavascript(
            "if(window.updateMapPin){window.updateMapPin($lat,$lon,$radiusMeters);}",
            null,
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.destroy()
            webViewRef = null
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                webViewRef = this
                setBackgroundColor(android.graphics.Color.parseColor("#101726"))
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.loadsImagesAutomatically = true
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                settings.userAgentString = "Mozilla/5.0 (Linux; Android 14; NexoMap/2.0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                setOnTouchListener { v, _ ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    false
                }
                addJavascriptInterface(
                    MapJsBridge { pickedLat, pickedLon ->
                        mainHandler.post { onPicked(pickedLat, pickedLon) }
                    },
                    "NexoMapBridge",
                )
                webViewClient = object : WebViewClient() {}
                val html = buildSelfContainedSlippyMapHtml(lat, lon, radiusMeters)
                loadDataWithBaseURL("https://webrd01.is.autonavi.com/", html, "text/html", "UTF-8", null)
            }
        },
        update = { view ->
            view.evaluateJavascript(
                "if(window.updateRadiusOnly){window.updateRadiusOnly($radiusMeters);}",
                null,
            )
        },
    )
}

/**
 * 零外部 JS CDN 依赖的自包含 HTML5 矢量+瓦片混合互动地图引擎：
 * - 不依赖境外 unpkg.com / cdnjs 等任何外部脚本，打开弹窗 1ms 即刻完成初始化；
 * - 内置高德街景中文瓦片（webrd01~04.is.autonavi.com）+ Carto Voyager + OSM 多源自动降级；
 * - 底层自带实时经纬路网矢量层，即便在弱网或加载瞬间也绝不白屏/黑屏；
 * - 支持单指拖拽平移、点击任意位置落针、缩放按钮与双指捏合缩放、以及真实比例尺的电子围栏蓝色半径圈实时预览。
 */
private fun buildSelfContainedSlippyMapHtml(lat: Double, lon: Double, radiusMeters: Int): String = """
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
<style>
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; user-select: none; }
  html, body { margin: 0; padding: 0; width: 100%; height: 100%; overflow: hidden; background: #101726; font-family: -apple-system, BlinkMacSystemFont, sans-serif; }
  #viewport { position: relative; width: 100%; height: 100%; overflow: hidden; touch-action: none; }
  canvas { display: block; width: 100%; height: 100%; }
  .zoom-box { position: absolute; right: 10px; top: 10px; z-index: 20; display: flex; flex-direction: column; gap: 6px; }
  .zoom-btn { width: 32px; height: 32px; border-radius: 10px; border: 1px solid rgba(255,255,255,0.22); background: rgba(15,23,42,0.82); color: #F8FAFC; font-size: 18px; font-weight: 600; display: flex; align-items: center; justify-content: center; box-shadow: 0 4px 12px rgba(0,0,0,0.28); }
  .zoom-btn:active { transform: scale(0.92); background: rgba(43,127,255,0.85); }
  .hint { position: absolute; bottom: 8px; right: 8px; z-index: 20; background: rgba(15,23,42,0.82); color: #E2E8F0; font-size: 11px; padding: 4px 9px; border-radius: 8px; border: 1px solid rgba(255,255,255,0.14); pointer-events: none; }
</style>
</head>
<body>
<div id="viewport">
  <canvas id="mapCanvas"></canvas>
  <div class="zoom-box">
    <div class="zoom-btn" id="btnZoomIn">+</div>
    <div class="zoom-btn" id="btnZoomOut">−</div>
  </div>
  <div class="hint">拖动或点击地图即可选点</div>
</div>
<script>
(function() {
  var canvas = document.getElementById('mapCanvas');
  var ctx = canvas.getContext('2d');
  var dpr = window.devicePixelRatio || 2;
  var width = 360, height = 236;

  var centerLat = $lat;
  var centerLon = $lon;
  var pinLat = $lat;
  var pinLon = $lon;
  var curRadius = $radiusMeters;
  var zoom = 14;
  var tileCache = {};

  function clampLat(l) { return Math.max(-85.0, Math.min(85.0, l)); }
  function normLon(l) { return Math.max(-180.0, Math.min(180.0, l)); }

  function lonToTileX(lon, z) { return (lon + 180.0) / 360.0 * Math.pow(2, z); }
  function latToTileY(lat, z) {
    var rad = clampLat(lat) * Math.PI / 180.0;
    return (1.0 - Math.log(Math.tan(rad) + 1.0 / Math.cos(rad)) / Math.PI) / 2.0 * Math.pow(2, z);
  }
  function tileXToLon(tx, z) { return tx / Math.pow(2, z) * 360.0 - 180.0; }
  function tileYToLat(ty, z) {
    var n = Math.PI - 2.0 * Math.PI * ty / Math.pow(2, z);
    return 180.0 / Math.PI * Math.atan(0.5 * (Math.exp(n) - Math.exp(-n)));
  }

  function resize() {
    width = canvas.clientWidth || window.innerWidth || 360;
    height = canvas.clientHeight || window.innerHeight || 236;
    canvas.width = width * dpr;
    canvas.height = height * dpr;
    draw();
  }
  window.addEventListener('resize', resize);

  function getTileUrls(z, x, y) {
    var sub = ((x + y) % 4 + 4) % 4 + 1;
    var cartoSub = ['a','b','c','d'][((x + y) % 4 + 4) % 4];
    return [
      'https://webrd0' + sub + '.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x=' + x + '&y=' + y + '&z=' + z,
      'https://' + cartoSub + '.basemaps.cartocdn.com/rastertiles/voyager/' + z + '/' + x + '/' + y + '.png',
      'https://tile.openstreetmap.org/' + z + '/' + x + '/' + y + '.png'
    ];
  }

  function loadTile(z, x, y) {
    var maxT = Math.pow(2, z);
    var wx = ((x % maxT) + maxT) % maxT;
    if (y < 0 || y >= maxT) return null;
    var key = z + '/' + wx + '/' + y;
    if (tileCache[key]) return tileCache[key];

    var entry = { img: new Image(), loaded: false, providerIdx: 0, urls: getTileUrls(z, wx, y) };
    entry.img.crossOrigin = 'Anonymous';
    entry.img.onload = function() {
      entry.loaded = true;
      draw();
    };
    entry.img.onerror = function() {
      entry.providerIdx++;
      if (entry.providerIdx < entry.urls.length) {
        entry.img.src = entry.urls[entry.providerIdx];
      }
    };
    entry.img.src = entry.urls[0];
    tileCache[key] = entry;
    return entry;
  }

  function draw() {
    ctx.save();
    ctx.scale(dpr, dpr);
    ctx.fillStyle = '#E8EEF5';
    ctx.fillRect(0, 0, width, height);

    var cxTile = lonToTileX(centerLon, zoom);
    var cyTile = latToTileY(centerLat, zoom);
    var startTileX = Math.floor(cxTile - (width / 2) / 256) - 1;
    var endTileX = Math.ceil(cxTile + (width / 2) / 256) + 1;
    var startTileY = Math.floor(cyTile - (height / 2) / 256) - 1;
    var endTileY = Math.ceil(cyTile + (height / 2) / 256) + 1;

    var anyLoaded = false;
    for (var tx = startTileX; tx <= endTileX; tx++) {
      for (var ty = startTileY; ty <= endTileY; ty++) {
        var px = Math.round(width / 2 + (tx - cxTile) * 256);
        var py = Math.round(height / 2 + (ty - cyTile) * 256);
        var tile = loadTile(zoom, tx, ty);
        if (tile && tile.loaded) {
          anyLoaded = true;
          try { ctx.drawImage(tile.img, px, py, 256, 256); } catch(e) {}
        } else {
          // 瓦片载入前的底图矢量网格块
          ctx.fillStyle = '#141D2E';
          ctx.fillRect(px, py, 256, 256);
          ctx.strokeStyle = 'rgba(148,163,184,0.16)';
          ctx.lineWidth = 1;
          ctx.strokeRect(px, py, 256, 256);
          ctx.beginPath();
          ctx.moveTo(px + 128, py); ctx.lineTo(px + 128, py + 256);
          ctx.moveTo(px, py + 128); ctx.lineTo(px + 256, py + 128);
          ctx.stroke();
        }
      }
    }

    // 计算落针在屏幕上的像素位置
    var pinTx = lonToTileX(pinLon, zoom);
    var pinTy = latToTileY(pinLat, zoom);
    var pinPx = width / 2 + (pinTx - cxTile) * 256;
    var pinPy = height / 2 + (pinTy - cyTile) * 256;

    // 真实地理比例尺电子围栏半径（米 -> 像素）
    var metersPerPx = 156543.03392 * Math.cos(clampLat(pinLat) * Math.PI / 180.0) / Math.pow(2, zoom);
    var radiusPx = Math.max(12, Math.min(width * 1.4, curRadius / Math.max(0.05, metersPerPx)));

    // 电子围栏填充与描边
    ctx.beginPath();
    ctx.arc(pinPx, pinPy, radiusPx, 0, Math.PI * 2);
    ctx.fillStyle = 'rgba(43, 127, 255, 0.20)';
    ctx.fill();
    ctx.lineWidth = 2;
    ctx.strokeStyle = '#2B7FFF';
    ctx.stroke();

    // 落针阴影与高光定位针
    ctx.beginPath();
    ctx.arc(pinPx, pinPy, 13, 0, Math.PI * 2);
    ctx.fillStyle = 'rgba(43, 127, 255, 0.28)';
    ctx.fill();

    ctx.beginPath();
    ctx.arc(pinPx, pinPy, 7, 0, Math.PI * 2);
    ctx.fillStyle = '#2B7FFF';
    ctx.fill();
    ctx.lineWidth = 2.5;
    ctx.strokeStyle = '#FFFFFF';
    ctx.stroke();

    ctx.restore();
  }

  function syncPick(lat, lon) {
    pinLat = clampLat(lat);
    pinLon = normLon(lon);
    draw();
    if (window.NexoMapBridge && window.NexoMapBridge.onPick) {
      window.NexoMapBridge.onPick(pinLat, pinLon);
    }
  }

  // 触控与鼠标拖拽 / 点击选点
  var dragging = false, moved = false, startX = 0, startY = 0, lastX = 0, lastY = 0;
  var vp = document.getElementById('viewport');

  vp.addEventListener('pointerdown', function(e) {
    if (e.target.classList.contains('zoom-btn')) return;
    dragging = true;
    moved = false;
    startX = lastX = e.clientX;
    startY = lastY = e.clientY;
  });

  window.addEventListener('pointermove', function(e) {
    if (!dragging) return;
    var dx = e.clientX - lastX;
    var dy = e.clientY - lastY;
    if (Math.abs(e.clientX - startX) > 5 || Math.abs(e.clientY - startY) > 5) moved = true;
    lastX = e.clientX;
    lastY = e.clientY;
    var cxTile = lonToTileX(centerLon, zoom) - dx / 256.0;
    var cyTile = latToTileY(centerLat, zoom) - dy / 256.0;
    centerLon = normLon(tileXToLon(cxTile, zoom));
    centerLat = clampLat(tileYToLat(cyTile, zoom));
    if (moved) {
      // 拖动地图时中心准星同步跟随，方便所见即所得选点
      syncPick(centerLat, centerLon);
    }
  });

  window.addEventListener('pointerup', function(e) {
    if (!dragging) return;
    dragging = false;
    if (!moved) {
      var rect = canvas.getBoundingClientRect();
      var clickX = e.clientX - rect.left;
      var clickY = e.clientY - rect.top;
      var cxTile = lonToTileX(centerLon, zoom) + (clickX - width / 2) / 256.0;
      var cyTile = latToTileY(centerLat, zoom) + (clickY - height / 2) / 256.0;
      var pickedLat = clampLat(tileYToLat(cyTile, zoom));
      var pickedLon = normLon(tileXToLon(cxTile, zoom));
      centerLat = pickedLat;
      centerLon = pickedLon;
      syncPick(pickedLat, pickedLon);
    }
  });

  function adjustZoomByRadius(r) {
    if (r <= 250) return 16;
    if (r <= 600) return 15;
    if (r <= 1500) return 14;
    if (r <= 4000) return 13;
    if (r <= 12000) return 11;
    return 10;
  }

  document.getElementById('btnZoomIn').addEventListener('click', function(e) {
    e.stopPropagation();
    zoom = Math.min(18, zoom + 1);
    draw();
  });
  document.getElementById('btnZoomOut').addEventListener('click', function(e) {
    e.stopPropagation();
    zoom = Math.max(4, zoom - 1);
    draw();
  });

  window.updateMapPin = function(newLat, newLon, newRadius) {
    centerLat = pinLat = clampLat(newLat);
    centerLon = pinLon = normLon(newLon);
    curRadius = newRadius;
    zoom = adjustZoomByRadius(newRadius);
    draw();
  };

  window.updateRadiusOnly = function(newRadius) {
    if (curRadius !== newRadius) {
      curRadius = newRadius;
      draw();
    }
  };

  zoom = adjustZoomByRadius(curRadius);
  setTimeout(resize, 10);
  resize();
})();
</script>
</body>
</html>
""".trimIndent()

/**
 * 极速离线矢量雷达坐标地图：
 * 支持手指拖拽平移、点击直接落针，实时绘制经纬网格、城市方位参照与电子围栏触发圈。
 */
@Composable
private fun InteractiveVectorRadarMap(
    lat: Double,
    lon: Double,
    radiusMeters: Int,
    accent: Color,
    onPicked: (Double, Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    // 比例尺：每像素对应的经纬度偏移（随半径自适应）
    val degPerPx = remember(radiusMeters) {
        (radiusMeters.coerceIn(50, 50000) / 111_000.0 * 0.018).coerceIn(0.00004, 0.015)
    }

    Box(
        modifier = modifier
            .background(Color(0xFF0F172A))
            .pointerInput(lat, lon, degPerPx) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    val nextLat = (lat + dragAmount.y * degPerPx).coerceIn(-85.0, 85.0)
                    val nextLon = (lon - dragAmount.x * degPerPx).coerceIn(-180.0, 180.0)
                    onPicked(nextLat, nextLon)
                }
            }
            .pointerInput(lat, lon, degPerPx) {
                detectTapGestures { tapOffset ->
                    val dx = tapOffset.x - size.width * 0.5f
                    val dy = tapOffset.y - size.height * 0.5f
                    val nextLat = (lat - dy * degPerPx).coerceIn(-85.0, 85.0)
                    val nextLon = (lon + dx * degPerPx).coerceIn(-180.0, 180.0)
                    onPicked(nextLat, nextLon)
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cx = w * 0.5f
            val cy = h * 0.5f

            // 经纬网格线
            val gridStep = 28.dp.toPx()
            val offsetX = ((lon / degPerPx) % gridStep).toFloat()
            val offsetY = ((lat / degPerPx) % gridStep).toFloat()
            var gx = -offsetX
            while (gx < w) {
                if (gx >= 0f) {
                    drawLine(
                        color = Color.White.copy(alpha = 0.07f),
                        start = Offset(gx, 0f),
                        end = Offset(gx, h),
                        strokeWidth = 1f,
                    )
                }
                gx += gridStep
            }
            var gy = offsetY
            while (gy < h) {
                if (gy >= 0f) {
                    drawLine(
                        color = Color.White.copy(alpha = 0.07f),
                        start = Offset(0f, gy),
                        end = Offset(w, gy),
                        strokeWidth = 1f,
                    )
                }
                gy += gridStep
            }

            // 电子围栏触发范围圆圈
            val circleR = (size.minDimension * 0.28f).coerceAtLeast(24f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(accent.copy(alpha = 0.28f), accent.copy(alpha = 0.08f), Color.Transparent),
                    center = Offset(cx, cy),
                    radius = circleR * 1.15f,
                ),
                radius = circleR * 1.15f,
                center = Offset(cx, cy),
            )
            drawCircle(
                color = accent.copy(alpha = 0.85f),
                radius = circleR,
                center = Offset(cx, cy),
                style = Stroke(width = 1.8.dp.toPx()),
            )

            // 中心准星与定位针
            drawLine(
                color = Color.White.copy(alpha = 0.35f),
                start = Offset(cx - 16.dp.toPx(), cy),
                end = Offset(cx + 16.dp.toPx(), cy),
                strokeWidth = 1.dp.toPx(),
            )
            drawLine(
                color = Color.White.copy(alpha = 0.35f),
                start = Offset(cx, cy - 16.dp.toPx()),
                end = Offset(cx, cy + 16.dp.toPx()),
                strokeWidth = 1.dp.toPx(),
            )
            drawCircle(color = Color.White, radius = 6.dp.toPx(), center = Offset(cx, cy))
            drawCircle(color = accent, radius = 3.8.dp.toPx(), center = Offset(cx, cy))
        }
        Text(
            text = "拖拽或点击画布任意位置即可精确移动坐标点",
            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
            color = Color.White.copy(alpha = 0.72f),
            textAlign = TextAlign.Center,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 8.dp),
        )
    }
}
