package io.github.mangi.nexo.ui.model

import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode

sealed interface AgentHomeAction {
    data object LoadEarlierMessages : AgentHomeAction
    data class HistoryViewportChanged(val atLatest: Boolean) : AgentHomeAction
    data object RetryConversationLoad : AgentHomeAction
    data object CompactContext : AgentHomeAction
    data object ConfigureContextBudget : AgentHomeAction
    data class ReasoningEffortChanged(val effort: ReasoningEffort) : AgentHomeAction
    data class WorkflowModeChanged(val mode: WorkflowMode) : AgentHomeAction
    data class SelectedSkillIdsChanged(val skillIds: List<String>) : AgentHomeAction
    data class ModelSelected(val modelId: String) : AgentHomeAction
    data class InputSyncApplied(val conversationId: String?, val version: Int, val text: String) : AgentHomeAction
    data class SubmitMessage(val text: String) : AgentHomeAction
    data class InterruptAndSubmitMessage(val text: String) : AgentHomeAction
    data class SteerQueuedMessage(val id: String) : AgentHomeAction
    data class RecallQueuedMessage(val id: String, val currentDraftText: String) : AgentHomeAction
    data class RemoveQueuedMessage(val id: String) : AgentHomeAction
    data object StopRun : AgentHomeAction
    data class ImageAttached(val uri: String) : AgentHomeAction
    data class RemoveImage(val id: String) : AgentHomeAction
    data class FilesAttached(val uris: List<String>) : AgentHomeAction
    data class FolderAttached(val uri: String) : AgentHomeAction
    data class FilePathAttached(val path: String) : AgentHomeAction
    data class RemoveFileReference(val id: String) : AgentHomeAction
    data class EditMessage(val id: String) : AgentHomeAction
    data object CancelMessageEdit : AgentHomeAction
    data class DeleteMessage(val id: String) : AgentHomeAction
    data class RegenerateMessage(val id: String) : AgentHomeAction
    data class ForkMessage(val id: String) : AgentHomeAction
    data class CreateTaskFromMessage(val id: String) : AgentHomeAction
    data class SelectReplyCandidate(val id: String, val index: Int) : AgentHomeAction
    data object OpenTools : AgentHomeAction
    data object OpenSkills : AgentHomeAction
    data object OpenPermissions : AgentHomeAction
    data object OpenSystemEnhance : AgentHomeAction
    data object OpenSettings : AgentHomeAction
    data object OpenBrowser : AgentHomeAction
    data object ExpandRunTrace : AgentHomeAction
}

sealed interface PermissionHealthAction {
    data class OpenItemAction(val itemId: String) : PermissionHealthAction
    data class SetRootAccessibilityRecovery(val enabled: Boolean) : PermissionHealthAction
    data object RetryRootAccessibilityRecovery : PermissionHealthAction
    data object NavigateBack : PermissionHealthAction
    data class SetAgentPermissionMode(val mode: AgentPermissionMode) : PermissionHealthAction
    data class PairWirelessAdb(val code: String) : PermissionHealthAction
    data class SetWirelessAdbEnabled(val enabled: Boolean) : PermissionHealthAction
    data object CheckWirelessAdb : PermissionHealthAction
    data object ForgetWirelessAdb : PermissionHealthAction
    data object OpenWirelessAdbSettings : PermissionHealthAction
}

sealed interface AgentToolsAction {
    data object OpenEnhancements : AgentToolsAction
    data object OpenPermissions : AgentToolsAction
    data object NavigateBack : AgentToolsAction
    data object OpenBrowser : AgentToolsAction
    data object OpenWebToolsSettings : AgentToolsAction
}

sealed interface AgentSkillsAction {
    data object Refresh : AgentSkillsAction
    data object NavigateBack : AgentSkillsAction
    data class ImportZip(val uri: String) : AgentSkillsAction
    data object ConfirmZipReplacement : AgentSkillsAction
    data object CancelZipReplacement : AgentSkillsAction
    data object DismissNotice : AgentSkillsAction
    data class ToggleSkill(val skillId: String, val enabled: Boolean) : AgentSkillsAction
    data class DeleteSkill(val skillId: String) : AgentSkillsAction
    data class ReinstallBuiltin(val skillId: String) : AgentSkillsAction
    data class RestoreSkillVersion(val skillId: String, val backupId: String) : AgentSkillsAction
    data class OpenEditor(val skillId: String) : AgentSkillsAction
    data class SaveEditor(val skillId: String, val name: String, val body: String, val revision: String) : AgentSkillsAction
    data object CloseEditor : AgentSkillsAction
}

sealed interface AgentSystemEnhanceAction {
    data object NavigateBack : AgentSystemEnhanceAction
    data object RequestRoot : AgentSystemEnhanceAction
    data object RefreshRoot : AgentSystemEnhanceAction
}

sealed interface AgentMemoryAction {
    data object NavigateBack : AgentMemoryAction
    data class ToggleEnabled(val enabled: Boolean) : AgentMemoryAction
    data class DraftChanged(val content: String) : AgentMemoryAction
    data object Save : AgentMemoryAction
    data object Clear : AgentMemoryAction
    data object DismissNotice : AgentMemoryAction
    data class ScopeSelected(val scope: AgentMemoryScope) : AgentMemoryAction
}
