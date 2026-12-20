package io.github.mangi.nexo.ui.app

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.nexo.R
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.agent.memory.CoreProfileDocument
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.ui.model.AgentMemoryUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 记忆页的读取、编辑与保存状态；与会话和 Agent run 无共享状态。 */
internal class AgentMemoryStore(
    context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    var memoryState by mutableStateOf(AgentMemoryUiState())
        private set
    private var loadGeneration = 0L

    fun refreshMemory() {
        if (memoryState.isSaving || memoryState.hasUnsavedChanges) return
        loadScope(memoryState.selectedScope, refreshCatalog = true)
    }

    fun selectScope(scope: AgentMemoryScope) {
        if (memoryState.isSaving || memoryState.isLoading) return
        if (scope == memoryState.selectedScope) return
        if (memoryState.hasUnsavedChanges) {
            memoryState = memoryState.copy(notice = appContext.getString(R.string.memory_scope_unsaved))
            return
        }
        loadScope(scope)
    }

    private var cachedCatalog: io.github.mangi.nexo.data.repository.MemoryManagementTargets? = null

    private fun loadScope(selectedScope: AgentMemoryScope, refreshCatalog: Boolean = false) {
        val previousCatalog = cachedCatalog.takeUnless { refreshCatalog }
        val generation = ++loadGeneration
        memoryState = memoryState.copy(isLoading = true, notice = null)
        scope.launch(Dispatchers.IO) {
            runCatching {
                val snapshot = CoreProfileDocument.open(appContext, selectedScope)
                val enabled = try { AgentMemoryRepository.isEnabled() }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        AndroidAgentLogger.warn("Memory enabled setting unavailable: type=${failure.safeLogType()}")
                        memoryState.enabled
                    }
                val catalog = previousCatalog ?: io.github.mangi.nexo.data.repository.MemoryManagementCatalog.load(appContext)
                // A model credential/configuration failure must not make local documents unreadable.
                val contextWindow = try { RuntimeConfigRepository.currentRuntimeConfig()?.contextWindow }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                LoadedMemory(snapshot, enabled, catalog,
                    io.github.zhh_lgtm.nexo.memory.TaskMemorySelector.coreBudget(contextWindow),
                    io.github.zhh_lgtm.nexo.memory.TaskMemorySelector.budget(contextWindow))
            }.fold(
                onSuccess = { loaded ->
                    withContext(Dispatchers.Main) {
                        if (generation != loadGeneration) return@withContext
                        cachedCatalog = loaded.catalog.takeIf { it.unavailableSources.isEmpty() }
                        memoryState = AgentMemoryUiState(
                            enabled = loaded.enabled,
                            isLoading = false,
                            draft = loaded.snapshot.content,
                            savedContent = loaded.snapshot.content,
                            savedRevision = loaded.snapshot.revision,
                            draftBytes = loaded.snapshot.byteSize,
                            coreBudgetChars = loaded.coreBudget,
                            totalBudgetChars = loaded.totalBudget,
                            scopes = (loaded.catalog.scopes + selectedScope).distinctBy { it.key },
                            scopeNames = loaded.catalog.names,
                            characters = loaded.catalog.characters,
                            selectedScope = selectedScope,
                            notice = loaded.catalog.unavailableSources.takeIf { it.isNotEmpty() }
                                ?.let { "部分分类暂不可用：${it.joinToString("、")}；已保留可读取的记忆" },
                        )
                    }
                },
                onFailure = { throwable ->
                    AndroidAgentLogger.warnThrottled("agent_memory_ui_load_failed") {
                        "Agent memory UI load failed: type=${throwable.safeLogType()}"
                    }
                    withContext(Dispatchers.Main) {
                        if (generation != loadGeneration) return@withContext
                        memoryState = memoryState.copy(
                            isLoading = false,
                            notice = appContext.getString(R.string.state_ui_failed_to_read_memory_please_try_again_later_caeaa6),
                        )
                    }
                },
            )
        }
    }

    private data class LoadedMemory(
        val snapshot: io.github.mangi.nexo.data.repository.AgentMemorySnapshot,
        val enabled: Boolean,
        val catalog: io.github.mangi.nexo.data.repository.MemoryManagementTargets,
        val coreBudget: Int,
        val totalBudget: Int,
    )

    fun updateMemoryDraft(content: String) {
        memoryState = memoryState.copy(
            draft = content,
            draftBytes = content.toByteArray(Charsets.UTF_8).size,
            notice = null,
        )
    }

    fun setMemoryEnabled(enabled: Boolean) {
        scope.launch(Dispatchers.IO) {
            runCatching { AgentMemoryRepository.setEnabled(enabled) }
                .fold(
                    onSuccess = {
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(enabled = enabled, notice = null)
                        }
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("agent_memory_toggle_failed") {
                            "Agent memory setting update failed: type=${throwable.safeLogType()}"
                        }
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(notice = appContext.getString(R.string.state_ui_memory_switch_failed_to_save_83b5d6))
                        }
                    },
                )
        }
    }

    fun saveMemory() {
        if (!memoryState.canSave) return
        val target = memoryState.draft
        val selectedScope = memoryState.selectedScope
        val revision = memoryState.savedRevision
        memoryState = memoryState.copy(isSaving = true, notice = null)
        scope.launch(Dispatchers.IO) {
            runCatching { replaceIfCurrent(selectedScope, target, revision) }
                .fold(
                    onSuccess = { snapshot ->
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(
                                isSaving = false,
                                savedContent = snapshot.content,
                                savedRevision = snapshot.revision,
                                draft = if (memoryState.draft == target) {
                                    snapshot.content
                                } else {
                                    memoryState.draft
                                },
                                draftBytes = memoryState.draft.toByteArray(Charsets.UTF_8).size,
                                notice = appContext.getString(R.string.state_ui_memory_saved_a2c61c),
                            )
                        }
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("agent_memory_ui_save_failed") {
                            "Agent memory UI save failed: type=${throwable.safeLogType()}"
                        }
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(
                                isSaving = false,
                                notice = throwable.message ?: appContext.getString(R.string.state_ui_memory_save_failed_1f501e),
                            )
                        }
                    },
                )
        }
    }

    fun clearMemory() {
        if (memoryState.isSaving || memoryState.isLoading) return
        val selectedScope = memoryState.selectedScope
        val revision = memoryState.savedRevision
        memoryState = memoryState.copy(isSaving = true, notice = null)
        scope.launch(Dispatchers.IO) {
            runCatching { replaceIfCurrent(selectedScope, "", revision) }
                .fold(
                    onSuccess = { snapshot ->
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(
                                isSaving = false,
                                draft = snapshot.content,
                                savedContent = snapshot.content,
                                savedRevision = snapshot.revision,
                                draftBytes = snapshot.content.toByteArray(Charsets.UTF_8).size,
                                notice = appContext.getString(R.string.state_ui_memory_cleared_b415bb),
                            )
                        }
                    },
                    onFailure = { throwable ->
                        AndroidAgentLogger.warnThrottled("agent_memory_ui_clear_failed") {
                            "Agent memory UI clear failed: type=${throwable.safeLogType()}"
                        }
                        withContext(Dispatchers.Main) {
                            memoryState = memoryState.copy(
                                isSaving = false,
                                notice = throwable.message ?: appContext.getString(R.string.state_ui_memory_clearing_failed_7f0aba),
                            )
                        }
                    },
                )
        }
    }

    fun dismissMemoryNotice() {
        memoryState = memoryState.copy(notice = null)
    }

    private suspend fun replaceIfCurrent(scope: AgentMemoryScope, content: String, revision: String) =
        CoreProfileDocument.save(appContext, scope, content, revision)
}
