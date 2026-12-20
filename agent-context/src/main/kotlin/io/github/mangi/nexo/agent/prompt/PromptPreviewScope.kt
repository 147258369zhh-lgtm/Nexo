package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.roleplay.CharacterCard
import io.github.mangi.nexo.agent.roleplay.RoleplayRunContext
import io.github.mangi.nexo.agent.roleplay.promptMacros

data class PromptPreviewScope(val scope: PromptRunScope, val macros: PromptMacroContext)

suspend fun resolvePromptPreviewScope(
    target: PromptTarget,
    contextWindow: Int?,
    resolveRole: suspend (String, Int?) -> RoleplayRunContext?,
    readCharacter: suspend (String) -> CharacterCard?,
): PromptPreviewScope {
    var scope = when (target.type) {
        PromptScopeType.GLOBAL, PromptScopeType.PROVIDER, PromptScopeType.MODEL -> PromptRunScope()
        PromptScopeType.PROJECT -> PromptRunScope(projectId = target.primaryId)
        PromptScopeType.CONVERSATION -> PromptRunScope(conversationId = target.primaryId)
        PromptScopeType.SUBAGENT -> PromptRunScope(subagentName = target.primaryId)
        PromptScopeType.MEETING -> PromptRunScope(meetingRoomId = target.primaryId)
        PromptScopeType.MEETING_PARTICIPANT -> PromptRunScope(
            meetingRoomId = target.primaryId,
            meetingParticipant = target.secondaryId,
        )
        PromptScopeType.CHARACTER -> PromptRunScope(characterId = target.primaryId)
        PromptScopeType.AUTOMATION -> PromptRunScope(automationId = target.primaryId)
    }
    var macros = PromptMacroContext()
    if (scope.conversationId.isNotBlank()) {
        runCatching { resolveRole(scope.conversationId, contextWindow) }
            .getOrNull()?.let { role ->
                scope = scope.copy(characterId = role.characterId)
                macros = role.card.promptMacros(role.userName, role.userDescription)
            }
    } else if (scope.characterId.isNotBlank()) {
        readCharacter(scope.characterId)?.let { macros = it.promptMacros() }
    }
    return PromptPreviewScope(scope, macros)
}
