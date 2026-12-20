package io.github.mangi.nexo.application.prompt

import io.github.mangi.nexo.agent.prompt.PromptInjectionConfig
import io.github.mangi.nexo.agent.prompt.PromptScopeBinding
import io.github.mangi.nexo.agent.prompt.PromptScopeType
import io.github.mangi.nexo.agent.prompt.PromptTarget
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.data.model.ProviderSetting

/** One selectable binding target, already resolved to human-readable metadata. */
data class PromptScopeTarget(
    val target: PromptTarget,
    val title: String,
    val detail: String = "",
    val enabled: Boolean = true,
)

data class PromptConversationOption(val id: String, val title: String, val updatedAt: Long)

data class PromptSubagentOption(val name: String, val summary: String)

data class PromptParticipantOption(
    val profileName: String,
    val displayName: String,
    val enabled: Boolean,
)

data class PromptMeetingOption(
    val id: String,
    val title: String,
    val participants: List<PromptParticipantOption> = emptyList(),
)

data class PromptCharacterOption(val id: String, val title: String)

data class PromptAutomationOption(val id: String, val title: String)

data class PromptProjectOption(val id: String, val title: String)

data class PromptScopeSnapshot(
    val config: PromptInjectionConfig = PromptInjectionConfig(),
    val providers: List<ProviderSetting> = emptyList(),
    val conversations: List<PromptConversationOption> = emptyList(),
    val subagents: List<PromptSubagentOption> = emptyList(),
    val meetings: List<PromptMeetingOption> = emptyList(),
    val characters: List<PromptCharacterOption> = emptyList(),
    val automations: List<PromptAutomationOption> = emptyList(),
    val projects: List<PromptProjectOption> = emptyList(),
) {
    fun template(id: String?): PromptTemplate? =
        id?.let { wanted -> config.templates.firstOrNull { it.id == wanted } }

    fun bindingsFor(templateId: String): List<PromptScopeBinding> =
        config.bindings.filter { it.templateId == templateId }

    fun bindingFor(target: PromptTarget): PromptScopeBinding? =
        config.bindings.firstOrNull { it.target.key == target.key }

    fun boundScopeCount(): Int = config.bindings.size

    fun enabledCharacterCount(): Int =
        config.templates.filter(PromptTemplate::enabled).sumOf(PromptTemplate::characterCount)

    fun targets(type: PromptScopeType): List<PromptScopeTarget> {
        val available = availableTargets(type)
        if (type == PromptScopeType.GLOBAL) return available
        val known = available.mapTo(hashSetOf()) { it.target.key }
        val orphaned = config.bindings
            .asSequence()
            .filter { it.target.type == type && it.target.key !in known }
            .map { binding ->
                val target = binding.target
                PromptScopeTarget(
                    target = target,
                    title = targetTitle(target).ifBlank { target.primaryId },
                    detail = targetDetail(target),
                    enabled = false,
                )
            }
            .toList()
        return available + orphaned
    }

    private fun availableTargets(type: PromptScopeType): List<PromptScopeTarget> = when (type) {
        PromptScopeType.GLOBAL -> emptyList()
        PromptScopeType.PROVIDER -> providers.filter { it.id.isNotBlank() }.map { provider ->
            PromptScopeTarget(
                target = PromptTarget.provider(provider.id),
                title = provider.name.ifBlank { provider.id },
                detail = "${provider.models.size} 个模型 · ${provider.id}",
                enabled = provider.isEnabled,
            )
        }
        PromptScopeType.PROJECT -> projects.map { project ->
            PromptScopeTarget(PromptTarget.project(project.id), project.title, project.id)
        }
        PromptScopeType.MODEL -> providers.filter { it.isEnabled && it.id.isNotBlank() }.flatMap { provider ->
            provider.models.filter { it.isEnabled && it.modelId.isNotBlank() }.map { model ->
                PromptScopeTarget(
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
        PromptScopeType.CONVERSATION -> listOf(PromptScopeTarget(
            PromptTarget.NEW_CONVERSATION, "以后新建的普通会话", "创建时继承当前绑定，不改变已有会话",
        )) + conversations.filter { it.id.isNotBlank() }.map { conversation ->
            PromptScopeTarget(
                target = PromptTarget.conversation(conversation.id),
                title = conversation.title.ifBlank { conversation.id },
                detail = conversation.id,
            )
        }
        PromptScopeType.SUBAGENT -> subagents.filter { it.name.isNotBlank() }.map { subagent ->
            PromptScopeTarget(
                target = PromptTarget.subagent(subagent.name),
                title = subagent.name,
                detail = subagent.summary,
            )
        }
        PromptScopeType.MEETING -> meetings.filter { it.id.isNotBlank() }.map { meeting ->
            PromptScopeTarget(
                target = PromptTarget.meeting(meeting.id),
                title = meeting.title.ifBlank { meeting.id },
                detail = meeting.participants.joinToString("、") { it.displayName },
            )
        }
        PromptScopeType.MEETING_PARTICIPANT -> meetings.flatMap { meeting ->
            meeting.participants.filter { it.profileName.isNotBlank() }.map { participant ->
                PromptScopeTarget(
                    target = PromptTarget.meetingParticipant(meeting.id, participant.profileName),
                    title = participant.displayName.ifBlank { participant.profileName },
                    detail = meeting.title + " · " + participant.profileName,
                    enabled = participant.enabled,
                )
            }
        }
        PromptScopeType.CHARACTER -> characters.filter { it.id.isNotBlank() }.map { character ->
            PromptScopeTarget(
                target = PromptTarget.character(character.id),
                title = character.title.ifBlank { character.id },
                detail = character.id,
            )
        }
        PromptScopeType.AUTOMATION -> automations.filter { it.id.isNotBlank() }.map { automation ->
            PromptScopeTarget(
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
}
