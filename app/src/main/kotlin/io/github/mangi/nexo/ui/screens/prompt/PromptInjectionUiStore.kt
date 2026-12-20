package io.github.mangi.nexo.ui.screens.prompt

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.nexo.agent.prompt.DraftEstimate
import io.github.mangi.nexo.agent.prompt.PromptAnalysisReport
import io.github.mangi.nexo.agent.prompt.PromptConflictAnalyzer
import io.github.mangi.nexo.agent.prompt.PromptInheritance
import io.github.mangi.nexo.agent.prompt.PromptInjectionConfig
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.agent.prompt.PromptScopeType
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.agent.prompt.promptWirePreviewBuilder
import io.github.mangi.nexo.application.prompt.PromptScopeReads
import io.github.mangi.nexo.application.prompt.PromptScopeSnapshot
import io.github.mangi.nexo.data.model.ProviderSetting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Read/write facade for the prompt library UI.
 *
 * Scope data is loaded read-only through [PromptScopeReads]. Writes go through
 * [PromptInjectionStore], which remains the single source of truth for runtime resolution.
 */
internal class PromptInjectionUiStore(context: Context) {
    private val appContext = context.applicationContext
    var composerPreview by mutableStateOf<DraftEstimate?>(null)
        private set

    suspend fun previewDraft(draft: PromptTemplate) {
        composerPreview = promptWirePreviewBuilder.estimate(providers, draft)
    }

    private var snapshot by mutableStateOf(PromptScopeSnapshot())
    val config: PromptInjectionConfig get() = snapshot.config
    val providers: List<ProviderSetting> get() = snapshot.providers
    var loading by mutableStateOf(true)
        private set
    var status by mutableStateOf<String?>(null)
        private set
    var validationError by mutableStateOf<String?>(null)
        private set

    suspend fun refresh() {
        loading = true
        snapshot = PromptScopeReads.loadSnapshot(appContext)
        loading = false
    }

    suspend fun saveTemplate(template: PromptTemplate): Boolean {
        val report = PromptConflictAnalyzer.analyzeTemplate(template)
        validationError = report.errors.joinToString("\n") { it.message }.takeIf(String::isNotBlank)
        if (!report.canSave) {
            status = validationError
            return false
        }
        return mutate {
            PromptInjectionStore.saveTemplate(template)
        }.also { succeeded ->
            if (succeeded) {
                status = report.warnings.firstOrNull()?.message
                    ?: report.issues.firstOrNull()?.message
            }
        }
    }

    suspend fun deleteTemplate(templateId: String): Boolean = mutate {
        PromptInjectionStore.deleteTemplate(templateId)
    }

    suspend fun bind(templateId: String, target: PromptTarget, inheritance: PromptInheritance = PromptInheritance.APPEND): Boolean = mutate {
        PromptInjectionStore.bind(templateId, target, inheritance)
    }

    suspend fun unbind(target: PromptTarget): Boolean = mutate {
        PromptInjectionStore.unbind(target)
    }

    suspend fun replaceConfig(next: PromptInjectionConfig): Boolean {
        val report = PromptConflictAnalyzer.analyzeConfig(next)
        validationError = report.errors.joinToString("\n") { it.message }.takeIf(String::isNotBlank)
        if (!report.canSave) {
            status = validationError
            return false
        }
        return mutate {
            PromptInjectionStore.replace(next)
        }.also { succeeded ->
            if (succeeded) status = report.warnings.firstOrNull()?.message
        }
    }

    fun report(message: String?) {
        status = message
    }

    fun analyzeTemplate(template: PromptTemplate): PromptAnalysisReport =
        PromptConflictAnalyzer.analyzeTemplate(template)

    fun analyzeLibrary(): PromptAnalysisReport = PromptConflictAnalyzer.analyzeConfig(config)

    fun template(id: String?) = snapshot.template(id)
    fun bindingsFor(templateId: String) = snapshot.bindingsFor(templateId)
    fun bindingFor(target: PromptTarget) = snapshot.bindingFor(target)
    fun boundScopeCount() = snapshot.boundScopeCount()
    fun enabledCharacterCount() = snapshot.enabledCharacterCount()
    fun targets(type: PromptScopeType) = snapshot.targets(type)
    fun targetTitle(target: PromptTarget) = snapshot.targetTitle(target)
    fun targetDetail(target: PromptTarget) = snapshot.targetDetail(target)

    private suspend fun mutate(operation: () -> Boolean): Boolean {
        val succeeded = withContext(Dispatchers.IO) {
            runCatching(operation).getOrDefault(false)
        }
        if (succeeded) {
            val updated = withContext(Dispatchers.IO) {
                runCatching { PromptInjectionStore.load() }.getOrDefault(config)
            }
            snapshot = snapshot.copy(config = updated)
        }
        return succeeded
    }
}
