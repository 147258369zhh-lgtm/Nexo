package io.github.mangi.nexo.ui.screens.prompt

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.nexo.agent.prompt.PromptInjectionConfig
import io.github.mangi.nexo.agent.prompt.PromptInjectionStore
import io.github.mangi.nexo.agent.prompt.PromptAnalysisReport
import io.github.mangi.nexo.agent.prompt.PromptConflictAnalyzer
import io.github.mangi.nexo.agent.prompt.PromptScopeBinding
import io.github.mangi.nexo.agent.prompt.PromptScopeType
import io.github.mangi.nexo.agent.prompt.PromptInheritance
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.agent.prompt.PromptInjectionResolver
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.prompt.PromptWirePreviewBuilder
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.runtimeProviderType
import io.github.mangi.nexo.application.prompt.PromptAutomationOption as AppPromptAutomationOption
import io.github.mangi.nexo.application.prompt.PromptCharacterOption as AppPromptCharacterOption
import io.github.mangi.nexo.application.prompt.PromptConversationOption as AppPromptConversationOption
import io.github.mangi.nexo.application.prompt.PromptMeetingOption as AppPromptMeetingOption
import io.github.mangi.nexo.application.prompt.PromptParticipantOption as AppPromptParticipantOption
import io.github.mangi.nexo.application.prompt.PromptProjectOption as AppPromptProjectOption
import io.github.mangi.nexo.application.prompt.PromptScopeReads
import io.github.mangi.nexo.application.prompt.PromptSubagentOption as AppPromptSubagentOption
import io.github.mangi.nexo.data.model.ProviderSetting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal typealias PromptConversationOption = AppPromptConversationOption
internal typealias PromptSubagentOption = AppPromptSubagentOption
internal typealias PromptParticipantOption = AppPromptParticipantOption
internal typealias PromptMeetingOption = AppPromptMeetingOption
internal typealias PromptCharacterOption = AppPromptCharacterOption
internal typealias PromptAutomationOption = AppPromptAutomationOption
internal typealias PromptProjectOption = AppPromptProjectOption

/** One selectable binding target, already resolved to human-readable metadata. */
internal data class PromptScopeTargetUi(
    val target: PromptTarget,
    val title: String,
    val detail: String = "",
    val enabled: Boolean = true,
)

/**
 * Read/write facade for the prompt library UI.
 *
 * Scope data is loaded read-only through [PromptScopeReads]. Writes go through
 * [PromptInjectionStore], which remains the single source of truth for runtime resolution.
 */
internal class PromptInjectionUiStore(context: Context) {
    private val appContext = context.applicationContext
    data class DraftEstimate(val summary: String, val tokens: Map<String, Int>)
    var composerPreview by mutableStateOf<DraftEstimate?>(null)
        private set

    suspend fun previewDraft(draft: PromptTemplate) {
        val provider = providers.firstOrNull { it.isEnabled && it.models.any { model -> model.isEnabled } }
        val model = provider?.models?.firstOrNull { it.isEnabled }
        val config = ModelConfig(
            providerId = provider?.id.orEmpty(), providerName = provider?.name.orEmpty(),
            providerType = provider?.runtimeProviderType ?: io.github.mangi.nexo.data.model.ProviderTypes.OPENAI_COMPATIBLE,
            providerSourceType = provider?.sourceType.orEmpty(),
            model = model?.modelId ?: "OpenAI", modelDisplayName = model?.displayName.orEmpty(),
            contextWindow = model?.effectiveContextWindow, systemPrompt = provider?.systemPrompt.orEmpty(),
            openAiEndpointMode = (provider as? OpenAiCompatibleProviderSetting)?.endpointMode ?: OpenAiEndpointMode.CHAT_COMPLETIONS,
            geminiEndpointMode = (provider as? GeminiProviderSetting)?.geminiEndpointMode.orEmpty(),
            supportsTools = model?.supportsTools ?: true, baseUrl = "", apiKey = "",
            reasoningEffort = io.github.mangi.nexo.data.model.ReasoningEffort.DEFAULT,
            reasoningCapabilities = model?.reasoningCapabilitiesOverride ?: model?.reasoningCapabilities,
        )
        composerPreview = withContext(Dispatchers.Default) {
            runCatching {
                val input = draft.preset.portable().request("请根据本次要求处理。", null)
                val resolved = PromptInjectionResolver.resolve(PromptInjectionConfig(
                    listOf(draft.copy(enabled = true)), listOf(PromptScopeBinding(draft.id, PromptTarget.GLOBAL)),
                ), config, PromptRunScope(), latestUserText = input)
                val manifest = checkNotNull(PromptWirePreviewBuilder.build(config, resolved, input).manifest)
                DraftEstimate("${config.model} · 示例约 ${manifest.input} / ${manifest.limit} Token",
                    manifest.blocks.groupBy { it.key }.mapValues { (_, items) -> items.sumOf { it.tokens } })
            }.getOrElse { DraftEstimate(it.message ?: "当前无法估算", emptyMap()) }
        }
    }

    var config by mutableStateOf(PromptInjectionConfig())
        private set
    var providers by mutableStateOf<List<ProviderSetting>>(emptyList())
        private set
    var conversations by mutableStateOf<List<PromptConversationOption>>(emptyList())
        private set
    var subagents by mutableStateOf<List<PromptSubagentOption>>(emptyList())
        private set
    var meetings by mutableStateOf<List<PromptMeetingOption>>(emptyList())
        private set
    var characters by mutableStateOf<List<PromptCharacterOption>>(emptyList())
        private set
    var automations by mutableStateOf<List<PromptAutomationOption>>(emptyList())
        private set
    var projects by mutableStateOf<List<PromptProjectOption>>(emptyList())
        private set
    var loading by mutableStateOf(true)
        private set
    var status by mutableStateOf<String?>(null)
        private set
    var validationError by mutableStateOf<String?>(null)
        private set

    suspend fun refresh() {
        loading = true
        val snapshot = PromptScopeReads.loadSnapshot(appContext)
        config = snapshot.config
        providers = snapshot.providers
        conversations = snapshot.conversations
        subagents = snapshot.subagents
        meetings = snapshot.meetings
        characters = snapshot.characters
        automations = snapshot.automations
        projects = snapshot.projects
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

    fun template(id: String?): PromptTemplate? =
        id?.let { wanted -> config.templates.firstOrNull { it.id == wanted } }

    fun bindingsFor(templateId: String): List<PromptScopeBinding> =
        config.bindings.filter { it.templateId == templateId }

    fun bindingFor(target: PromptTarget): PromptScopeBinding? =
        config.bindings.firstOrNull { it.target.key == target.key }

    fun boundScopeCount(): Int = config.bindings.size

    fun enabledCharacterCount(): Int =
        config.templates.filter(PromptTemplate::enabled).sumOf(PromptTemplate::characterCount)

    fun targets(type: PromptScopeType): List<PromptScopeTargetUi> {
        val available = availableTargets(type)
        if (type == PromptScopeType.GLOBAL) return available
        val known = available.mapTo(hashSetOf()) { it.target.key }
        val orphaned = config.bindings
            .asSequence()
            .filter { it.target.type == type && it.target.key !in known }
            .map { binding ->
                val target = binding.target
                PromptScopeTargetUi(
                    target = target,
                    title = targetTitle(target).ifBlank { target.primaryId },
                    detail = targetDetail(target),
                    enabled = false,
                )
            }
            .toList()
        return available + orphaned
    }

    private fun availableTargets(type: PromptScopeType): List<PromptScopeTargetUi> = when (type) {
        PromptScopeType.GLOBAL -> emptyList()
        PromptScopeType.PROVIDER -> providers.filter { it.id.isNotBlank() }.map { provider ->
            PromptScopeTargetUi(
                target = PromptTarget.provider(provider.id),
                title = provider.name.ifBlank { provider.id },
                detail = "${provider.models.size} 个模型 · ${provider.id}",
                enabled = provider.isEnabled,
            )
        }
        PromptScopeType.PROJECT -> projects.map { project ->
            PromptScopeTargetUi(PromptTarget.project(project.id), project.title, project.id)
        }
        PromptScopeType.MODEL -> providers.filter { it.isEnabled && it.id.isNotBlank() }.flatMap { provider ->
            provider.models.filter { it.isEnabled && it.modelId.isNotBlank() }.map { model ->
                PromptScopeTargetUi(
                    target = PromptTarget.model(provider.id, model.modelId),
                    title = model.displayName.ifBlank { model.modelId },
                    detail = listOfNotNull(
                        provider.name.ifBlank { provider.id },
                        model.upstreamDisplayLabel()?.takeIf { it.isNotBlank() },
                        model.modelId.takeUnless { it.equals(model.displayName, ignoreCase = true) },
                    ).joinToString(" · "),
                    enabled = true,
                )
            }
        }
        PromptScopeType.CONVERSATION -> listOf(PromptScopeTargetUi(
            PromptTarget.NEW_CONVERSATION, "以后新建的普通会话", "创建时继承当前绑定，不改变已有会话",
        )) + conversations.filter { it.id.isNotBlank() }.map { conversation ->
            PromptScopeTargetUi(
                target = PromptTarget.conversation(conversation.id),
                title = conversation.title.ifBlank { conversation.id },
                detail = conversation.id,
            )
        }
        PromptScopeType.SUBAGENT -> subagents.filter { it.name.isNotBlank() }.map { subagent ->
            PromptScopeTargetUi(
                target = PromptTarget.subagent(subagent.name),
                title = subagent.name,
                detail = subagent.summary,
            )
        }
        PromptScopeType.MEETING -> meetings.filter { it.id.isNotBlank() }.map { meeting ->
            PromptScopeTargetUi(
                target = PromptTarget.meeting(meeting.id),
                title = meeting.title.ifBlank { meeting.id },
                detail = meeting.participants.joinToString("、") { it.displayName },
            )
        }
        PromptScopeType.MEETING_PARTICIPANT -> meetings.flatMap { meeting ->
            meeting.participants.filter { it.profileName.isNotBlank() }.map { participant ->
                PromptScopeTargetUi(
                    target = PromptTarget.meetingParticipant(meeting.id, participant.profileName),
                    title = participant.displayName.ifBlank { participant.profileName },
                    detail = meeting.title + " · " + participant.profileName,
                    enabled = participant.enabled,
                )
            }
        }
        PromptScopeType.CHARACTER -> characters.filter { it.id.isNotBlank() }.map { character ->
            PromptScopeTargetUi(
                target = PromptTarget.character(character.id),
                title = character.title.ifBlank { character.id },
                detail = character.id,
            )
        }
        PromptScopeType.AUTOMATION -> automations.filter { it.id.isNotBlank() }.map { automation ->
            PromptScopeTargetUi(
                target = PromptTarget.automation(automation.id),
                title = automation.title.ifBlank { automation.id },
                detail = automation.id,
            )
        }
    }

    fun targetTitle(target: PromptTarget): String = when (target.type) {
        PromptScopeType.GLOBAL -> ""
        PromptScopeType.PROVIDER -> providers.firstOrNull { it.id == target.primaryId }
            ?.name?.takeIf(String::isNotBlank) ?: target.primaryId
        PromptScopeType.PROJECT -> projects.firstOrNull { it.id == target.primaryId }?.title ?: target.primaryId
        PromptScopeType.MODEL -> {
            val provider = providers.firstOrNull { it.id == target.primaryId }
            val model = provider?.models?.firstOrNull { it.modelId == target.secondaryId }
            val providerName = provider?.name ?: target.primaryId
            val modelName = model?.displayName ?: target.secondaryId
            "$providerName / $modelName"
        }
        PromptScopeType.CONVERSATION -> if (target == PromptTarget.NEW_CONVERSATION) "以后新建的普通会话" else
            conversations.firstOrNull { it.id == target.primaryId }?.title?.takeIf(String::isNotBlank) ?: target.primaryId
        PromptScopeType.SUBAGENT -> target.primaryId
        PromptScopeType.MEETING -> meetings.firstOrNull { it.id == target.primaryId }
            ?.title?.takeIf(String::isNotBlank) ?: target.primaryId
        PromptScopeType.MEETING_PARTICIPANT -> {
            val room = meetings.firstOrNull { it.id == target.primaryId }
            val participant = room?.participants?.firstOrNull { it.profileName == target.secondaryId }
            val roomName = room?.title?.takeIf(String::isNotBlank) ?: target.primaryId
            val person = participant?.displayName ?: target.secondaryId
            "$roomName / $person"
        }
        PromptScopeType.CHARACTER -> characters.firstOrNull { it.id == target.primaryId }
            ?.title?.takeIf(String::isNotBlank) ?: target.primaryId
        PromptScopeType.AUTOMATION -> automations.firstOrNull { it.id == target.primaryId }
            ?.title?.takeIf(String::isNotBlank) ?: target.primaryId
    }

    fun targetDetail(target: PromptTarget): String = when (target.type) {
        PromptScopeType.CONVERSATION -> if (target == PromptTarget.NEW_CONVERSATION) "创建时继承当前绑定" else target.primaryId
        PromptScopeType.PROVIDER -> target.primaryId
        PromptScopeType.MODEL -> target.secondaryId
        PromptScopeType.MEETING_PARTICIPANT -> target.secondaryId
        PromptScopeType.CHARACTER, PromptScopeType.AUTOMATION, PromptScopeType.PROJECT -> target.primaryId
        else -> ""
    }

    private suspend fun mutate(operation: () -> Boolean): Boolean {
        val succeeded = withContext(Dispatchers.IO) {
            runCatching(operation).getOrDefault(false)
        }
        if (succeeded) {
            config = withContext(Dispatchers.IO) {
                runCatching { PromptInjectionStore.load() }.getOrDefault(config)
            }
        }
        return succeeded
    }
}
