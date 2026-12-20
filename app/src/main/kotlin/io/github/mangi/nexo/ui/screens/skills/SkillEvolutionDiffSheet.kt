package io.github.mangi.nexo.ui.screens.skills

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoWindowBottomSheet
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusRunning
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.kernel.api.DiffLineKind
import io.github.zhh_lgtm.nexo.kernel.api.SkillDiffHunk
import io.github.zhh_lgtm.nexo.kernel.api.SkillDiffLine
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDiffDraft
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionTriggerKind
import io.github.zhh_lgtm.nexo.kernel.api.SkillImmutableVersion
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun skillEvolutionTriggerLabel(kind: SkillEvolutionTriggerKind): String = when (kind) {
    SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR -> "错误恢复后验证"
    SkillEvolutionTriggerKind.EXPLICIT_USER_CORRECTION -> "用户明确纠正"
    SkillEvolutionTriggerKind.NONE -> "基线快照"
}

internal fun skillEvolutionTriggerTone(kind: SkillEvolutionTriggerKind): NexoStatusTone = when (kind) {
    SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR -> NexoStatusTone.Warning
    SkillEvolutionTriggerKind.EXPLICIT_USER_CORRECTION -> NexoStatusTone.Positive
    SkillEvolutionTriggerKind.NONE -> NexoStatusTone.Neutral
}

@Composable
internal fun SkillEvolutionPendingDraftRow(
    draft: SkillEvolutionDiffDraft,
    onClick: () -> Unit,
) {
    DetailListRow(
        title = draft.title,
        preview = draft.summary,
        subtitle = "${skillEvolutionTriggerLabel(draft.evidence.triggerKind)} · +${draft.addedLines} / -${draft.removedLines}",
        icon = NexoIcons.AutoAwesome,
        tone = NexoIconTone.MEMORY,
        value = "待采纳",
        onClick = onClick,
    )
}

/**
 * Miuix bottom sheet presenting evidence-gated Skill Diff hunks, one-tap adoption/dismissal,
 * and SHA-256 verified immutable version history with one-tap rollback.
 */
@Composable
internal fun SkillEvolutionDiffSheet(
    show: Boolean,
    skillTitle: String,
    draft: SkillEvolutionDiffDraft?,
    versions: List<SkillImmutableVersion>,
    busy: Boolean = false,
    onAdoptDraft: ((SkillEvolutionDiffDraft) -> Unit)? = null,
    onDismissDraft: ((SkillEvolutionDiffDraft) -> Unit)? = null,
    onRollbackVersion: ((SkillImmutableVersion) -> Unit)? = null,
    onDismissRequest: () -> Unit,
) {
    if (!show) return
    val sheetTitle = if (draft != null) "变更提案 · $skillTitle" else "不可变版本历史 · $skillTitle"
    NexoWindowBottomSheet(
        show = true,
        title = sheetTitle,
        onDismissRequest = { if (!busy) onDismissRequest() },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (draft != null) {
                SkillEvolutionEvidenceCard(draft = draft)
                SkillDiffHunkViewer(hunks = draft.hunks)
                MiuixDialogActions(
                    confirmText = "采纳变更",
                    cancelText = "忽略",
                    confirmEnabled = !busy && onAdoptDraft != null,
                    cancelEnabled = !busy && onDismissDraft != null,
                    onCancel = { onDismissDraft?.invoke(draft) },
                    onConfirm = { onAdoptDraft?.invoke(draft) },
                )
            }

            SkillImmutableVersionHistorySection(
                versions = versions,
                busy = busy,
                onRollbackVersion = onRollbackVersion,
            )

            if (draft == null) {
                NexoTextButton(
                    text = "关闭",
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onDismissRequest,
                )
            }
        }
    }
}

@Composable
private fun SkillEvolutionEvidenceCard(draft: SkillEvolutionDiffDraft) {
    val evidence = draft.evidence
    NexoSettingsCard(
        modifier = Modifier.fillMaxWidth(),
        insideMargin = PaddingValues(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NexoStatusPill(
                    text = skillEvolutionTriggerLabel(evidence.triggerKind),
                    tone = skillEvolutionTriggerTone(evidence.triggerKind),
                )
                NexoStatusPill(
                    text = "+${draft.addedLines} / -${draft.removedLines}",
                    tone = NexoStatusTone.Neutral,
                )
            }
            Text(
                text = draft.summary,
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
            )
            if (evidence.errorCodes.isNotEmpty()) {
                Text(
                    text = "已恢复错误码：${evidence.errorCodes.joinToString(", ")}",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            if (evidence.correctionExcerpt.isNotBlank()) {
                Text(
                    text = "用户纠正：${evidence.correctionExcerpt}",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            if (evidence.verifiedTools.isNotEmpty()) {
                Text(
                    text = "已验证工具：${evidence.verifiedTools.joinToString("、")}",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
private fun SkillDiffHunkViewer(hunks: List<SkillDiffHunk>) {
    val shape = smoothShape(12.dp)
    val borderColor = MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.6f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MiuixTheme.colorScheme.surfaceContainer)
            .border(width = 0.75.dp, color = borderColor, shape = shape)
            .padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
        ) {
            hunks.forEach { hunk ->
                Text(
                    text = hunk.header,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(StatusRunning.copy(alpha = 0.10f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = StatusRunning,
                )
                hunk.lines.forEach { line ->
                    SkillDiffLineRow(line = line)
                }
            }
        }
    }
}

@Composable
private fun SkillDiffLineRow(line: SkillDiffLine) {
    val bgColor = when (line.kind) {
        DiffLineKind.ADDED -> StatusSuccess.copy(alpha = 0.14f)
        DiffLineKind.REMOVED -> StatusError.copy(alpha = 0.14f)
        DiffLineKind.CONTEXT -> Color.Transparent
    }
    val textColor = when (line.kind) {
        DiffLineKind.ADDED -> StatusSuccess
        DiffLineKind.REMOVED -> StatusError
        DiffLineKind.CONTEXT -> MiuixTheme.colorScheme.onSurface
    }
    val oldNum = line.oldLineNumber?.toString()?.padStart(3, ' ') ?: "   "
    val newNum = line.newLineNumber?.toString()?.padStart(3, ' ') ?: "   "
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bgColor)
            .padding(horizontal = 10.dp, vertical = 2.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "$oldNum $newNum",
            modifier = Modifier.widthIn(min = 52.dp),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Text(
            text = "${line.kind.prefix}${line.text}",
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            color = textColor,
        )
    }
}

@Composable
private fun SkillImmutableVersionHistorySection(
    versions: List<SkillImmutableVersion>,
    busy: Boolean,
    onRollbackVersion: ((SkillImmutableVersion) -> Unit)?,
) {
    val latestNumber = versions.maxOfOrNull(SkillImmutableVersion::version) ?: 0
    NexoSettingsCard(
        modifier = Modifier.fillMaxWidth(),
        insideMargin = PaddingValues(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "不可变版本历史",
                    style = MiuixTheme.textStyles.main,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                NexoStatusPill(
                    text = "${versions.size} 个快照",
                    tone = NexoStatusTone.Neutral,
                )
            }
            if (versions.isEmpty()) {
                Text(
                    text = "暂无不可变版本快照，首次采纳变更时将自动归档当前版本。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            } else {
                versions.forEach { version ->
                    val isCurrent = version.version == latestNumber
                    val metaLine = buildString {
                        append("SHA-256 ")
                        append(version.contentSha256.take(12))
                        version.parentVersion?.let { append(" · 基于 v").append(it) }
                        if (version.triggerKind.allowsEvolution) {
                            append(" · ").append(skillEvolutionTriggerLabel(version.triggerKind))
                        } else if (!version.evidenceRunId.isNullOrBlank()) {
                            append(" · ").append(version.evidenceRunId)
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(smoothShape(10.dp))
                            .background(MiuixTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(smoothShape(8.dp))
                                .background(
                                    if (isCurrent) MiuixTheme.colorScheme.primary.copy(alpha = 0.14f)
                                    else MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.10f),
                                )
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = "v${version.version}",
                                style = MiuixTheme.textStyles.footnote1,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isCurrent) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = if (isCurrent) "${version.title}（当前）" else version.title,
                                style = MiuixTheme.textStyles.body2,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = metaLine,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        if (!isCurrent && onRollbackVersion != null) {
                            NexoTextButton(
                                text = "一键回滚",
                                enabled = !busy,
                                minHeight = 36.dp,
                                colors = ButtonDefaults.textButtonColors(color = MiuixTheme.colorScheme.primary),
                                onClick = { onRollbackVersion(version) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SkillImmutableHistoryEntryRow(
    pendingDraftCount: Int,
    versionCount: Int,
    onClick: () -> Unit,
) {
    DetailListRow(
        title = "Diff 变更与一键回滚",
        subtitle = "待采纳提案 $pendingDraftCount 项 · SHA-256 不可变快照 $versionCount 个",
        icon = NexoIcons.History,
        tone = NexoIconTone.MEMORY,
        value = if (pendingDraftCount > 0) "查看 Diff" else "历史",
        onClick = onClick,
    )
}
