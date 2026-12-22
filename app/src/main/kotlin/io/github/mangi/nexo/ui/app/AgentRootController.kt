package io.github.mangi.nexo.ui.app

import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.LayoutDirection
import io.github.mangi.nexo.agent.browser.BrowserSessionRegistry
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.meeting.MeetingRoomSummaryRow
import io.github.mangi.nexo.ui.components.ConversationFolderDialogRequest
import io.github.mangi.nexo.ui.model.ConversationSummaryUi
import io.github.mangi.nexo.ui.navigation.AgentNavigator
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.screens.browser.AgentBrowserActivity
import io.github.mangi.nexo.ui.screens.tasks.AutomationConversationDraft
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.nav.core.NavBackStack
import top.yukonga.miuix.kmp.nav.transition.NavMotion
import top.yukonga.miuix.kmp.nav.transition.NavSettleSpec
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.nav.transition.NavTransition
import top.yukonga.miuix.kmp.nav.transition.NavTransitionScope

/**
 * Use the same full-width geometry for interactive back and programmatic navigation. A small
 * decorative offset leaves the outgoing page covering its destination until disposal, producing
 * an apparent freeze followed by a jump. Layer reads keep gesture frames out of composition.
 */
internal val SettingsNavMotion = NavMotion(
    commit = NavSettleSpec.Spring(dampingRatio = 1f, stiffness = 840f),
    cancel = NavSettleSpec.Spring(dampingRatio = 1f, stiffness = 900f),
    programmatic = NavSettleSpec.Spring(dampingRatio = 1f, stiffness = 680f),
)

internal val SettingsNavTransition: NavTransition = object : NavTransition {
    override val opaqueDepth: Float = 1f
    override val dismissDirection: NavSwipeDirection = NavSwipeDirection.None
    override val motion: NavMotion = SettingsNavMotion

    override fun scrimFraction(scope: NavTransitionScope): Float =
        if (scope.relativeDepth > 0f) scope.relativeDepth.coerceIn(0f, 1f) else 0f

    override fun Modifier.transformEntry(scope: NavTransitionScope): Modifier = this
        .graphicsLayer {
            val direction = if (scope.layoutDirection == LayoutDirection.Rtl) -1f else 1f
            if (scope.relativeDepth <= 0f) {
                val progress = (-scope.relativeDepth).coerceIn(0f, 1f)
                translationX = kotlin.math.round(direction * progress * scope.layoutSize.width)
            } else {
                val depth = scope.relativeDepth.coerceIn(0f, 1f)
                translationX = kotlin.math.round(-direction * depth * scope.layoutSize.width * 0.24f)
            }
        }
        .drawWithContent {
            drawContent()
            if (scope.relativeDepth > 0f) {
                val scrimAlpha = scope.relativeDepth.coerceIn(0f, 1f) * 0.14f
                if (scrimAlpha > 0.002f) {
                    drawRect(color = Color.Black.copy(alpha = scrimAlpha))
                }
            }
        }
}

internal data class MessageMutationTarget(val messageId: String, val laterTurnCount: Int)

@Stable
internal class AgentRootSavedState(
    val navigationResetKey: MutableIntState = mutableIntStateOf(0),
    val activeMeetingRoomId: MutableState<String?> = mutableStateOf(null),
    val taskToOpen: MutableState<String?> = mutableStateOf(null),
    val conversationPaneShowsMeetings: MutableState<Boolean> = mutableStateOf(activeMeetingRoomId.value != null),
    val meetingArchiveViewOpen: MutableState<Boolean> = mutableStateOf(false),
    val createMeetingRoomDialogOpen: MutableState<Boolean> = mutableStateOf(false),
    val conversationPaneOpen: MutableState<Boolean> = mutableStateOf(false),
    val contextBudgetConversationId: MutableState<String?> = mutableStateOf(null),
)

@Stable
internal class AgentRootController(
    val backStack: NavBackStack,
    private val scope: CoroutineScope,
    private val onSelectConversationState: (String) -> Unit,
    private val onCreateConversationState: () -> Unit,
    private val onClearFocus: () -> Unit = {},
    private val onFinishActivity: () -> Unit = {},
    private val onOpenBrowserActivity: () -> Unit = {},
    private val isSettingsReady: () -> Boolean = { true },
    private val awaitSettingsReady: suspend () -> Unit = {},
    private val findFirstActiveMeetingRoomId: suspend () -> String? = { null },
    saved: AgentRootSavedState = AgentRootSavedState(),
) {
    val navigator: AgentNavigator = AgentNavigator(backStack)
    val panePlacementMutex: Mutex = Mutex()
    private var settingsNavigationJob: Job? = null
    private var meetingLookupJob: Job? = null

    var navigationResetKey by saved.navigationResetKey
    var activeMeetingRoomId by saved.activeMeetingRoomId
    var taskToOpen by saved.taskToOpen
    var conversationPaneShowsMeetings by saved.conversationPaneShowsMeetings
    var meetingArchiveViewOpen by saved.meetingArchiveViewOpen
    var createMeetingRoomDialogOpen by saved.createMeetingRoomDialogOpen
    var conversationPaneOpen by saved.conversationPaneOpen
    var contextBudgetConversationId by saved.contextBudgetConversationId

    var automationConversationDraft by mutableStateOf<AutomationConversationDraft?>(null)
    var preparingConversationTask by mutableStateOf(false)
    var conversationRenameTarget by mutableStateOf<ConversationSummaryUi?>(null)
    var conversationDeleteTarget by mutableStateOf<ConversationSummaryUi?>(null)
    var pendingMarkdownExportTargets by mutableStateOf(
        PendingMarkdownExportTargets<ConversationSummaryUi, MeetingRoomSummaryRow>(),
    )
    var meetingRoomRenameTarget by mutableStateOf<MeetingRoomSummaryRow?>(null)
    var meetingRoomDeleteTarget by mutableStateOf<MeetingRoomSummaryRow?>(null)
    var folderDialogRequest by mutableStateOf<ConversationFolderDialogRequest?>(null)
    var messageDeleteTarget by mutableStateOf<MessageMutationTarget?>(null)
    var messageRegenerateTarget by mutableStateOf<MessageMutationTarget?>(null)

    fun pushRoute(route: AppRoute, restoreConversationPaneOnBack: Boolean = conversationPaneOpen) {
        val keepPaneOpen = if (route is AppRoute.Settings) false else restoreConversationPaneOnBack
        if (route is AppRoute.Settings && !isSettingsReady()) {
            if (settingsNavigationJob?.isActive == true) return
            val sourceStack = backStack.toList()
            settingsNavigationJob = scope.launch {
                awaitSettingsReady()
                if (backStack.toList() == sourceStack) {
                    conversationPaneOpen = keepPaneOpen
                    navigator.push(route)
                }
            }
            return
        }
        settingsNavigationJob?.cancel()
        conversationPaneOpen = keepPaneOpen
        navigator.push(route)
    }

    fun popRoute() { if (!navigator.pop()) onFinishActivity() }

    fun deleteConversation(id: String, delete: (String) -> Unit) {
        if ((backStack.lastOrNull() as? AppRoute.Browser)?.sessionKey == id) navigator.popToHome()
        delete(id)
    }

    private fun closeConversationOverlays() {
        io.github.mangi.nexo.application.approval.PendingApprovalInboxService.closeSheet()
        contextBudgetConversationId = null
        meetingRoomRenameTarget = null
        meetingRoomDeleteTarget = null
        conversationRenameTarget = null
        conversationDeleteTarget = null
        messageDeleteTarget = null
        messageRegenerateTarget = null
        automationConversationDraft = null
        folderDialogRequest = null
        createMeetingRoomDialogOpen = false
    }

    fun selectConversation(conversationId: String) {
        closeConversationOverlays()
        onClearFocus(); exitMeetingToChat(); onSelectConversationState(conversationId)
        navigator.popToHome(); conversationPaneOpen = false
    }

    fun createConversation() {
        closeConversationOverlays()
        onClearFocus(); exitMeetingToChat(); onCreateConversationState()
        navigator.popToHome(); conversationPaneOpen = false
    }

    fun selectHomeMode(showMeetings: Boolean, preferredMeetingRoomId: String? = null, closePane: Boolean = true) {
        onClearFocus()
        navigator.popToHome()
        if (closePane) conversationPaneOpen = false
        meetingLookupJob?.cancel()
        createMeetingRoomDialogOpen = false
        conversationPaneShowsMeetings = showMeetings
        meetingArchiveViewOpen = false
        if (!showMeetings) { activeMeetingRoomId = null; return }
        val roomId = preferredMeetingRoomId ?: activeMeetingRoomId
        if (roomId != null) {
            activeMeetingRoomId = roomId
        } else {
            meetingLookupJob = scope.launch {
                val firstRoomId = findFirstActiveMeetingRoomId()
                if (!isActive || !conversationPaneShowsMeetings || activeMeetingRoomId != null) return@launch
                if (firstRoomId == null) {
                    activeMeetingRoomId = null
                    createMeetingRoomDialogOpen = true
                } else {
                    activeMeetingRoomId = firstRoomId
                }
            }
        }
    }

    fun openMeetingRoom(roomId: String) {
        onClearFocus(); activeMeetingRoomId = roomId; conversationPaneShowsMeetings = true
        navigator.popToHome(); conversationPaneOpen = false
    }

    fun openMeetingRoomFromList(roomId: String) {
        activeMeetingRoomId = roomId; conversationPaneShowsMeetings = true
        meetingArchiveViewOpen = false; navigator.popToHome()
    }

    fun openArchivedMeeting(roomId: String) {
        onClearFocus(); activeMeetingRoomId = roomId; conversationPaneShowsMeetings = true
        meetingArchiveViewOpen = true; conversationPaneOpen = false; navigator.popToHome()
    }

    fun openConversationBrowser() { onClearFocus(); onOpenBrowserActivity() }

    fun navigateFromQuickJumpOrControl(destination: AppRoute) {
        onClearFocus(); conversationPaneOpen = false
        if (destination == AppRoute.Home) navigator.popToHome() else pushRoute(destination)
    }

    fun popToHomeAndResetIfNeeded() {
        if (backStack.lastOrNull() != AppRoute.Home) { navigator.popToHome(); navigationResetKey++ }
    }

    fun returnHomeWithReset() { conversationPaneOpen = false; navigator.popToHome(); navigationResetKey++ }

    fun exitMeetingToChat() {
        meetingLookupJob?.cancel()
        createMeetingRoomDialogOpen = false
        activeMeetingRoomId = null
        conversationPaneShowsMeetings = false
    }

    fun openTaskCenterWithDraft(draft: AutomationConversationDraft) {
        automationConversationDraft = draft; taskToOpen = null; pushRoute(AppRoute.TaskCenter)
    }

    fun closeTaskCenter() { taskToOpen = null; automationConversationDraft = null; popRoute() }

    fun dismissCreateMeetingRoomDialog() {
        createMeetingRoomDialogOpen = false
        if (activeMeetingRoomId == null) conversationPaneShowsMeetings = false
    }

    fun onMeetingRoomCreated(roomId: String) {
        createMeetingRoomDialogOpen = false; activeMeetingRoomId = roomId
        conversationPaneShowsMeetings = true; meetingArchiveViewOpen = false
        navigator.popToHome(); conversationPaneOpen = false
    }
}

@Composable
internal fun rememberAgentRootController(
    backStack: NavBackStack,
    agentState: AgentAppState,
    uiScope: CoroutineScope,
): AgentRootController {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val focusManager = LocalFocusManager.current
    val activeMeetingRoomId = rememberSaveable { mutableStateOf<String?>(null) }
    val saved = AgentRootSavedState(
        navigationResetKey = rememberSaveable { mutableIntStateOf(0) },
        activeMeetingRoomId = activeMeetingRoomId,
        taskToOpen = rememberSaveable { mutableStateOf<String?>(null) },
        conversationPaneShowsMeetings = rememberSaveable { mutableStateOf(activeMeetingRoomId.value != null) },
        meetingArchiveViewOpen = rememberSaveable { mutableStateOf(false) },
        createMeetingRoomDialogOpen = rememberSaveable { mutableStateOf(false) },
        conversationPaneOpen = rememberSaveable { mutableStateOf(false) },
        contextBudgetConversationId = rememberSaveable { mutableStateOf<String?>(null) },
    )
    return remember(backStack, agentState, uiScope, context, focusManager) {
        AgentRootController(
            backStack = backStack,
            scope = uiScope,
            onSelectConversationState = agentState::selectConversation,
            onCreateConversationState = agentState::createConversation,
            onClearFocus = focusManager::clearFocus,
            onFinishActivity = { (context as? Activity)?.finish() },
            onOpenBrowserActivity = {
                val sessionKey = agentState.conversationPaneState.selectedConversationId
                    ?: BrowserSessionRegistry.MANUAL_SESSION_KEY
                context.startActivity(AgentBrowserActivity.createIntent(context, sessionKey))
            },
            findFirstActiveMeetingRoomId = {
                withContext(Dispatchers.IO) { MeetingRepository.firstActiveRoomId(appContext) }
            },
            saved = saved,
        )
    }
}
