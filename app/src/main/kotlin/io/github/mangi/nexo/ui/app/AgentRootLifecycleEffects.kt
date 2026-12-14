package io.github.mangi.nexo.ui.app

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.control.NexoAppControlEvent
import io.github.mangi.nexo.agent.control.NexoAppControlEvents
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.plugin2.Plugin2Store
import io.github.mangi.nexo.agent.runtime.AgentRuntimeService
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.meeting.MeetingRoomEntity
import io.github.mangi.nexo.fork.meeting.MeetingRoomStatus
import io.github.mangi.nexo.fork.meeting.MeetingRoomSummaryRow
import io.github.mangi.nexo.ui.IncomingShareRequest
import io.github.mangi.nexo.ui.model.ConversationSummaryUi
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.screens.control.appControlRoute
import io.github.mangi.nexo.ui.screens.meeting.MeetingMarkdownExporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.nav.core.NavBackStack

@Composable
internal fun AgentRootStartupEffects(
    appContext: Context,
    backStack: NavBackStack,
    openSpeechSettings: Boolean,
    onSpeechSettingsOpened: () -> Unit,
    openTerminal: Boolean,
    onTerminalOpened: () -> Unit,
) {
    LaunchedEffect(appContext) {
        Plugin2Store.awaitSettingsTakeover(appContext)
    }
    LaunchedEffect(openSpeechSettings) {
        if (openSpeechSettings) {
            if (backStack.lastOrNull() != AppRoute.SpeechSettings) backStack.add(AppRoute.SpeechSettings)
            onSpeechSettingsOpened()
        }
    }
    LaunchedEffect(openTerminal) {
        if (openTerminal) {
            if (backStack.lastOrNull() != AppRoute.Terminal) backStack.add(AppRoute.Terminal)
            onTerminalOpened()
        }
    }
}

@Stable
internal class AgentRootExportLaunchers(
    val launchConversationExport: (ConversationSummaryUi) -> Unit,
    val launchMeetingRoomExport: (MeetingRoomSummaryRow) -> Unit,
)

@Composable
internal fun rememberAgentRootExportLaunchers(
    controller: AgentRootController,
    agentState: AgentAppState,
    uiScope: CoroutineScope,
): AgentRootExportLaunchers {
    val context = LocalContext.current
    val resources = LocalResources.current
    val conversationExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        val claim = MarkdownExportTargetCoordinator.claimConversation(
            controller.pendingMarkdownExportTargets,
            uri,
        )
        controller.pendingMarkdownExportTargets = claim.pending
        val target = claim.target
        val receipt = claim.receipt
        if (!claim.canExport || target == null || receipt == null) return@rememberLauncherForActivityResult
        uiScope.launch {
            try {
                val markdown = agentState.exportConversationMarkdown(target.id)
                    ?: error(resources.getString(R.string.conversation_export_failed))
                val output = context.contentResolver.openOutputStream(receipt)
                    ?: error(resources.getString(R.string.conversation_export_failed))
                withContext(Dispatchers.IO) {
                    output.use { it.write(markdown.toByteArray(Charsets.UTF_8)) }
                }
                Toast.makeText(
                    context,
                    resources.getString(R.string.conversation_exported),
                    Toast.LENGTH_SHORT,
                ).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                Toast.makeText(
                    context,
                    resources.getString(R.string.conversation_export_failed),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    val meetingRoomExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        val claim = MarkdownExportTargetCoordinator.claimMeetingRoom(
            controller.pendingMarkdownExportTargets,
            uri,
        )
        controller.pendingMarkdownExportTargets = claim.pending
        val target = claim.target
        val receipt = claim.receipt
        if (!claim.canExport || target == null || receipt == null) return@rememberLauncherForActivityResult
        uiScope.launch {
            try {
                val snapshot = withContext(Dispatchers.IO) {
                    MeetingRepository.snapshot(context.applicationContext, target.id).first()
                } ?: error("会议室不存在")
                val markdown = MeetingMarkdownExporter.export(snapshot)
                val output = context.contentResolver.openOutputStream(receipt)
                    ?: error("无法打开导出文件")
                withContext(Dispatchers.IO) {
                    output.use { it.write(markdown.toByteArray(Charsets.UTF_8)) }
                }
                Toast.makeText(context, "会议室已导出", Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Toast.makeText(
                    context,
                    "导出失败：${error.message ?: error.javaClass.simpleName}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    return remember(controller, resources, conversationExportLauncher, meetingRoomExportLauncher) {
        AgentRootExportLaunchers(
            launchConversationExport = { conversation ->
                controller.pendingMarkdownExportTargets = MarkdownExportTargetCoordinator.queueConversation(
                    controller.pendingMarkdownExportTargets,
                    conversation,
                )
                conversationExportLauncher.launch(
                    ConversationMarkdownExporter.defaultFileName(
                        title = conversation.title.ifBlank { conversation.preview },
                        fallback = resources.getString(R.string.conversation_export_default_name),
                    ),
                )
            },
            launchMeetingRoomExport = { room ->
                controller.pendingMarkdownExportTargets = MarkdownExportTargetCoordinator.queueMeetingRoom(
                    controller.pendingMarkdownExportTargets,
                    room,
                )
                meetingRoomExportLauncher.launch(
                    MeetingMarkdownExporter.defaultFileName(room.title),
                )
            },
        )
    }
}

@Composable
internal fun AgentRootLifecycleEffects(
    controller: AgentRootController,
    agentState: AgentAppState,
    permissionHealth: PermissionHealthStore,
    activeMeetingRoom: MeetingRoomEntity?,
    chatStreaming: Boolean,
    assistantConversationKey: String?,
    requestedConversationId: String?,
    onRequestedConversationOpened: () -> Unit,
    requestedArchivedConversation: ArchivedConversationRequest?,
    onArchivedConversationOpened: () -> Unit,
    requestedScheduledTaskId: String? = null,
    onScheduledTaskOpened: () -> Unit = {},
    sharedContent: IncomingShareRequest?,
    onSharedContentAccepted: () -> Unit,
    openNotebook: Boolean,
    onNotebookOpened: () -> Unit,
    onAssistantConversationOpened: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(openNotebook) {
        if (openNotebook) {
            controller.homeNotepadOpen = true
            controller.showNotebookRecording = true
            onNotebookOpened()
        }
    }

    val runtimeActive by AgentRuntimeService.keepScreenOn.collectAsStateWithLifecycle()
    val homeWorkActive = if (controller.activeMeetingRoomId != null) {
        activeMeetingRoom?.status == MeetingRoomStatus.RUNNING
    } else {
        chatStreaming
    }
    val keepScreenOn = controller.backStack.lastOrNull() == AppRoute.Home && homeWorkActive && runtimeActive
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                RootAccess.refresh(context)
                permissionHealth.refreshPermissionHealth()
                agentState.refreshRuntimeResults()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        RuntimeConfigRepository.ensureDefaults(NexoApp.serviceInstance)
    }

    LaunchedEffect(requestedConversationId) {
        val conversationId = requestedConversationId ?: return@LaunchedEffect
        controller.exitMeetingToChat()
        agentState.selectConversation(conversationId)
        controller.conversationPaneOpen = false
        controller.navigator.popToHome()
        onRequestedConversationOpened()
    }

    LaunchedEffect(requestedArchivedConversation) {
        val request = requestedArchivedConversation ?: return@LaunchedEffect
        // 外部入口的结果要先导入归档才有会话；找不到时停在当前界面，不切到无关的会话。
        if (agentState.openArchivedConversation(request.source, request.conversationKey)) {
            controller.exitMeetingToChat()
            controller.conversationPaneOpen = false
            controller.navigator.popToHome()
        }
        onArchivedConversationOpened()
    }

    LaunchedEffect(requestedScheduledTaskId) {
        val taskId = requestedScheduledTaskId ?: return@LaunchedEffect
        controller.exitMeetingToChat()
        controller.conversationPaneOpen = false
        controller.taskToOpen = taskId
        controller.navigator.popToHome()
        controller.pushRoute(AppRoute.TaskCenter)
        onScheduledTaskOpened()
    }

    LaunchedEffect(assistantConversationKey) {
        val conversationKey = assistantConversationKey ?: return@LaunchedEffect
        val opened = agentState.openAssistantConversation(conversationKey)
        if (opened) {
            controller.exitMeetingToChat()
            controller.conversationPaneOpen = false
            // 接管落到主聊天舞台：与主界面同一页面、同一侧边对话列表，不再开独立对话页。
            controller.navigator.popToHome()
        }
        onAssistantConversationOpened(opened)
    }

    var pendingSharedUrlChoice by remember { mutableStateOf<Pair<IncomingShareRequest, String>?>(null) }
    val shareClipScope = androidx.compose.runtime.rememberCoroutineScope()

    LaunchedEffect(sharedContent) {
        val request = sharedContent ?: return@LaunchedEffect
        focusManager.clearFocus()
        controller.conversationPaneOpen = false
        controller.popToHomeAndResetIfNeeded()
        val rawShareText = request.text?.trim().orEmpty()
        val isInternalPrompt = rawShareText.startsWith("请帮我") || rawShareText.startsWith("请根据") || rawShareText.length > 500
        val extractedUrl = if (request.uris.isEmpty() && !isInternalPrompt) {
            Regex("https?://[^\\s\\u3000\"'<>]+", RegexOption.IGNORE_CASE).find(rawShareText)?.value
        } else null
        if (extractedUrl != null) {
            pendingSharedUrlChoice = request to extractedUrl
            onSharedContentAccepted()
        } else {
            agentState.acceptSharedContent(request)
            controller.exitMeetingToChat()
            onSharedContentAccepted()
        }
    }

    pendingSharedUrlChoice?.let { (request, url) ->
        io.github.mangi.nexo.ui.components.NexoWindowDialog(
            show = true,
            title = "收到外部网页链接",
            summary = url.take(140),
            onDismissRequest = { pendingSharedUrlChoice = null },
        ) {
            io.github.mangi.nexo.ui.components.MiuixDialogActions(
                confirmText = "剪藏到本地知识库",
                cancelText = "发到当前对话",
                onCancel = {
                    pendingSharedUrlChoice = null
                    agentState.acceptSharedContent(request)
                    controller.exitMeetingToChat()
                },
                onConfirm = {
                    pendingSharedUrlChoice = null
                    Toast.makeText(context, "正在本地剪藏网页到知识库…", Toast.LENGTH_SHORT).show()
                    shareClipScope.launch {
                        val res = io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseRepository.clipWebPage(context, url)
                        withContext(Dispatchers.Main) {
                            val msg = res.fold(
                                onSuccess = { "已剪藏到知识库：${it.title}" },
                                onFailure = { "剪藏失败：${it.message ?: "请检查网络"}" },
                            )
                            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                },
            )
        }
    }

    LaunchedEffect(Unit) {
        NexoAppControlEvents.events.collect { event ->
            when (event) {
                is NexoAppControlEvent.Navigate -> {
                    val route = appControlRoute(event.routeKey) ?: return@collect
                    controller.navigateFromQuickJumpOrControl(route)
                }
            }
        }
    }
}
