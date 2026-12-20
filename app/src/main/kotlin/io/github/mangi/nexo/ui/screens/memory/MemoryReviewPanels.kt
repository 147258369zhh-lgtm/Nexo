package io.github.mangi.nexo.ui.screens.memory

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.memory.MemoryEntry
import io.github.mangi.nexo.agent.memory.MemoryPromptUsage
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.agent.memory.MemoryUsageReceipt
import io.github.mangi.nexo.agent.skill.SkillEvolution
import io.github.mangi.nexo.agent.skill.SkillRecipe
import io.github.mangi.nexo.ui.components.DetailListRow
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.screens.skills.skillRecipeState
import io.github.mangi.nexo.ui.screens.skills.skillScopeLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent

@Composable
internal fun MemoryVersionAndUsage(entry: MemoryEntry, repository: MemoryReviewRepository, context: Context, onOpenUsage: () -> Unit) {
    val loaded by produceState<Result<Pair<List<MemoryEntry>, MemoryUsageReceipt?>>?>(null, entry.id, entry.updatedAt) {
        value = memoryRead {
            repository.versions(entry.id) to MemoryPromptUsage.recent(context, entry.id).firstOrNull { it.included }
        }
    }
    val result = loaded
    val data = result?.getOrNull()
    BasicComponent(title = "版本与最近提交", summary = when {
        result?.isFailure == true -> "记录暂不可读"
        data == null -> "正在读取…"
        else -> (data.second?.let { "${memoryDate(it.submittedAt)} · ${it.model}" } ?: "没有已确认提交的记录") +
            "\n当前版本：${entry.updatedAt}"
    }, onClick = onOpenUsage)
    data?.first?.forEach { older ->
        BasicComponent(title = "旧版本 · ${memoryDate(older.createdAt)}", summary = "${older.content}\n来源：${older.source}")
    }
}

@Composable
internal fun MemoryUsagePanel(context: Context, entryId: String?, entries: List<MemoryEntry>, names: Map<String, String>, onClear: () -> Unit) {
    var refresh by remember { mutableIntStateOf(0) }
    val loaded by produceState<Result<List<MemoryUsageReceipt>>?>(null, entryId, refresh) {
        value = null
        value = memoryRead { MemoryPromptUsage.recent(context, entryId) }
    }
    val result = loaded
    val byId = remember(entries) { entries.associateBy { it.id } }
    Column {
        NexoSettingsSmallTitle("实际请求记录")
        BasicComponent(title = "仅记录可核验的模型请求", summary = "已提交表示完整记忆出现在获得回复的模型请求中，不代表模型采纳。未装入表示已选中，但未完整进入该请求。失败请求、本地推理和自定义请求体暂不计入。", onClick = { refresh++ })
        if (entryId != null) NexoTextButton("查看所有记忆记录", onClick = onClear)
        if (result == null || result.isFailure || result.getOrNull().isNullOrEmpty()) {
            ListEmptyState(title = when { result == null -> "正在读取…"; result.isFailure -> "使用记录读取失败"; else -> "暂无记录" },
                summary = "完成一次符合范围的模型调用后，可在这里查看。", icon = NexoIcons.History)
            if (result?.isFailure == true) NexoTextButton("重试", onClick = { refresh++ })
        }
        result?.getOrNull().orEmpty().groupBy { it.operationId to it.model }.forEach { (run, rows) ->
            NexoSettingsCard(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                BasicComponent(title = run.second, summary = "${memoryDate(rows.first().submittedAt)}\n运行 ${run.first}")
                rows.forEach { receipt ->
                    val name = byId[receipt.entryId]?.topic ?: if (receipt.sourceKind == "document") "旧记忆文档片段" else "历史条目（不可预览）"
                    DetailListRow(title = name, subtitle = "${memoryScopeName(receipt.scope, names)} · 版本 ${receipt.version.ifBlank { "未知" }}",
                        icon = NexoIcons.History, value = if (receipt.included) "已提交" else "未装入", tone = NexoIconTone.MEMORY)
                }
            }
        }
    }
}

@Composable
internal fun MemoryLearningDrafts(context: Context, onOpen: (SkillRecipe) -> Unit) {
    val drafts by remember(context) { SkillEvolution.observeDrafts(context).map { Result.success(it) }.catch { emit(Result.failure(it)) } }.collectAsStateWithLifecycle(initialValue = null)
    Column(Modifier.fillMaxWidth()) {
        NexoSettingsSmallTitle("待审阅的学习草稿")
        BasicComponent(title = "从会话整理做法", summary = "完成一轮使用工具的任务后，说「把上面的做法总结成 Skill」。审阅后才发布，不会自动执行或更改权限。")
        val list = drafts?.getOrNull()
        if (list == null || list.isEmpty()) ListEmptyState(title = if (drafts?.isFailure == true) "学习草稿读取失败" else if (list == null) "正在读取…" else "暂无学习草稿",
            summary = "也可以说「生成 Skill：用途和步骤」。正式 Skill 由能力中心管理。", icon = NexoIcons.AutoAwesome)
        list.orEmpty().forEach { recipe ->
            DetailListRow(recipe.title, "${skillRecipeState(recipe.state)} · ${skillScopeLabel(recipe.scope)}", NexoIcons.AutoAwesome,
                preview = recipe.description, onClick = { onOpen(recipe) })
        }
    }
}

private suspend fun <T> memoryRead(body: suspend () -> T): Result<T> = try {
    Result.success(withContext(Dispatchers.IO) { body() })
} catch (cancelled: CancellationException) { throw cancelled }
catch (problem: Exception) { Result.failure(problem) }
