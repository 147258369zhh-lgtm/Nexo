package io.github.mangi.nexo.ui.screens.prompt

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.agent.prompt.PromptIssueLevel
import io.github.mangi.nexo.agent.prompt.PromptScopeType
import io.github.mangi.nexo.agent.prompt.PromptSelfCheckProbe
import io.github.mangi.nexo.agent.prompt.PromptSelfCheckStatus
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle

internal fun LazyListScope.governanceItems(store: PromptInjectionUiStore) {
    val report = store.analyzeLibrary()
    val selfCheck = PromptSelfCheckProbe.run(PromptInjectionStore.load())
    item(key = "prompt_governance_overview") {
        SmallTitle("指令治理")
        CardMaterialMetric(
            title = "运行装配检查",
            value = when {
                report.errors.isNotEmpty() -> "${report.errors.size} 个阻断问题"
                report.warnings.isNotEmpty() -> "${report.warnings.size} 个风险提示"
                else -> "结构正常"
            },
            summary = "检查空模板、重复绑定、失效绑定、权限绕过措辞和上下文预算风险。",
            hasError = report.errors.isNotEmpty(),
            hasWarning = report.warnings.isNotEmpty(),
        )
    }
    item(key = "prompt_governance_self_check") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        SmallTitle("自检断言探针（通过 ${selfCheck.passCount}/${selfCheck.items.size}）")
        Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
            selfCheck.items.forEachIndexed { idx, check ->
                if (idx > 0) NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                DetailListRow(
                    title = check.title,
                    subtitle = check.detail,
                    icon = when (check.status) {
                        PromptSelfCheckStatus.PASS -> Icons.Rounded.CheckCircle
                        PromptSelfCheckStatus.WARN -> Icons.Rounded.WarningAmber
                        PromptSelfCheckStatus.FAIL -> Icons.Rounded.ErrorOutline
                    },
                    tone = when (check.status) {
                        PromptSelfCheckStatus.PASS -> NexoIconTone.SYSTEM
                        PromptSelfCheckStatus.WARN -> NexoIconTone.AUTOMATION
                        PromptSelfCheckStatus.FAIL -> NexoIconTone.RISK
                    },
                )
            }
        }
    }
    item(key = "prompt_governance_issues") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        SmallTitle("检查结果")
        Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
            val visible = report.issues
                .sortedBy { it.level.ordinal }
                .take(8)
            if (visible.isEmpty()) {
                DetailListRow(
                    title = "未发现结构问题",
                    subtitle = "指令将按全局、服务商、模型、角色、会话和子 Agent 等作用域逐层装配。",
                    icon = Icons.Rounded.CheckCircle,
                    tone = NexoIconTone.SYSTEM,
                )
            } else {
                visible.forEachIndexed { idx, issue ->
                    if (idx > 0) NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                    DetailListRow(
                        title = when (issue.level) {
                            PromptIssueLevel.ERROR -> "阻断"
                            PromptIssueLevel.WARNING -> "风险"
                            PromptIssueLevel.INFO -> "提示"
                        },
                        subtitle = issue.message,
                        icon = when (issue.level) {
                            PromptIssueLevel.ERROR -> Icons.Rounded.ErrorOutline
                            PromptIssueLevel.WARNING -> Icons.Rounded.WarningAmber
                            PromptIssueLevel.INFO -> Icons.Rounded.Info
                        },
                        tone = when (issue.level) {
                            PromptIssueLevel.ERROR -> NexoIconTone.RISK
                            PromptIssueLevel.WARNING -> NexoIconTone.AUTOMATION
                            PromptIssueLevel.INFO -> NexoIconTone.MODEL
                        },
                    )
                }
            }
        }
    }
    item(key = "prompt_governance_pipeline") {
        SmallTitle("装配顺序")
        PromptSectionNote(
            "固定安全与工具合同 → 全局 → 服务商 → 模型（含自动匹配模组）→ 会议室 → 角色 → 子 Agent → 自动化 → 会话 → 参与者 → 当前用户输入。" +
                "越具体的范围只能调整表达和工作重点，不能增加 Root、文件、网络或工具权限。",
        )
    }
    item(key = "prompt_governance_channels") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        SmallTitle("覆盖通道")
        Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
            val channels = listOf(
                Triple("普通对话", "会话级指令、角色指令、服务商与模型指令共同生效", Icons.Rounded.Forum to NexoIconTone.MODEL),
                Triple("会议室", "主持人与参与者可分别绑定，不混用身份", Icons.Rounded.Groups to NexoIconTone.SYSTEM),
                Triple("子 Agent", "按 Profile 继承并可追加独立指令", Icons.Rounded.SupportAgent to NexoIconTone.TOOL),
                Triple("角色与剧情", "角色卡主指令、后置规则和世界书分开记录", Icons.Rounded.Face to NexoIconTone.MEMORY),
                Triple("自动任务", "任务触发时只加载该自动化作用域指令", Icons.Rounded.Schedule to NexoIconTone.AUTOMATION),
            )
            channels.forEachIndexed { idx, (title, summary, iconPair) ->
                if (idx > 0) NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                DetailListRow(
                    title = title,
                    subtitle = summary,
                    icon = iconPair.first,
                    tone = iconPair.second,
                )
            }
        }
    }
}

@Composable
private fun CardMaterialMetric(
    title: String,
    value: String,
    summary: String,
    hasError: Boolean,
    hasWarning: Boolean,
) {
    val colors = MiuixTheme.colorScheme
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold)
            Text(
                value,
                style = MiuixTheme.textStyles.title3,
                color = when {
                    hasError -> StatusError
                    hasWarning -> StatusWarning
                    else -> colors.onSurface
                },
                fontWeight = FontWeight.SemiBold,
            )
            Text(summary, style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
        }
    }
}

internal fun LazyListScope.bindingOverviewItems(
    store: PromptInjectionUiStore,
    onOpenTargets: (PromptScopeType) -> Unit,
    onOpenGlobal: () -> Unit,
) {
    item(key = "binding_overview") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 6.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.prompt_injection_bindings_overview, store.boundScopeCount()),
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.prompt_injection_bindings_note),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
    item(key = "binding_priority") {
        Column {
            SmallTitle(stringResource(R.string.prompt_injection_priority_title))
            PromptSectionNote("全局 → 服务商 → 模型（含自动匹配模组）→ 会议 → 角色 → 子 Agent → 自动任务 → 会话 → 成员/主持。相同指令模板仅注入一次；具体范围优先分配完整指令块预算。")
        }
    }
    item(key = "binding_global") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        Column {
            SmallTitle(stringResource(R.string.prompt_injection_global))
            Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
                DetailListRow(
                    title = stringResource(R.string.prompt_injection_global),
                    subtitle = stringResource(R.string.prompt_injection_global_summary),
                    icon = Icons.Rounded.Public,
                    tone = NexoIconTone.SYSTEM,
                    value = store.bindingFor(PromptTarget.GLOBAL)?.let { binding ->
                        store.template(binding.templateId)?.name
                            ?: stringResource(R.string.prompt_injection_missing_template)
                    } ?: stringResource(R.string.prompt_injection_unbound),
                    onClick = onOpenGlobal,
                )
            }
        }
    }
    val editableScopes = listOf(
        PromptScopeType.PROVIDER,
        PromptScopeType.MODEL,
        PromptScopeType.CONVERSATION,
        PromptScopeType.SUBAGENT,
        PromptScopeType.MEETING,
        PromptScopeType.MEETING_PARTICIPANT,
        PromptScopeType.CHARACTER,
        PromptScopeType.AUTOMATION,
    )
    item(key = "binding_scopes") {
        val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
        Column {
            SmallTitle(stringResource(R.string.prompt_injection_scope_targets))
            Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 4.dp)) {
                editableScopes.forEachIndexed { idx, type ->
                    if (idx > 0) NexoHairlineDivider(startInset = 56.dp, endInset = 14.dp)
                    val targets = store.targets(type)
                    val bound = targets.count { store.bindingFor(it.target) != null }
                    DetailListRow(
                        title = type.titleText(),
                        subtitle = when (type) {
                            PromptScopeType.PROVIDER -> "作用于该服务商下的全部模型，优先级介于全局与单模型之间。"
                            PromptScopeType.MODEL -> stringResource(R.string.prompt_injection_scope_model_summary)
                            PromptScopeType.CONVERSATION -> stringResource(R.string.prompt_injection_scope_conversation_summary)
                            PromptScopeType.SUBAGENT -> stringResource(R.string.prompt_injection_scope_subagent_summary)
                            PromptScopeType.MEETING -> stringResource(R.string.prompt_injection_scope_meeting_summary)
                            PromptScopeType.MEETING_PARTICIPANT -> stringResource(R.string.prompt_injection_scope_participant_summary)
                            PromptScopeType.CHARACTER, PromptScopeType.AUTOMATION ->
                                stringResource(R.string.prompt_injection_targets_note)
                            else -> ""
                        },
                        icon = type.icon(),
                        tone = type.iconTone(),
                        value = stringResource(R.string.prompt_injection_scope_count, targets.size, bound),
                        onClick = { onOpenTargets(type) },
                    )
                }
            }
        }
    }
}
