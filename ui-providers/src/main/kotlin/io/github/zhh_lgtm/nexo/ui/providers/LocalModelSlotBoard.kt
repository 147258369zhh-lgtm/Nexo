package io.github.zhh_lgtm.nexo.ui.providers

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.foundation.nexoTokenWellSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

enum class LocalModelSlotCategory { TEXT, VISION, ASR, TTS, EMBEDDING }

@Immutable
data class LocalModelSlotItem(
    val id: String,
    val name: String,
    val detail: String,
    val running: Boolean,
    val starting: Boolean,
    val failed: Boolean,
)

@Immutable
data class LocalModelSlotState(
    val category: LocalModelSlotCategory,
    val title: String,
    val subtitle: String,
    val items: List<LocalModelSlotItem>,
    val selectedId: String?,
    val busy: Boolean,
)

private val SlotRunningGreen = Color(0xFF22BE7A)
private val SlotStartingAmber = Color(0xFFFFAC2B)

/** Multi-slot overview allowing text, vision, ASR, TTS, and embedding runtimes to load independently. */
@Composable
fun LocalModelSlotBoard(
    slots: List<LocalModelSlotState>,
    onSelect: (LocalModelSlotCategory, String) -> Unit,
    onToggleStartStop: (LocalModelSlotCategory, String, Boolean) -> Unit,
    onBrowseCatalog: (LocalModelSlotCategory) -> Unit,
    modifier: Modifier = Modifier,
    slotIcon: (@Composable (LocalModelSlotState) -> Unit)? = null,
) {
    val colors = MiuixTheme.colorScheme
    val themeTokens = LocalNexoThemeTokens.current
    val isDark = themeTokens.isDark
    val pillShape = RoundedCornerShape(16.dp)
    Column(modifier = modifier.fillMaxWidth()) {
        slots.forEachIndexed { index, slot ->
            val currentItem = slot.items.firstOrNull { it.running }
                ?: slot.items.firstOrNull { it.id == slot.selectedId }
                ?: slot.items.firstOrNull()
            val status = when {
                currentItem?.starting == true -> ModelConnectivityStatus.PROBING
                currentItem?.running == true -> ModelConnectivityStatus.VERIFIED
                currentItem?.failed == true -> ModelConnectivityStatus.FAILED
                else -> ModelConnectivityStatus.UNCHECKED
            }
            if (index > 0) {
                NexoHairlineDivider(
                    startInset = if (slotIcon != null) 60.dp else themeTokens.spacing.rowHorizontal,
                    endInset = 16.dp,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = !slot.busy) {
                        if (currentItem == null) {
                            onBrowseCatalog(slot.category)
                        } else if (slot.items.size > 1) {
                            val currentIdx = slot.items.indexOfFirst { it.id == currentItem.id }
                            val nextItem = slot.items[(currentIdx + 1) % slot.items.size]
                            onSelect(slot.category, nextItem.id)
                        }
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (slotIcon != null) {
                    slotIcon(slot)
                } else {
                    ModelConnectivityDot(
                        status = status,
                        contentDescription = currentItem?.name ?: slot.title,
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        NexoSingleLineText(
                            text = slot.title,
                            style = MiuixTheme.textStyles.body2.copy(fontSize = 14.5.sp, lineHeight = 20.sp),
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface,
                        )
                        if (currentItem != null && (currentItem.running || currentItem.starting || currentItem.failed)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                ModelConnectivityDot(
                                    status = status,
                                    contentDescription = null,
                                )
                                NexoSingleLineText(
                                    text = when {
                                        currentItem.starting -> "加载中"
                                        currentItem.running -> "运行中"
                                        else -> "异常"
                                    },
                                    fontSize = 11.sp,
                                    lineHeight = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = when {
                                        currentItem.starting -> SlotStartingAmber
                                        currentItem.running -> SlotRunningGreen
                                        else -> colors.error
                                    },
                                )
                            }
                        }
                        if (slot.items.size > 1 && currentItem != null) {
                            Box(
                                modifier = Modifier
                                    .nexoTokenWellSurface(cornerRadius = themeTokens.radius.xs)
                                    .padding(horizontal = 6.dp, vertical = 1.dp),
                            ) {
                                NexoSingleLineText(
                                    text = "${slot.items.indexOfFirst { it.id == currentItem.id }.coerceAtLeast(0) + 1}/${slot.items.size} 切换",
                                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp),
                                    color = colors.primary,
                                )
                            }
                        }
                    }
                    NexoSingleLineText(
                        text = currentItem?.let {
                            if (it.detail.isNotBlank()) "${it.name} · ${it.detail}" else it.name
                        } ?: slot.subtitle,
                        style = MiuixTheme.textStyles.footnote2.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        color = if (currentItem != null) {
                            colors.onSurfaceVariantSummary
                        } else {
                            colors.onSurfaceVariantSummary.copy(alpha = 0.78f)
                        },
                    )
                }
                val actionEnabled = !slot.busy && (currentItem == null || !currentItem.starting)
                val (actionLabel, bgColor, borderColor, textColor) = when {
                    currentItem == null -> SlotPillStyle(
                        label = "去下载",
                        background = colors.onSurface.copy(alpha = if (isDark) 0.08f else 0.045f),
                        border = colors.outline.copy(alpha = if (isDark) 0.30f else 0.22f),
                        text = colors.onSurface,
                    )
                    currentItem.starting -> SlotPillStyle(
                        label = "加载中",
                        background = colors.primary.copy(alpha = if (isDark) 0.16f else 0.09f),
                        border = colors.primary.copy(alpha = 0.22f),
                        text = colors.primary.copy(alpha = 0.72f),
                    )
                    currentItem.running -> SlotPillStyle(
                        label = "停止",
                        background = colors.error.copy(alpha = if (isDark) 0.22f else 0.11f),
                        border = colors.error.copy(alpha = if (isDark) 0.42f else 0.28f),
                        text = colors.error,
                    )
                    else -> SlotPillStyle(
                        label = "启动",
                        background = colors.primary.copy(alpha = if (isDark) 0.22f else 0.11f),
                        border = colors.primary.copy(alpha = if (isDark) 0.42f else 0.28f),
                        text = colors.primary,
                    )
                }
                Box(
                    modifier = Modifier
                        .width(64.dp)
                        .height(32.dp)
                        .clip(pillShape)
                        .background(bgColor, pillShape)
                        .border(0.75.dp, borderColor, pillShape)
                        .clickable(enabled = actionEnabled) {
                            if (currentItem == null) {
                                onBrowseCatalog(slot.category)
                            } else {
                                onToggleStartStop(slot.category, currentItem.id, currentItem.running)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    NexoSingleLineText(
                        text = actionLabel,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (actionEnabled) textColor else textColor.copy(alpha = 0.45f),
                    )
                }
            }
        }
    }
}

private data class SlotPillStyle(
    val label: String,
    val background: Color,
    val border: Color,
    val text: Color,
)
