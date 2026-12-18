package io.github.mangi.nexo.ui.screens.prompt

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.agent.prompt.PromptAssemblyAuditStore
import io.github.mangi.nexo.agent.prompt.PromptBlockPosition
import io.github.mangi.nexo.agent.prompt.PromptComposition
import io.github.mangi.nexo.agent.prompt.PromptTemplateStore
import io.github.mangi.nexo.agent.prompt.PromptPriority
import io.github.mangi.nexo.agent.prompt.PromptSlot
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.DateFormat
import java.util.Date

internal fun LazyListScope.promptCompositionEditor(
    draft: PromptTemplate,
    store: PromptInjectionUiStore,
    state: LazyListState,
    horizontal: Dp,
    onComposition: (PromptComposition?) -> Unit,
    onEnabled: (String, Boolean) -> Unit,
    onEdit: (String) -> Unit,
    onAdd: (PromptBlockPosition) -> Unit,
) {
    val layout = draft.composition ?: PromptComposition().normalized(draft.blocks)
    val enabled = draft.composition != null
    val blocks = draft.blocks.associateBy { it.id }
    fun dynamic(slot: PromptSlot): Boolean {
        slot.source?.let { return it.dynamic }
        val block = blocks[slot.blockId] ?: return false
        return !block.trigger.isDefault || block.content.contains("{{") || block.dialogueTurns.any { it.content.contains("{{") }
    }
    val boundary = layout.slots.indexOfFirst { it.enabled && dynamic(it) }
    val mixed = boundary >= 0 && layout.slots.drop(boundary).any { it.enabled && !dynamic(it) }
    val previewState = store.composerPreview
    item(key = "composition_heading") {
        LaunchedEffect(draft, store.providers) { store.previewDraft(draft) }
        var recent by rememberSaveable(draft.id) { mutableStateOf(false) }
        Column {
            NexoSettingsSwitchPreference(
                title = "积木编排器",
                summary = if (enabled) "按下方顺序发送" else "沿用指令块原有位置",
                checked = enabled,
                onCheckedChange = { onComposition(if (it) layout else null) },
            )
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = horizontal), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val available = blocks.size < PromptTemplateStore.MAX_BLOCKS_PER_TEMPLATE
                NexoTextButton(text = "＋ 文本", enabled = available, onClick = { onAdd(PromptBlockPosition.SYSTEM_PREFIX) })
                NexoTextButton(text = "＋ 示例问答", enabled = available, onClick = { onAdd(PromptBlockPosition.DIALOGUE_PAIR) })
                NexoTextButton(text = if (recent) "收起预览" else "真实发包预览", onClick = { recent = !recent })
            }
            if (recent) PromptRecentWire(draft.id, horizontal)
            if (enabled) {
                PromptSectionNote(previewState?.summary ?: "正在估算用量…")
                if (mixed) PromptSectionNote("动态内容排在静态内容之前，可能降低缓存命中率。")
            }
        }
    }
    if (!enabled) return
    layout.slots.forEachIndexed { index, slot ->
        val block = blocks[slot.blockId]
        val title = slot.source?.label ?: block?.title?.ifBlank { block.position.label } ?: return@forEachIndexed
        val anchor = slot.source?.anchor == true
        item(key = "composer_${slot.key}") {
            val colors = MiuixTheme.colorScheme
            var expanded by rememberSaveable(slot.key) { mutableStateOf(false) }
            var dragging by remember(slot.key) { mutableStateOf(false) }
            val latest by rememberUpdatedState(layout)
            val move by rememberUpdatedState(onComposition)
            val tokens = previewState?.tokens?.get(slot.key) ?: block?.let {
                ContextBudgetPolicy.estimateTextTokens(if (it.dialogueTurns.isEmpty()) it.content else it.dialogueTurns.joinToString("\n") { turn -> turn.content })
            }
            fun change(next: PromptSlot) = onComposition(layout.copy(slots = layout.slots.map { if (it.key == next.key) next else it }))
            Column(Modifier.fillMaxWidth().padding(horizontal = horizontal)) {
                if (index == boundary) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        NexoHairlineDivider(modifier = Modifier.weight(1f))
                        Text("缓存分界 · 动态内容", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                        NexoHairlineDivider(modifier = Modifier.weight(1f))
                    }
                }
                NexoSettingsCard(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp), insideMargin = PaddingValues(0.dp)) {
                    Column(Modifier.fillMaxWidth().background(if (dragging) colors.primary.copy(alpha = 0.12f) else Color.Transparent)) {
                        Row(Modifier.fillMaxWidth().padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.DragHandle,
                                contentDescription = "拖动排序 · $title", tint = if (dragging) colors.primary else colors.onSurfaceVariantSummary,
                                modifier = Modifier.size(48.dp).pointerInput(slot.key, state) {
                                    var distance = 0f
                                    detectDragGestures(
                                        onDragStart = { dragging = true; distance = 0f },
                                        onDragCancel = { dragging = false }, onDragEnd = { dragging = false },
                                    ) { change, amount ->
                                        change.consume()
                                        distance += amount.y
                                        val row = state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "composer_${slot.key}" }
                                        val step = row?.size?.toFloat() ?: 72.dp.toPx()
                                        val direction = if (distance > 0) 1 else -1
                                        if (kotlin.math.abs(distance) >= step * 0.6f) {
                                            val position = latest.slots.indexOfFirst { it.key == slot.key }
                                            val next = position + direction
                                            if (next in latest.slots.indices) {
                                                move(latest.move(slot.key, next))
                                                distance -= step * direction
                                                if (row != null && (row.offset < step || row.offset + 2 * step > state.layoutInfo.viewportEndOffset)) {
                                                    state.dispatchRawDelta(step * direction)
                                                }
                                            }
                                        }
                                    }
                                }.padding(12.dp),
                            )
                            Column(Modifier.weight(1f).clickable { expanded = !expanded }.padding(vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(title, style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.SemiBold)
                                val cost = when {
                                    !slot.enabled -> "已关闭"
                                    tokens != null -> "约 $tokens Token"
                                    else -> "随会话变化"
                                }
                                Text("${slot.priority.label}  ·  $cost", style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
                            }
                            if (anchor) PromptPill("锚点", PromptPillTone.Accent)
                            else Switch(checked = slot.enabled, onCheckedChange = {
                                if (block != null) onEnabled(block.id, it) else change(slot.copy(enabled = it))
                            })
                        }
                        if (expanded) {
                            FlowRow(Modifier.fillMaxWidth().padding(start = 14.dp, end = 12.dp, bottom = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (!anchor) PromptPriority.entries.forEach { priority ->
                                    NexoChoiceChip(priority.label, selected = priority == slot.priority,
                                        onClick = { change(slot.copy(priority = priority)) })
                                }
                                if (block != null) NexoTextButton(text = "编辑", onClick = { onEdit(block.id) })
                                NexoIconButton(enabled = index > 0, onClick = { onComposition(layout.move(slot.key, index - 1)) }) {
                                    Icon(Icons.Rounded.ArrowUpward, contentDescription = "上移")
                                }
                                NexoIconButton(enabled = index < layout.slots.lastIndex, onClick = { onComposition(layout.move(slot.key, index + 1)) }) {
                                    Icon(Icons.Rounded.ArrowDownward, contentDescription = "下移")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PromptRecentWire(templateId: String?, horizontal: Dp) {
    var record by remember(templateId) { mutableStateOf<JSONObject?>(null) }
    LaunchedEffect(templateId) {
        record = withContext(Dispatchers.IO) {
            PromptAssemblyAuditStore.recent().firstOrNull { row ->
                row.has("wire") && (templateId == null || row.optJSONArray("template_ids")?.strings()?.contains(templateId) == true)
            }
        }
    }
    val row = record
    if (row == null) {
        PromptSectionNote("还没有对应的发包记录")
        return
    }
    val wire = row.getJSONObject("wire")
    val manifest = row.optJSONObject("manifest") ?: return
    val whenSent = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(row.optLong("time")))
    Column(Modifier.fillMaxWidth().padding(horizontal = horizontal, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(row.optString("model"), style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.SemiBold)
        Text("$whenSent · ${wire.optString("protocol")}", style = MiuixTheme.textStyles.footnote1)
        Text("输入约 ${manifest.optInt("input")} / ${manifest.optInt("limit")} Token · 预留 ${manifest.optInt("reserved")}",
            style = MiuixTheme.textStyles.footnote1)
        Text(wire.optJSONArray("roles")?.strings().orEmpty().joinToString(" → "), style = MiuixTheme.textStyles.footnote1)
        val tools = wire.optJSONArray("tools") ?: row.optJSONArray("tools")
        Text("工具 · " + tools?.strings().orEmpty().joinToString("、").ifBlank { "无" }, style = MiuixTheme.textStyles.footnote1)
        val blocks = manifest.optJSONArray("blocks") ?: JSONArray()
        for (i in 0 until blocks.length()) {
            val block = blocks.optJSONObject(i) ?: continue
            Text(listOf(block.optString("label"), block.optString("priority"), "${block.optInt("tokens")} Token", block.optString("reason"))
                .filter(String::isNotBlank).joinToString("  ·  "), style = MiuixTheme.textStyles.footnote2)
        }
        manifest.optJSONArray("notes")?.strings()?.forEach { Text(it, style = MiuixTheme.textStyles.footnote2) }
    }
}

private fun JSONArray.strings(): List<String> = (0 until length()).map { optString(it) }
