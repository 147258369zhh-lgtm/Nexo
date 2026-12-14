package io.github.mangi.nexo.ui.screens.subagent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.overlay.toolDisplayName
import io.github.mangi.nexo.agent.subagent.SubagentProfile
import io.github.mangi.nexo.agent.subagent.SubagentRoleAuthoring
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoInteractiveRow
import io.github.mangi.nexo.ui.components.NexoUiMetrics
import io.github.mangi.nexo.ui.components.ToolChip
import io.github.mangi.nexo.ui.components.UnifiedCollapsedModelPickerContent
import io.github.mangi.nexo.ui.components.UnifiedModelPickerCatalog
import io.github.mangi.nexo.ui.components.UnifiedModelSpecialOption
import io.github.mangi.nexo.ui.model.AgentModelPickerUiState
import io.github.mangi.nexo.ui.pages.providers.TagChip
import io.github.mangi.nexo.ui.pages.providers.TagChipTone
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoInputField as InputField
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton

@Composable
internal fun SubagentModelPickerContent(
    pickerState: AgentModelPickerUiState,
    selectedProviderId: String?,
    selectedSecondaryModelId: String?,
    primaryModelName: String?,
    candidateRoutingEnabled: Boolean,
    inheritTitle: String = "跟随主模型",
    onSelectModel: (providerId: String?, modelId: String?) -> Unit,
) {
    val unifiedGroups = remember(pickerState.providerGroups) {
        UnifiedModelPickerCatalog.fromAgentPickerGroups(pickerState.providerGroups)
    }
    val density = LocalDensity.current
    val sheetHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.72f

    UnifiedCollapsedModelPickerContent(
        groups = unifiedGroups,
        selectedProviderId = selectedProviderId,
        selectedModelId = selectedSecondaryModelId,
        topNotice = if (candidateRoutingEnabled) {
            "已开启候选路由：当前模型不满足「子 Agent」用途或能力要求时改用候选模型。"
        } else {
            null
        },
        specialOption = UnifiedModelSpecialOption(
            title = inheritTitle,
            subtitle = primaryModelName?.let { "当前主模型：$it" } ?: "默认继承会话正在使用的模型",
            selected = selectedSecondaryModelId.isNullOrBlank(),
            onClick = { onSelectModel(null, null) },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(sheetHeight)
            .navigationBarsPadding(),
        onSelect = { item -> onSelectModel(item.providerId, item.id) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubagentProfileDetailContent(
    profile: SubagentProfile,
    iconSpec: SubagentIconSpec = SubagentIconCatalog.resolve(profile),
    selectedTab: Int,
    modelSummary: String,
    effortOptions: List<ReasoningEffort?>,
    effortLabels: List<String>,
    selectedEffortIndex: Int,
    toolPolicySummary: String,
    contextBudgetOptions: List<Int?>,
    contextBudgetLabels: List<String>,
    selectedContextBudgetIndex: Int,
    toolCallBudgetOptions: List<Int?>,
    toolCallBudgetLabels: List<String>,
    selectedToolCallBudgetIndex: Int,
    candidateRoutingEnabled: Boolean,
    onConfigureModel: () -> Unit,
    onConfigureTools: () -> Unit,
    onSelectEffort: (ReasoningEffort?) -> Unit,
    onSelectContextBudget: (Int?) -> Unit,
    onSelectToolCallBudget: (Int?) -> Unit,
    onCandidateRoutingChange: (Boolean) -> Unit,
    onEdit: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val roleSections = remember(profile.roleInstruction) {
        SubagentRoleAuthoring.parseRoleInstruction(profile.roleInstruction)
    }
    val contextLabel = contextBudgetLabels.getOrElse(selectedContextBudgetIndex) { "跟随模型窗口" }
    val toolCallLabel = toolCallBudgetLabels.getOrElse(selectedToolCallBudgetIndex) { "跟随默认" }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 24.dp),
    ) {
        Card(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .padding(top = 8.dp, bottom = 12.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    NexoIconTile(
                        icon = iconSpec.icon,
                        tone = iconSpec.tone,
                        size = 44.dp,
                        glyphSize = 22.dp,
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = profile.displayName,
                            style = MiuixTheme.textStyles.title3,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = profile.summary,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TagChip(
                        text = if (profile.builtin) "内置角色" else "自定义角色",
                        tone = TagChipTone.Emphasized,
                    )
                    TagChip(contextLabel)
                    TagChip("单次最多 $toolCallLabel")
                }
            }
        }

        if (selectedTab == 0) {
            SmallTitle("运行配置")
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(bottom = NexoUiMetrics.groupGap),
            ) {
                ArrowPreference(
                    title = "独立模型",
                    summary = modelSummary,
                    onClick = onConfigureModel,
                )
                SwitchPreference(
                    title = "模型备用池路由",
                    summary = "按「子 Agent」用途从模型备用池选模，无合格候选时回退默认模型",
                    checked = candidateRoutingEnabled,
                    onCheckedChange = onCandidateRoutingChange,
                )
                if (effortOptions.size > 1) {
                    OverlayDropdownPreference(
                        title = "思考强度",
                        items = effortLabels,
                        selectedIndex = selectedEffortIndex,
                        onSelectedIndexChange = { index ->
                            onSelectEffort(effortOptions.getOrNull(index))
                        },
                    )
                }
                OverlayDropdownPreference(
                    title = "上下文预算",
                    items = contextBudgetLabels,
                    selectedIndex = selectedContextBudgetIndex,
                    onSelectedIndexChange = { index ->
                        onSelectContextBudget(contextBudgetOptions.getOrNull(index))
                    },
                )
                OverlayDropdownPreference(
                    title = "工具调用上限",
                    items = toolCallBudgetLabels,
                    selectedIndex = selectedToolCallBudgetIndex,
                    onSelectedIndexChange = { index ->
                        onSelectToolCallBudget(toolCallBudgetOptions.getOrNull(index))
                    },
                )
            }
        }

        if (selectedTab == 1) {
            val roleBlocks = remember(profile, roleSections) {
                buildList {
                    if (profile.whenToUse.isNotBlank()) add("何时派发" to profile.whenToUse)
                    if (!profile.builtin && roleSections.description.isNotBlank()) add("角色简介" to roleSections.description)
                    if (roleSections.responsibilities.isNotBlank()) add("职责范围" to roleSections.responsibilities)
                    if (roleSections.workflow.isNotBlank()) add("工作流程" to roleSections.workflow)
                    if (roleSections.outputContract.isNotBlank()) add("输出要求" to roleSections.outputContract)
                    if (roleSections.failurePolicy.isNotBlank()) add("失败与边界" to roleSections.failurePolicy)
                    if (roleSections.additionalInstructions.isNotBlank()) add("补充指令" to roleSections.additionalInstructions)
                    if (isEmpty() && profile.roleInstruction.isNotBlank()) {
                        add("执行规则" to profile.roleInstruction)
                    }
                }
            }
            SmallTitle("角色与边界")
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(bottom = NexoUiMetrics.groupGap),
            ) {
                roleBlocks.forEachIndexed { index, (label, value) ->
                    if (index > 0) {
                        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    }
                    SubagentRoleBlock(
                        label = label,
                        value = value,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    )
                }
            }
        }

        if (selectedTab == 2) {
            SmallTitle("工具能力")
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(bottom = NexoUiMetrics.groupGap),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    NexoIconTile(
                        icon = Icons.Rounded.VerifiedUser,
                        tone = NexoIconTone.TOOL,
                        size = 38.dp,
                        glyphSize = 20.dp,
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "权限策略",
                            style = MiuixTheme.textStyles.body2,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = toolPolicySummary,
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(
                        text = "管理",
                        onClick = onConfigureTools,
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                    )
                }
                if (profile.toolHighlights.isNotEmpty()) {
                    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    FlowRow(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        profile.toolHighlights.forEach { toolName ->
                            ToolChip(toolDisplayName(context.resources, toolName))
                        }
                    }
                }
            }

            val manageActions = buildList {
                if (onEdit != null) {
                    add(
                        NexoDialogActionSpec(
                            text = "编辑角色",
                            onClick = onEdit,
                            primary = true,
                        ),
                    )
                }
                if (onDelete != null) {
                    add(
                        NexoDialogActionSpec(
                            text = "删除 Agent",
                            onClick = onDelete,
                            destructive = true,
                        ),
                    )
                }
            }
            if (manageActions.isNotEmpty()) {
                SmallTitle("管理")
                NexoEqualButtonRow(
                    actions = manageActions,
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .padding(bottom = NexoUiMetrics.groupGap),
                )
            }
        }
    }
}

@Composable
private fun SubagentRoleBlock(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    if (value.isBlank()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.onSurface,
        )
        Text(
            text = value,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}
