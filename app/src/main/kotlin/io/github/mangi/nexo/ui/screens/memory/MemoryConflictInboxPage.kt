package io.github.mangi.nexo.ui.screens.memory

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.application.memory.MemoryConflictItem
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.zhh_lgtm.nexo.kernel.api.MemoryConflictResolution
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Layer 2 Conflict Inbox UI: side-by-side comparison between existing active facts and newly
 * extracted conflicting facts, supporting all 4 [MemoryConflictResolution] actions.
 */
@Composable
internal fun MemoryConflictInboxPage(
    conflicts: List<MemoryConflictItem>,
    scopeNames: Map<String, String>,
    busy: Boolean,
    onResolve: (
        candidateId: String,
        resolution: MemoryConflictResolution,
        mergedTopic: String?,
        mergedContent: String?,
    ) -> Unit,
) {
    var mergingItem by remember { mutableStateOf<MemoryConflictItem?>(null) }
    var mergedTopic by remember { mutableStateOf("") }
    var mergedContent by remember { mutableStateOf("") }

    if (conflicts.isEmpty()) {
        MemoryWorkspaceChromeCard {
            Column(
                Modifier.fillMaxWidth().padding(vertical = 36.dp, horizontal = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                NexoIconTile(NexoIcons.CheckCircle, tone = NexoIconTone.SYSTEM, size = 50.dp, glyphSize = 24.dp)
                Text("暂无待处理的记忆冲突", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Medium)
                Text(
                    "无冲突记忆已自动生效；仅当新提取事实与现有有效记忆矛盾时才会进入此处。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        conflicts.forEach { item ->
            val candidate = item.candidate
            MemoryWorkspaceChromeCard {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        NexoIconTile(NexoIcons.CompareArrows, tone = NexoIconTone.RISK, size = 34.dp, glyphSize = 18.dp)
                        Column(Modifier.weight(1f)) {
                            Text(candidate.topic, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${memoryScopeName(candidate.scope, scopeNames)} · ${memoryDate(candidate.updatedAt)}",
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        NexoStatusPill("待裁决", tone = NexoStatusTone.Warning)
                    }

                    HorizontalDivider(color = MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.55f))

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "新提取候选",
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.SemiBold,
                            color = MiuixTheme.colorScheme.primary,
                        )
                        Text(candidate.content, style = MiuixTheme.textStyles.body2)
                    }

                    if (item.conflictingActive.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                "现有生效记忆（${item.conflictingActive.size} 条）",
                                style = MiuixTheme.textStyles.footnote1,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            item.conflictingActive.take(3).forEach { existing ->
                                Text(
                                    "• ${existing.topic}：${existing.content}",
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.45f))

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        NexoCompactAction(
                            text = MemoryConflictResolution.KEEP_EXISTING.labelZh,
                            enabled = !busy,
                            onClick = { onResolve(candidate.id, MemoryConflictResolution.KEEP_EXISTING, null, null) },
                        )
                        NexoCompactAction(
                            text = MemoryConflictResolution.REPLACE_WITH_NEW.labelZh,
                            enabled = !busy,
                            selected = true,
                            onClick = { onResolve(candidate.id, MemoryConflictResolution.REPLACE_WITH_NEW, null, null) },
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        NexoCompactAction(
                            text = MemoryConflictResolution.KEEP_BOTH.labelZh,
                            enabled = !busy,
                            onClick = { onResolve(candidate.id, MemoryConflictResolution.KEEP_BOTH, null, null) },
                        )
                        NexoCompactAction(
                            text = MemoryConflictResolution.MERGE_EDIT.labelZh,
                            enabled = !busy,
                            onClick = {
                                mergingItem = item
                                mergedTopic = candidate.topic
                                val existingSummary = item.conflictingActive.firstOrNull()?.content.orEmpty()
                                mergedContent = if (existingSummary.isBlank()) candidate.content
                                else "${candidate.content}\n（原记忆：$existingSummary）"
                            },
                        )
                    }
                }
            }
        }
    }

    val activeMerge = mergingItem
    if (activeMerge != null) {
        NexoWindowDialog(
            show = true,
            title = "合并并保存记忆",
            onDismissRequest = { if (!busy) mergingItem = null },
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "merged_topic") {
                    NexoTextField(
                        value = mergedTopic,
                        onValueChange = { mergedTopic = it.take(100) },
                        label = "合并后标题",
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item(key = "merged_content") {
                    NexoTextField(
                        value = mergedContent,
                        onValueChange = { mergedContent = it.take(1200) },
                        label = "合并后正文",
                        enabled = !busy,
                        minLines = 3,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            MiuixDialogActions(
                confirmText = "保存并生效",
                cancelText = "取消",
                confirmEnabled = !busy && mergedTopic.isNotBlank() && mergedContent.isNotBlank(),
                cancelEnabled = !busy,
                onCancel = { mergingItem = null },
                onConfirm = {
                    val targetId = activeMerge.candidate.id
                    mergingItem = null
                    onResolve(targetId, MemoryConflictResolution.MERGE_EDIT, mergedTopic.trim(), mergedContent.trim())
                },
            )
        }
    }
}
