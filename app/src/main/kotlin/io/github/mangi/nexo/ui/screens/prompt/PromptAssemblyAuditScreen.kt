package io.github.mangi.nexo.ui.screens.prompt

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.History
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.prompt.promptAssemblyAuditStore
import io.github.mangi.nexo.agent.prompt.PromptBlock
import io.github.mangi.nexo.agent.prompt.PromptBlockPosition
import io.github.mangi.nexo.agent.prompt.PromptInheritance
import io.github.mangi.nexo.agent.prompt.PromptStage
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.DateFormat
import java.util.Date
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton

@Composable
internal fun PromptAssemblyAuditScreen(
    store: PromptInjectionUiStore,
    onEdit: (PromptTemplate) -> Unit,
    onBack: () -> Unit,
) {
    var rows by remember { mutableStateOf(promptAssemblyAuditStore.recent()) }
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    EntryBackHandler { onBack() }
    MiuixScaffoldPage(
        title = "本轮生效记录",
        onBack = onBack,
        actions = {
            TextButton(text = "刷新", onClick = { rows = promptAssemblyAuditStore.recent() })
        },
    ) {
        item(key = "evidence_note") {
            PromptSectionNote("记录来自提供商协议转换前的实际请求入口，保留最近 8 次运行的元数据，不保存对话正文或密钥。")
        }
        if (rows.isEmpty()) {
            item(key = "audit_empty") {
                PromptEmptyState(
                    title = "暂无生效记录",
                    summary = "开始一次普通对话、会议、子 Agent 或自动任务后，即可在这里查看实际生效的模板、位置与公开工具。",
                    icon = Icons.Rounded.History,
                )
            }
        }
        rows.forEachIndexed { index, row ->
            item(key = "audit_$index") {
                val stageTitle = PromptStage.fromWire(row.optString("stage")).title
                val modelLabel = row.optString("model").ifBlank { "未知模型" }
                val timeText = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
                    .format(Date(row.optLong("time")))
                Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 5.dp)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "$stageTitle · $modelLabel",
                            style = MiuixTheme.textStyles.body1,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "$timeText · 运行 ${row.optString("operation_id").take(12)}",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        val runScope = row.optJSONObject("scope") ?: JSONObject()
                        val scopePills = buildList {
                            runScope.optString("conversation_id").takeIf(String::isNotBlank)?.let {
                                add("会话：${store.targetTitle(PromptTarget.conversation(it))}")
                            }
                            runScope.optString("meeting_room_id").takeIf(String::isNotBlank)?.let {
                                add("会议：${store.targetTitle(PromptTarget.meeting(it))}")
                            }
                            runScope.optString("meeting_participant").takeIf(String::isNotBlank)?.let {
                                add("成员：$it")
                            }
                            runScope.optString("subagent_name").takeIf(String::isNotBlank)?.let {
                                add("子 Agent：$it")
                            }
                            runScope.optString("character_id").takeIf(String::isNotBlank)?.let {
                                add("角色：${store.targetTitle(PromptTarget.character(it))}")
                            }
                            runScope.optString("automation_id").takeIf(String::isNotBlank)?.let {
                                add("自动任务：${store.targetTitle(PromptTarget.automation(it))}")
                            }
                        }
                        if (scopePills.isNotEmpty()) {
                            PromptMetaRow(items = scopePills)
                        }
                        val fragments = jsonRows(row.optJSONArray("fragments"))
                        if (fragments.isEmpty()) {
                            Text(
                                text = "本轮没有适用的指令模板块。",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        fragments.forEachIndexed { fragIndex, fragment ->
                            if (fragIndex > 0) NexoHairlineDivider()
                            val parsedPosition = PromptBlockPosition.fromWire(fragment.optString("position"))
                            val position = if (parsedPosition == PromptBlockPosition.HISTORY_DEPTH) {
                                "${parsedPosition.label} (@${fragment.optInt("depth", PromptBlock.DEFAULT_DEPTH)})"
                            } else {
                                parsedPosition.label
                            }
                            Text(
                                text = fragment.optString("template") + " / " + fragment.optString("title").ifBlank { "未命名块" },
                                style = MiuixTheme.textStyles.body2,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "来源：" + fragment.optString("source") + " · " + fragment.optString("scope") + "\n" +
                                    position + " · " + PromptInheritance.fromWire(fragment.optString("inheritance")).title + " · " +
                                    fragment.optString("status") + " · " + fragment.optInt("content_chars") + " 字符" +
                                    if (!fragment.isNull("message_index")) " · 消息 #" + (fragment.optInt("message_index") + 1) else "",
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            store.template(fragment.optString("template_id"))?.let { template ->
                                TextButton(text = "查看当前方案", onClick = { onEdit(template) })
                            }
                        }
                        val tools = row.optJSONArray("tools") ?: JSONArray()
                        Text(
                            text = "本轮公开 ${tools.length()} 个工具" +
                                if (row.optBoolean("hosted_web_search")) "（含提供商网页搜索）" else "",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        if (tools.length() > 0) {
                            Text(
                                text = (0 until tools.length()).joinToString("、") { tools.optString(it) },
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun jsonRows(array: JSONArray?): List<JSONObject> = array?.let { values ->
    (0 until values.length()).mapNotNull { values.optJSONObject(it) }
}.orEmpty()
