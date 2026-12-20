package io.github.mangi.nexo.ui.screens.skills

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.skill.SkillEvolution
import io.github.mangi.nexo.agent.skill.SkillEvolutionOverviewItem
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoGlassIconButton
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.components.NexoWindowListPopup
import io.github.mangi.nexo.ui.components.StatusRunning
import io.github.mangi.nexo.ui.components.nexoGlassDropdownColors
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDiffDraft
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Text

@Composable
internal fun SkillWorkshopPendingDiffBadge(pendingCount: Int) {
    if (pendingCount <= 0) return
    Row(
        modifier = Modifier
            .clip(smoothShape(999.dp))
            .background(StatusRunning.copy(alpha = 0.14f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            imageVector = NexoIcons.AutoAwesome,
            contentDescription = null,
            modifier = Modifier.size(11.dp),
            tint = StatusRunning,
        )
        Text(
            text = if (pendingCount > 1) "$pendingCount 项提案" else "待审提案",
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = StatusRunning,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun LazyListScope.skillWorkshopPendingDiffsSection(
    drafts: List<SkillEvolutionDiffDraft>,
    onOpenDraft: (SkillEvolutionDiffDraft) -> Unit,
) {
    if (drafts.isEmpty()) return
    item("skill-workshop:pending-diffs-header") {
        NexoSettingsSmallTitle("待审 Skill 进化提案 · ${drafts.size}")
    }
    item("skill-workshop:pending-diffs-card") {
        NexoSettingsGroup {
            drafts.forEachIndexed { index, draft ->
                if (index > 0) NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
                SkillEvolutionPendingDraftRow(
                    draft = draft,
                    onClick = { onOpenDraft(draft) },
                )
            }
        }
    }
}

internal fun filterEvolvedInstalledSkills(
    tracked: List<SkillEvolutionOverviewItem>,
    recipeIds: Set<String>,
): List<SkillEvolutionOverviewItem> = tracked.filter { item ->
    item.skillId !in recipeIds && (item.versions.isNotEmpty() || item.pendingDraftCount > 0)
}

internal fun LazyListScope.skillEvolvedInstalledSection(
    items: List<SkillEvolutionOverviewItem>,
    onOpenHistory: (SkillEvolutionOverviewItem) -> Unit,
) {
    if (items.isEmpty()) return
    item("evolved-installed:header") {
        NexoSettingsSmallTitle("已进化用户 / GitHub Skill · ${items.size}")
    }
    item("evolved-installed:card") {
        NexoSettingsGroup {
            items.forEachIndexed { index, item ->
                if (index > 0) NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
                val statusBits = buildList {
                    add(if (item.source == "user") "已安装 Skill" else "历史存档")
                    if (item.versions.isNotEmpty()) add("${item.versions.size} 个不可变版本")
                    if (item.pendingDraftCount > 0) add("${item.pendingDraftCount} 项待审 Diff")
                }
                DetailListRow(
                    title = item.title.ifBlank { item.skillId },
                    subtitle = statusBits.joinToString(" · "),
                    preview = item.description.takeIf(String::isNotBlank),
                    icon = NexoIcons.History,
                    tone = NexoIconTone.MEMORY,
                    value = if (item.latestVersion > 0) "v${item.latestVersion}" else "待采纳",
                    onClick = { onOpenHistory(item) },
                )
            }
        }
    }
}

@Composable
internal fun CapabilitySkillWorkshopOverlays(state: CapabilitySkillWorkshopState) {
    val skillState = state.store.skillsState
    val replacement = skillState.replacement
    val notice = state.notice
    val storeNotice = skillState.notice
    state.diffSheetTarget?.let { (targetId, targetTitle) ->
        SkillEvolutionDiffSheet(
            show = true,
            skillTitle = targetTitle,
            draft = state.diffSheetDraft,
            versions = state.diffSheetVersions,
            busy = state.diffBusy,
            onAdoptDraft = { draft ->
                if (state.diffBusy) return@SkillEvolutionDiffSheet
                state.diffBusy = true
                state.scope.launch {
                    val res = SkillEvolution.adoptDiffDraft(state.context, draft.draftId)
                    state.notice = (if (res.ok) "已采纳 Skill 进化" else "无法采纳变更") to res.message
                    if (res.ok) state.diffSheetDraft = null
                    state.diffRefresh++
                    state.refresh()
                    state.diffBusy = false
                }
            },
            onDismissDraft = { draft ->
                if (state.diffBusy) return@SkillEvolutionDiffSheet
                val res = SkillEvolution.dismissDiffDraft(state.context, draft.draftId)
                state.notice = "已忽略提案" to res.message
                state.diffSheetDraft = null
                state.diffRefresh++
            },
            onRollbackVersion = { ver ->
                if (state.diffBusy) return@SkillEvolutionDiffSheet
                state.diffBusy = true
                state.scope.launch {
                    val res = SkillEvolution.rollbackImmutableVersion(state.context, targetId, ver.version)
                    state.notice = (if (res.ok) "已回滚不可变版本" else "无法回滚版本") to res.message
                    state.diffRefresh++
                    state.refresh()
                    state.diffBusy = false
                }
            },
            onDismissRequest = state::closeEvolutionSheet,
        )
    }
    when {
        replacement != null -> NexoWindowDialog(show = true, title = "替换已安装的 Skill？", summary = replacement.name,
            onDismissRequest = state.store::cancelSkillZipReplacement) {
            MiuixDialogActions("替换", confirmEnabled = !state.busy, onCancel = state.store::cancelSkillZipReplacement,
                onConfirm = state.store::confirmSkillZipReplacement)
        }
        notice != null -> NexoWindowDialog(show = true, title = notice.first, summary = notice.second,
            onDismissRequest = { state.notice = null }) {
            NexoTextButton("确定", onClick = { state.notice = null })
        }
        storeNotice != null -> NexoWindowDialog(show = true, title = storeNotice.title, summary = storeNotice.message,
            onDismissRequest = state.store::dismissSkillNotice) {
            NexoTextButton("确定", onClick = state.store::dismissSkillNotice)
        }
    }
}

@Composable
internal fun WorkshopMenu(label: String, enabled: Boolean, items: List<DropdownItem>) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.padding(end = 6.dp)) {
        val content: @Composable () -> Unit = {
            Icon(NexoIcons.MoreHoriz, contentDescription = label, modifier = Modifier.size(22.dp))
        }
        if (LocalNexoDesignTokens.current.skin.isGlass) {
            NexoGlassIconButton(onClick = { expanded = true }, enabled = enabled, selected = expanded, size = 44.dp) { content() }
        } else {
            NexoIconButton(
                onClick = { expanded = true },
                enabled = enabled,
                holdDownState = expanded,
                minWidth = 44.dp,
                minHeight = 44.dp,
                content = content,
            )
        }
        val colors = nexoGlassDropdownColors()
        NexoWindowListPopup(
            show = expanded,
            alignment = PopupPositionProvider.Align.End,
            enableWindowDim = false,
            onDismissRequest = { expanded = false },
        ) {
            ListPopupColumn {
                items.forEachIndexed { index, item ->
                    DropdownImpl(
                        item = item,
                        optionSize = items.size,
                        isSelected = false,
                        index = index,
                        dropdownColors = colors,
                        enabled = item.enabled && enabled,
                        onSelectedIndexChange = {
                            expanded = false
                            item.onClick?.invoke()
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun WorkshopProgress() {
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { InfiniteProgressIndicator() }
}

internal fun workshopDateLabel(timestamp: Long): String = DateFormat.getDateInstance().format(Date(timestamp))
internal fun workshopVersion(value: String): String = if (value.firstOrNull()?.isDigit() == true) "v$value" else value
