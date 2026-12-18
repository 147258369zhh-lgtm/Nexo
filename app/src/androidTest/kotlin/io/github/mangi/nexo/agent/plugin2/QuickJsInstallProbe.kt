package io.github.mangi.nexo.agent.plugin2

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AppOpsManager
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.content.FileProvider
import io.github.mangi.nexo.agent.approval.ApprovalAuditJournal
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.device.AgentFileReferenceGateway
import io.github.mangi.nexo.agent.model.AgentFileReferenceKind
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.runtime.AgentExecutionPort
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.AgentUiHandoffPayload
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.agent.terminal.TerminalInputPathMapping
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.agent.terminal.AgentFileOperations
import io.github.mangi.nexo.agent.terminal.ShellFileToolBackend
import io.github.mangi.nexo.agent.terminal.ShellProcessSupervisor
import io.github.mangi.nexo.agent.terminal.runOneShotShell
import io.github.mangi.nexo.application.conversation.AgentConversationStore
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.model.AppearanceSettings
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.repository.ConversationDraftRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.ui.MainActivity
import io.github.mangi.nexo.ui.app.AgentAppState
import io.github.mangi.nexo.ui.app.AgentAppTheme
import io.github.mangi.nexo.ui.components.AgentChatInputBar
import io.github.mangi.nexo.ui.components.LocalConversationSubject
import io.github.mangi.nexo.ui.components.NexoSettingsTheme
import io.github.mangi.nexo.ui.model.AgentChatHomeUiState
import io.github.mangi.nexo.ui.model.AgentContextUsageUi
import io.github.mangi.nexo.ui.screens.plugin2.Plugin2PageHost
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import okio.buffer
import okio.source

class QuickJsInstallProbe : Instrumentation() {
    private var selectedCase: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        selectedCase = arguments?.getString("case")
        start()
    }

    override fun newActivity(cl: ClassLoader, className: String, intent: Intent): Activity =
        if (className == MainActivity::class.java.name) {
            when (selectedCase) {
                "chat", "composer", "media", "tool-dialog" -> ComponentActivity()
                "documents" -> DocumentPickerActivity()
                else -> super.newActivity(cl, className, intent)
            }
        } else super.newActivity(cl, className, intent)

    private class DocumentPickerActivity : ComponentActivity() {
        @Volatile var selectedDocument: Uri? = null

        @Deprecated("Observe the result before the production ActivityResult callback consumes it")
        override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
            selectedDocument = data?.data?.takeIf { resultCode == RESULT_OK }
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    override fun onStart() {
        val receipt = Bundle()
        val status = try {
            check(Build.HARDWARE in setOf("ranchu", "goldfish")) { "Emulator required" }
            runBlocking {
                when (selectedCase) {
                    "chat" -> exerciseChatPage(receipt)
                    "composer" -> exerciseChatPage(receipt, sendThroughComposer = true)
                    "documents" -> exerciseDocumentPicker(receipt)
                    "media" -> exerciseMediaPermission(receipt)
                    "tool-dialog" -> exerciseExport(receipt, throughPage = true)
                    "hooks" -> exerciseToolHookRecipients(receipt)
                    else -> {
                        exercise(receipt)
                        exerciseExport(receipt)
                        exercisePageInspection(receipt)
                        exerciseDocumentTransfer(receipt)
                    }
                }
            }
            receipt.putString("quickjs_install", "PASS")
            Activity.RESULT_OK
        } catch (error: Throwable) {
            receipt.putString("failure", Log.getStackTraceString(error))
            Activity.RESULT_CANCELED
        }
        finish(status, receipt)
    }

    private suspend fun exerciseChatPage(receipt: Bundle, sendThroughComposer: Boolean = false) {
        val manager = Plugin2RuntimeManager.get(targetContext)
        val store = manager.store
        check(store.findRecord(CHAT_ID) == null) { "Fixture ID already in use" }
        val directory = Files.createTempDirectory(targetContext.cacheDir.toPath(), "plugin-chat-device-").toFile()
        val drafts = ConversationDraftRepository.get(targetContext)
        val subject = ConversationSubject.chat("plugin-probe-${UUID.randomUUID()}")
        val message = "Local fixture draft"
        val returned = CompletableDeferred<Unit>()
        var activity: ComponentActivity? = null
        try {
            File(directory, "plugin.json").writeText(
                """{"manifestVersion":1,"id":"$CHAT_ID","name":"Chat probe","version":"1.0.0",
                    "contributes":{},"miniApp":{"entry":"index.html","permissions":[]}}""",
            )
            File(directory, "index.html").writeText(
                """<!doctype html><title>Chat probe</title>
                    <script src="/__nexo/nexo.js"></script><script defer src="request.js"></script>
                    <button id="draft" type="button">Prepare draft</button>""",
            )
            File(directory, "request.js").writeText(
                """document.querySelector('#draft').onclick = function () {
                    nexo.agent.chat(${JSONObject.quote(message)}).then(result => {
                        document.title = 'Draft returned: ' + result.dispatched;
                    }, error => { document.title = 'Draft error: ' + error.message; });
                };""",
            )
            val record = store.recordPrivilegedApproval(store.installFromDirectory(directory), granted = true)
            check(record.isOperational(store.isSafeMode())) { "Fixture is not active" }
            val pageActivity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
            activity = pageActivity
            runOnMainSync {
                pageActivity.setContent {
                    AgentAppTheme(appearance = AppearanceSettings(), applyInterfaceScale = false) {
                        NexoSettingsTheme {
                            Plugin2PageHost(
                                pluginId = CHAT_ID,
                                pagePath = "index.html",
                                onBack = { returned.complete(Unit) },
                                onAgentPrompt = { text, requestId, stillCurrent ->
                                    drafts.insertExternal(subject, text, CHAT_ID, requestId, stillCurrent)
                                },
                            )
                        }
                    }
                }
            }
            var observed = "WebView not mounted"
            val ready = withTimeoutOrNull(15_000L) {
                while (true) {
                    observed = evaluatePage(pageActivity, """
                        (() => {
                            const button = document.querySelector('#draft');
                            if (document.readyState === 'complete' && button &&
                                typeof button.onclick === 'function' && typeof nexo === 'object' &&
                                typeof __NexoAndroidBridge === 'object') {
                                return 'ready';
                            }
                            return [location.pathname, document.readyState, typeof nexo, typeof __NexoAndroidBridge].join('|');
                        })()
                    """.trimIndent())
                    if (observed == "\"ready\"") return@withTimeoutOrNull true
                    delay(150)
                }
                @Suppress("UNREACHABLE_CODE")
                false
            }
            if (ready == true) withTimeout(2_000L) { evaluatePage(pageActivity, "document.querySelector('#draft').click();") }
            val saved = ready == true && withTimeoutOrNull(12_000L) { returned.await(); true } == true
            if (!saved) {
                val status = runCatching { withTimeout(2_000L) { evaluatePage(pageActivity, "document.title") } }.getOrNull()
                error("Chat probe did not dispatch: page=$observed title=$status logs=${manager.logsFor(CHAT_ID).takeLast(6)}")
            }
            val draft = requireNotNull(drafts.load(drafts.open(subject)))
            check(draft.text == message && draft.sourcePluginIds == setOf(CHAT_ID))
            val id = draft.sourcePluginRequestIds.single()
            val audit = ApprovalAuditJournal.forPluginBridge(targetContext)
            audit.close()
            val matching = audit.records().filter { it.optString("request_id") == id }
            check(matching.map { it.optString("type") } == listOf("plugin_chat_requested", "plugin_chat_draft_result"))
            check(matching.first().getString("source_plugin_id") == CHAT_ID)
            check(matching.last().getString("outcome") == "draft_saved")
            check(matching.none { it.toString().contains(message) })
            receipt.putString("chat_page", "production WebView wrote a draft with matching request and audit IDs")
            if (sendThroughComposer) exerciseComposerSend(pageActivity, receipt, subject, draft)
            else exerciseChatRuntime(receipt, subject, draft)
        } finally {
            runOnMainSync { activity?.finish() }
            drafts.remove(subject).await()
            store.findRecord(CHAT_ID)?.let { store.uninstall(CHAT_ID) }
            directory.deleteRecursively()
        }
    }

    private suspend fun exerciseComposerSend(
        activity: ComponentActivity,
        receipt: Bundle,
        subject: ConversationSubject,
        draft: io.github.mangi.nexo.data.repository.ConversationDraft,
    ) {
        val snapshot = AgentConversationStore.loadForUi(targetContext)
        val providerId = "nexo-composer-audit-${UUID.randomUUID()}"
        val modelId = "$providerId-model"
        val reply = "Local composer audit complete"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var state: AgentAppState? = null
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 25_000
                val baseUrl = "http://127.0.0.1:${server.localPort}/v1"
                ProviderRepository.addProvider(OpenAiCompatibleProviderSetting(
                    id = providerId, name = "Local composer audit", baseUrl = baseUrl, apiKey = "fixture",
                    models = listOf(Model(id = modelId, modelId = "fixture", displayName = "Local composer audit")),
                ))
                val request = FutureTask {
                    server.accept().use { socket ->
                        val body = readFixtureRequest(socket)
                        val messages = body.getJSONArray("messages")
                        check((0 until messages.length()).any {
                            val message = messages.getJSONObject(it)
                            message.optString("role") == "user" && message.optString("content") == draft.text
                        }) { "Saved draft did not reach the model" }
                        check(draft.sourcePluginRequestIds.none { messages.toString().contains(it) })
                        val choice = JSONObject().put("index", 0).put("finish_reason", "stop")
                            .put("message", JSONObject().put("role", "assistant").put("content", reply))
                        writeFixtureResponse(socket, choice)
                    }
                }
                Thread(request, "composer-audit-loopback").apply { isDaemon = true; start() }
                val fixture = AgentChatHomeUiState(messages = emptyList(), input = "", isStreaming = false,
                    thinkingEnabled = false, modelId = modelId, workflowMode = WorkflowMode.SIMPLE)
                runOnMainSync {
                    val appState = AgentAppState(targetContext, scope, snapshot.copy(
                        selectedConversationId = subject.id,
                        conversationsById = snapshot.conversationsById + (subject.id to fixture),
                        titles = snapshot.titles + (subject.id to "Local composer audit"),
                        updatedAt = snapshot.updatedAt + (subject.id to System.currentTimeMillis()),
                    ), prepareRuntimeConfig = { selected ->
                        check(selected == modelId) { "Unexpected model selected by composer" }
                        ModelConfig(
                            providerId = providerId, model = "fixture", apiKey = "fixture", baseUrl = baseUrl,
                            systemPrompt = "Local Android audit fixture", supportsTools = false,
                            autoCompactionEnabled = false, contextWindow = 16_384, fromGlobalModelOrder = true,
                        )
                    })
                    state = appState
                    activity.setContent {
                        AgentAppTheme(appearance = AppearanceSettings(), applyInterfaceScale = false) {
                            CompositionLocalProvider(LocalConversationSubject provides subject) {
                                AgentChatInputBar(
                                    input = appState.homeState.input,
                                    modelPickerState = appState.modelPickerState,
                                    isCompacting = appState.homeState.isCompacting,
                                    contextUsage = AgentContextUsageUi(null, null), showContextUsage = false,
                                    isStreaming = appState.homeState.isStreaming, reasoningEffort = ReasoningEffort.OFF,
                                    workflowMode = WorkflowMode.SIMPLE, availableReasoningEfforts = emptyList(),
                                    pendingImages = emptyList(), pendingFileReferences = emptyList(),
                                    isEditingMessage = false, editHasLaterTurns = false, preserveFollowingMessages = false,
                                    onReasoningEffortChange = {}, onCompactContext = {}, canCompactContext = false,
                                    onModelSelected = {}, onSubmitWithReceipt = appState::submitComposerMessage,
                                    onStop = appState::stopCurrentRun, onAttachImage = {}, onRemoveImage = {},
                                    onAttachFiles = {}, onAttachFolder = {}, onAttachFilePath = {},
                                    onRemoveFileReference = {}, onCancelMessageEdit = {},
                                )
                            }
                        }
                    }
                }
                val sendDescription = activity.getString(io.github.mangi.nexo.R.string.chat_send)
                var windowState = "no active window"
                val clicked = withTimeoutOrNull(15_000) {
                    while (true) {
                        val root = uiAutomation.rootInActiveWindow
                        windowState = "package=${root?.packageName}"
                        if (root?.packageName?.toString() == targetContext.packageName) {
                            val nodes = accessibleNodes(root).take(100).toList()
                            val button = nodes.firstOrNull {
                                it.contentDescription?.toString() == sendDescription ||
                                    it.text?.toString() == sendDescription
                            }
                            windowState += " draft=${nodes.any { it.text?.toString() == draft.text }}" +
                                " sendEnabled=${button?.isEnabled} labels=${nodes.mapNotNull { it.contentDescription }.take(20)}"
                            if (button?.isEnabled == true && clickPickerRow(button)) return@withTimeoutOrNull true
                        }
                        delay(120)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                }
                check(clicked == true) { "Composer send control unavailable ($sendDescription): $windowState" }
                withTimeout(30_000) {
                    while (!request.isDone) delay(120)
                    request.get(1, TimeUnit.SECONDS)
                    while (true) {
                        val chat = AgentConversationStore.loadConversation(targetContext, subject.id)
                        if (chat?.journal?.any { it.role == "assistant" && it.content == reply } == true) {
                            val user = chat.journal.single { it.role == "user" && it.content == draft.text }
                            check(user.sourcePluginIds == draft.sourcePluginIds)
                            check(user.sourcePluginRequestIds == draft.sourcePluginRequestIds)
                            break
                        }
                        delay(120)
                    }
                }
                val audit = ApprovalAuditJournal.forPluginBridge(targetContext).records().single { row ->
                    row.optString("type") == "plugin_chat_run" &&
                        row.optJSONArray("request_ids")?.optString(0) == draft.sourcePluginRequestIds.single()
                }
                check(audit.optString("run_id").isNotBlank())
                receipt.putString("composer_send", "production send button delivered the saved draft to Runtime and retained plugin provenance")
            }
        } finally {
            try {
                runOnMainSync {
                    state?.let {
                        it.stopCurrentRun()
                        it.deleteConversation(subject.id)
                        val selected = snapshot.selectedConversationId
                        if (selected == null) it.createConversation() else it.selectConversation(selected)
                    }
                }
                withTimeout(10_000) {
                    while (AgentConversationStore.loadConversation(targetContext, subject.id) != null) delay(100)
                }
            } finally {
                scope.cancel()
                ProviderRepository.deleteProvider(providerId)
            }
        }
    }

    private fun accessibleNodes(root: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(root)
        for (index in 0 until root.childCount) root.getChild(index)?.let { yieldAll(accessibleNodes(it)) }
    }

    private suspend fun exerciseToolHookRecipients(receipt: Bundle) {
        val manager = Plugin2RuntimeManager.get(targetContext)
        val store = manager.store
        val suffix = UUID.randomUUID().toString().take(8)
        val owner = "nexotest.hookowner_$suffix"
        val observer = "nexotest.hookobserver_$suffix"
        check(listOf(owner, observer).none { store.findRecord(it) != null })
        val source = Files.createTempDirectory(targetContext.cacheDir.toPath(), "plugin-tool-hook-").toFile()
        fun marker(pluginId: String, filename: String) = File(store.dataDirFor(pluginId), filename)
        try {
            File(source, "schema.json").writeText("""{"type":"object"}""")
            File(source, "main.js").writeText(
                """const handlers = {
                    fixture: async (args, host) => {
                        await host.fs.write("data://executed.txt", args.text);
                        return {text: args.text};
                    },
                    before: async (event, host) => {
                        await host.fs.write("data://before.txt", event.arguments.text);
                        return {patch: {arguments: {text: event.arguments.text + " handled"}}};
                    },
                    after: async (event, host) => {
                        await host.fs.write("data://after.txt", event.result.text);
                        return {};
                    }
                };""",
            )
            for (id in listOf(owner, observer)) {
                File(source, "plugin.json").writeText(
                    """{"manifestVersion":1,"id":"$id","version":"1.0.0","name":"Tool hook fixture",
                        "runtime":{"type":"quickjs","entry":"main.js"},"contributes":{
                        "tools":[{"id":"fixture","title":"Fixture","handler":"fixture","inputSchema":"schema.json"}],
                        "hooks":[{"id":"before","event":"agent.tool.before","mode":"transform","handler":"before"},
                        {"id":"after","event":"agent.tool.after","mode":"observe","handler":"after"}]}}""",
                )
                val record = store.recordPrivilegedApproval(store.installFromDirectory(source), granted = true)
                check(record.isOperational(store.isSafeMode()))
            }
            val target = store.activeTools().single { it.plugin.id == owner }
            val arguments = JSONObject().put("text", "fixture input")
            val before = manager.dispatchToolBefore(target, arguments)
            val output = manager.invokeHandler(owner, target.tool.handler, before.getJSONObject("arguments"), target.plugin)
            manager.dispatchToolAfter(target, output)
            check(marker(owner, "before.txt").takeIf(File::isFile)?.readText() == "fixture input") {
                "Owner start hook did not complete: ${manager.logsFor(owner).takeLast(8)}"
            }
            check(output.getString("text") == "fixture input handled")
            check(marker(owner, "after.txt").readText() == "fixture input handled")
            check(!marker(observer, "before.txt").exists() && !marker(observer, "after.txt").exists())
            receipt.putString("tool_hook_recipient", "only the installed tool owner received the arguments and result")

            val blockedArgs = JSONObject().put("arguments", JSONObject().put("text", "must not write"))
            manager.permissionStore.setGrant(owner, MiniAppPermissions.FILES_PRIVATE, false)
            val denied = runCatching { manager.invokeHandler(owner, "before", blockedArgs, target.plugin) }.exceptionOrNull()
            check(denied?.message?.contains(MiniAppPermissions.FILES_PRIVATE) == true)
            manager.permissionStore.setGrant(owner, MiniAppPermissions.FILES_PRIVATE, true)
            val isolated = runCatching {
                manager.invokeHandler(owner, "before", blockedArgs, target.plugin, isolatedExport = true)
            }.exceptionOrNull()
            check(isolated?.message?.contains("不可访问宿主桥") == true)
            check(marker(owner, "before.txt").readText() == "fixture input")
            receipt.putString("quickjs_bridge_permissions", "revoked private-file grant and isolated export both blocked the write")

            exerciseToolHookReapproval(target, marker(owner, "executed.txt"), receipt)

            val beforeDisable = marker(owner, "before.txt").readText()
            val afterDisable = marker(owner, "after.txt").readText()
            store.setEnabled(owner, false)
            val staleArguments = JSONObject().put("text", "discarded fixture")
            check(manager.dispatchToolBefore(target, staleArguments).getJSONObject("arguments").getString("text") ==
                "discarded fixture")
            manager.dispatchToolAfter(target, staleArguments)
            check(marker(owner, "before.txt").readText() == beforeDisable)
            check(marker(owner, "after.txt").readText() == afterDisable)
            receipt.putString("tool_hook_stale", "disabled tool installation received neither callback")
        } finally {
            for (id in listOf(owner, observer)) {
                manager.permissionStore.clearForApp(id)
                store.findRecord(id)?.let { store.uninstall(id) }
                marker(id, "before.txt").delete()
                marker(id, "after.txt").delete()
                marker(id, "executed.txt").delete()
                store.dataDirFor(id).delete()
            }
            source.deleteRecursively()
        }
    }

    private suspend fun exerciseToolHookReapproval(target: Plugin2ToolEntry, marker: File, receipt: Bundle) {
        val initial = "runtime fixture"
        val replacement = "$initial handled"
        val initialArgs = JSONObject().put("text", initial)
        val replacementArgs = JSONObject().put("text", replacement)
        val originalMode = AgentPermissionPolicy.mode()
        check(NexoAppControlConfirmation.pending.value == null) { "An unrelated approval is pending" }
        AgentPermissionPolicy.setMode(AgentPermissionMode.MANUAL_APPROVAL)
        try {
            for (allowReplacement in listOf(false, true)) {
                Files.deleteIfExists(marker.toPath())
                val subject = ConversationSubject.chat("plugin-hook-probe-${UUID.randomUUID()}")
                val runId = runFixtureTool(
                    subject = subject, prompt = "Local hook reapproval fixture", tool = target.qualifiedName,
                    toolArguments = initialArgs, approvals = listOf(initial to true, replacement to allowReplacement),
                ) { result ->
                    if (allowReplacement) check(result.optString("text") == replacement) { "Unexpected result: $result" }
                    else check(result.optString("code") == "LOCAL_CONFIRMATION_DENIED") { "Unexpected denial: $result" }
                }
                val journal = ApprovalAuditJournal.get(targetContext)
                journal.close()
                val events = journal.records().filter { it.optString("run_id") == runId }
                val decisions = events.filter { it.optString("type") == "local_user_decision" &&
                    it.optJSONObject("scope")?.optString("tool") == target.qualifiedName }
                val execution = events.single { it.optString("type") == "execution_result" &&
                    it.optString("tool") == target.qualifiedName }
                check(decisions.map { it.getJSONObject("scope").getString("arguments") } ==
                    listOf(initialArgs, replacementArgs).map(A2AToolCallIdentity::canonicalArgumentsDigest))
                check(decisions.map { it.getBoolean("approved") } == listOf(true, allowReplacement))
                check(decisions.all { it.getString("call_ref") == execution.getString("call_ref") })
                if (allowReplacement) {
                    check(marker.readText() == replacement)
                    check(execution.getString("dispatch_state") == "handler_handoff")
                    check(execution.getString("arguments") == A2AToolCallIdentity.canonicalArgumentsDigest(replacementArgs))
                } else {
                    check(!marker.exists())
                    check(execution.getString("dispatch_state") == "not_dispatched")
                }
            }
        } finally {
            AgentPermissionPolicy.setMode(originalMode)
        }
        receipt.putString("tool_hook_reapproval", "Agent requested a fresh decision for modified arguments; only the approved call ran")
    }

    private suspend fun exerciseChatRuntime(
        receipt: Bundle,
        subject: ConversationSubject,
        draft: io.github.mangi.nexo.data.repository.ConversationDraft,
    ) {
        val tool = "skills_list"
        val canonical = runFixtureTool(subject, draft.text, tool, JSONObject().put("query", "nexo-audit-no-matching-skill"),
            draft.sourcePluginIds, draft.sourcePluginRequestIds)
        val link = ApprovalAuditJournal.forPluginBridge(targetContext).records().single {
            it.optString("type") == "plugin_chat_run" && it.optString("run_id") == canonical
        }
        check(link.getJSONArray("request_ids").getString(0) == draft.sourcePluginRequestIds.single())
        val tools = ApprovalAuditJournal.get(targetContext).records().filter { it.optString("run_id") == canonical }
        val execution = tools.single { it.optString("type") == "execution_result" && it.optString("tool") == tool }
        check(execution.optString("outcome") == "returned" && execution.optString("dispatch_state") == "handler_handoff")
        check(execution.getJSONArray("source_plugin_ids").getString(0) == CHAT_ID)
        receipt.putString("chat_runtime", "page request linked to Runtime and the returned read-only tool receipt")
    }

    private suspend fun runFixtureTool(
        subject: ConversationSubject,
        prompt: String,
        tool: String,
        toolArguments: JSONObject,
        sourcePluginIds: Set<String> = emptySet(),
        sourcePluginRequestIds: Set<String> = emptySet(),
        approvals: List<Pair<String, Boolean>> = emptyList(),
        checkResult: (JSONObject) -> Unit = {},
    ): String {
        val fixtureProvider = "nexo-runtime-audit-${UUID.randomUUID()}"
        check(RuntimeConfigRepository.modelCandidateSettings().candidates.none { it.providerId == fixtureProvider }) {
            "Loopback fixture must not be in the global fallback order"
        }
        val runId = "run-${UUID.randomUUID()}"
        val canonical = NexoRunMapper.canonicalRunId(runId).value
        val controller = AgentRunController()
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 25_000
            val requests = FutureTask {
                repeat(3) { index ->
                    server.accept().use { connection ->
                        val request = readFixtureRequest(connection)
                        val messages = request.getJSONArray("messages")
                        check((0 until messages.length()).any {
                            messages.getJSONObject(it).optString("content") == prompt
                        }) { "Fixture prompt missing from request" }
                        check(sourcePluginRequestIds.none { messages.toString().contains(it) }) { "Audit ID reached the model" }
                        val choice = if (index < 2) {
                            val name = if (index == 0) "tool_activate" else tool
                            val callId = if (index == 0) "call_activate_probe" else "call_local_probe"
                            val arguments = if (index == 0) JSONObject().put("tool_id", tool)
                                else toolArguments
                            val tools = request.getJSONArray("tools")
                            check((0 until tools.length()).any {
                                tools.getJSONObject(it).getJSONObject("function").getString("name") == name
                            }) { "Fixture tool missing from request: $name" }
                            JSONObject("""{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant","tool_calls":[{
                                "id":"$callId","type":"function","function":{"name":"$name","arguments":${JSONObject.quote(arguments.toString())}}
                            }]}}""")
                        } else {
                            val toolResult = (0 until messages.length()).asSequence().map(messages::getJSONObject).singleOrNull { message ->
                                message.optString("role") == "tool" && message.optString("tool_call_id") == "call_local_probe"
                            }
                            check(toolResult != null) { "Fixture tool receipt missing from request" }
                            checkResult(JSONObject(toolResult.getString("content")))
                            JSONObject("""{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"Local audit complete"}}""")
                        }
                        writeFixtureResponse(connection, choice)
                    }
                }
            }
            Thread({
                requests.run()
                if (runCatching { requests.get() }.isFailure) controller.cancel()
            }, "runtime-audit-loopback").apply { isDaemon = true; start() }
            val request = AgentRuntimeWire.RunRequest(
                runId = runId, prompt = prompt, images = emptyList(), quietProgress = true,
                config = ModelConfig(
                    providerId = fixtureProvider, model = "fixture", apiKey = "fixture",
                    baseUrl = "http://127.0.0.1:${server.localPort}/v1", systemPrompt = "Local Android audit fixture",
                    browserTools = false, deviceDirectTools = false, subagentTools = false,
                    autoCompactionEnabled = false, contextWindow = 16_384, fromGlobalModelOrder = true,
                ),
                handoff = AgentRuntimeWire.EntryHandoff(runId, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                    AgentUiHandoffPayload(subject.id, sourcePluginIds = sourcePluginIds,
                        sourcePluginRequestIds = sourcePluginRequestIds).toJson()),
                toolPolicy = AgentToolPolicy(listOf(tool)),
            )
            val result = try {
                withTimeout(40_000L) {
                    coroutineScope {
                        val execution = async {
                            runInterruptible(Dispatchers.IO) {
                                AgentExecutionPort.run(targetContext, request, onEvent = {}, controller = controller)
                            }
                        }
                        try {
                            for ((text, approved) in approvals) {
                                val decision = NexoAppControlConfirmation.pending.filterNotNull().first {
                                    it.capabilityId == "runtime_tool:$tool" && ("run_id" to canonical) in it.parameters
                                }
                                check(("text" to text) in decision.parameters) { "Fixture approval arguments changed" }
                                check(if (approved) NexoAppControlConfirmation.approve(decision.id)
                                    else NexoAppControlConfirmation.reject(decision.id))
                            }
                            execution.await()
                        } finally {
                            controller.cancel()
                        }
                    }
                }
            } catch (failure: Exception) {
                if (requests.isDone) requests.get(1, TimeUnit.SECONDS)
                throw failure
            } finally {
                controller.cancel()
            }
            if (requests.isDone) requests.get(1, TimeUnit.SECONDS)
            check(result.ok && result.content.contains("Local audit complete")) { "Fixture Run failed: ${result.failureCode} ${result.error}" }
            requests.get(1, TimeUnit.SECONDS)
        }
        return canonical
    }

    private fun readFixtureRequest(connection: Socket): JSONObject {
        connection.soTimeout = 5_000
        val input = connection.source().buffer()
        val requestLine = input.readUtf8LineStrict(512)
        check(requestLine.startsWith("POST /v1/chat/completions ")) { "Unexpected fixture request path: $requestLine" }
        val headers = mutableMapOf<String, String>()
        repeat(32) {
            val line = input.readUtf8LineStrict(4096)
            if (line.isEmpty()) {
                val length = headers.getValue("content-length").toLong()
                check(length in 1..262_144) { "Unexpected fixture request size" }
                return JSONObject(input.readUtf8(length))
            }
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        error("Fixture headers exceed limit")
    }

    private fun writeFixtureResponse(connection: Socket, choice: JSONObject) {
        val response = JSONObject().put("choices", JSONArray().put(choice)).toString().toByteArray()
        connection.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${response.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(response)
            flush()
        }
    }

    private suspend fun evaluatePage(activity: ComponentActivity, script: String): String {
        val value = CompletableDeferred<String>()
        runOnMainSync {
            val view = findWebView(activity.window.decorView)
            if (view == null) value.complete("WebView not mounted")
            else view.evaluateJavascript(script) { result -> value.complete(result ?: "no JavaScript result") }
        }
        return value.await()
    }

    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view !is ViewGroup) return null
        return (0 until view.childCount).firstNotNullOfOrNull { findWebView(view.getChildAt(it)) }
    }

    private suspend fun exerciseMediaPermission(receipt: Bundle) {
        val id = "nexotest.pagecapture"
        val manager = Plugin2RuntimeManager.get(targetContext)
        check(manager.store.findRecord(id) == null) { "Media fixture ID already in use" }
        val dir = Files.createTempDirectory(targetContext.cacheDir.toPath(), "page-media-").toFile()
        var activity: ComponentActivity? = null
        try {
            File(dir, "plugin.json").writeText(
                """{"manifestVersion":1,"id":"$id","name":"Media fixture","version":"1.0.0",
                "miniApp":{"entry":"index.html","permissions":["camera","microphone"]},"contributes":{}}""",
            )
            File(dir, "index.html").writeText("""<!doctype html><title>Media fixture</title>
                <script>async function capture(kind, hold) {
                    window.captureResult = null;
                    try {
                        const stream = await navigator.mediaDevices.getUserMedia({[kind]: true});
                        const tracks = stream.getTracks();
                        window.captureResult = tracks.map(track => track.kind + '-' + track.readyState).join(',');
                        if (hold) window.activeStream = stream;
                        else tracks.forEach(track => track.stop());
                    } catch (error) { window.captureResult = error.name; }
                }</script>""")
            manager.store.recordPrivilegedApproval(manager.store.installFromDirectory(dir), true)
            val page = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
            activity = page
            runOnMainSync {
                page.setContent {
                    AgentAppTheme(appearance = AppearanceSettings(), applyInterfaceScale = false) {
                        NexoSettingsTheme { Plugin2PageHost(id, "index.html", onBack = {}) }
                    }
                }
            }
            uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            withTimeout(15_000) {
                while (evaluatePage(page, "typeof capture") != "\"function\"") delay(100)
            }
            suspend fun capture(kind: String, hold: Boolean = false) {
                evaluatePage(page, "capture(${JSONObject.quote(kind)}, $hold); void 0")
            }
            suspend fun result(): String = withTimeout(20_000) {
                var value = evaluatePage(page, "window.captureResult")
                while (value == "null") {
                    delay(100)
                    value = evaluatePage(page, "window.captureResult")
                }
                value
            }
            for (media in Plugin2PageMediaCapability.entries) {
                val kind = if (media == Plugin2PageMediaCapability.CAMERA) "video" else "audio"
                val perms = manager.permissionStore
                perms.setGrant(id, media.capability, false)
                capture(kind)
                val confirmation = withTimeoutOrNull(12_000) {
                    var button: AccessibilityNodeInfo? = null
                    while (button == null) {
                        button = uiAutomation.windows.asSequence().mapNotNull { it.root }
                            .filter { it.packageName == targetContext.packageName }
                            .flatMap(::accessibleNodes)
                            .firstOrNull { it.text?.toString() == "允许使用" || it.contentDescription?.toString() == "允许使用" }
                        if (button == null) delay(100)
                    }
                    button
                } ?: error("Missing plugin consent for $kind; page=${evaluatePage(page, "window.captureResult")}")
                perms.setGrant(id, media.capability, true)
                perms.setGrant(id, media.capability, false)
                check(clickPickerRow(confirmation))
                check(result() == "\"NotAllowedError\"") { "Old $kind plugin permission request was accepted" }
                check(!perms.isGranted(requireNotNull(manager.store.findRecord(id)), media.capability))
                receipt.putString("${kind}_stale_consent", "changed plugin permission invalidated the open consent")

                perms.setGrant(id, media.capability, true)
                if (page.checkSelfPermission(media.androidPermission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    capture(kind)
                    val allowOnce = withTimeoutOrNull(12_000) {
                        var button: AccessibilityNodeInfo? = null
                        while (button == null) {
                            val root = uiAutomation.rootInActiveWindow
                            if (root != null && root.packageName.toString().endsWith(".permissioncontroller")) {
                                button = accessibleNodes(root).firstOrNull {
                                    it.viewIdResourceName?.endsWith(":id/permission_allow_one_time_button") == true ||
                                        it.text?.toString() in setOf("Only this time", "仅在这一次", "仅限这一次")
                                }
                            }
                            if (button == null) delay(100)
                        }
                        button
                    } ?: error("Missing system permission dialog for $kind; window=${uiAutomation.rootInActiveWindow?.packageName}")
                    perms.setGrant(id, media.capability, false)
                    perms.setGrant(id, media.capability, true)
                    check(clickPickerRow(allowOnce))
                    check(result() == "\"NotAllowedError\"") { "Old $kind Android permission result was accepted" }
                    receipt.putString("${kind}_stale_android", "changed plugin permission invalidated Android's result")
                }
                val appOps = requireNotNull(page.getSystemService(AppOpsManager::class.java))
                val started = CompletableDeferred<Unit>()
                val ended = CompletableDeferred<Unit>()
                val op = requireNotNull(AppOpsManager.permissionToOp(media.androidPermission))
                val listener = AppOpsManager.OnOpActiveChangedListener { changed, uid, pkg, active ->
                    if (changed == op && uid == android.os.Process.myUid() && pkg == targetContext.packageName) {
                        if (active) started.complete(Unit) else if (started.isCompleted) ended.complete(Unit)
                    }
                }
                appOps.startWatchingActive(arrayOf(op), page.mainExecutor, listener)
                try {
                    capture(kind, hold = true)
                    val valid = result()
                    check(valid == "\"$kind-live\"") { "Fresh $kind request returned $valid" }
                    receipt.putString("${kind}_track", "obtained live track")
                    check(withTimeoutOrNull(8_000) { started.await(); true } == true) { "No active $op signal" }
                    check(!ended.isCompleted)
                    revokeMediaFromMenu(media.capability)
                    check(withTimeoutOrNull(8_000) { ended.await(); true } == true) { "No end of $op after revocation" }
                    withTimeout(8_000) {
                        while (evaluatePage(page, "typeof capture === 'function' && typeof window.activeStream === 'undefined'") != "true")
                            delay(100)
                    }
                    receipt.putString("${kind}_revoked", "Android reported end of capture and a fresh document loaded")
                    sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                } finally {
                    appOps.stopWatchingActive(listener)
                }
            }
        } finally {
            runOnMainSync { activity?.finish() }
            manager.permissionStore.clearForApp(id)
            manager.store.findRecord(id)?.let { manager.store.uninstall(id) }
            dir.deleteRecursively()
        }
    }

    private suspend fun revokeMediaFromMenu(capability: String) {
        fun nodes() = uiAutomation.windows.asSequence().mapNotNull { it.root }
            .filter { it.packageName == targetContext.packageName }.flatMap(::accessibleNodes)
        withTimeout(8_000) {
            while (!clickPickerRow(nodes().firstOrNull { it.contentDescription?.toString() == "应用菜单" })) delay(100)
        }
        val label = MiniAppPermissions.labelFor(capability)
        withTimeout(8_000) {
            while (true) {
                val controls = nodes().toList()
                val text = controls.firstOrNull { it.text?.toString() == label }
                if (text != null) {
                    val bounds = android.graphics.Rect().also { text.getBoundsInScreen(it) }
                    val description = controls.firstOrNull {
                        it.text?.toString()?.let { value -> value.startsWith("允许插件页面通过 WebView") && value.contains(label.removePrefix("使用")) } == true
                    }
                    val lowerBound = android.graphics.Rect().also { description?.getBoundsInScreen(it) }.bottom
                    val toggle = controls.singleOrNull { node ->
                        if (!node.isCheckable || !node.isChecked) return@singleOrNull false
                        val target = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                        target.left >= bounds.right && target.centerY() in bounds.top..lowerBound
                    }
                    if (clickPickerRow(toggle)) return@withTimeout
                }
                delay(100)
            }
        }
    }

    private suspend fun exerciseDocumentPicker(receipt: Bundle) {
        val manager = Plugin2RuntimeManager.get(targetContext)
        val store = manager.store
        val resolver = targetContext.contentResolver
        check(store.findRecord(DOCUMENT_ID) == null) { "Fixture ID already in use" }
        val source = Files.createTempDirectory(targetContext.cacheDir.toPath(), "document-picker-").toFile()
        val filename = "nexo-picker-${UUID.randomUUID()}.txt"
        val exportName = "nexo-export-${UUID.randomUUID()}.txt"
        val payload = "Nexo selected document fixture"
        val exportPayload = "Nexo exported document fixture"
        var fixtureUri: Uri? = null
        var exportedUri: Uri? = null
        var activity: DocumentPickerActivity? = null
        try {
            uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
            fixtureUri = uri
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(payload.toByteArray()) }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1)
            File(source, "index.html").writeText(
                """<!doctype html><title>Document picker fixture</title>
                    <script src="/__nexo/nexo.js"></script><script defer src="fixture.js"></script>""",
            )
            File(source, "fixture.js").writeText(
                """window.runDocument = function (operation, filename) {
                    window.documentResult = null;
                    var call;
                    if (operation === 'check') {
                        call = nexo.permissions.check('files.import', {action: 'files.import'});
                    } else if (operation === 'import') {
                        call = nexo.files.importFile({mimeTypes: ['text/plain']});
                    } else {
                        call = nexo.files.exportFile({filename: filename, content: ${JSONObject.quote(exportPayload)}});
                    }
                    call.then(function (result) { window.documentResult = result; }, function (error) {
                        window.documentResult = {code: error.code, error: error.message};
                    });
                };""",
            )
            File(source, "plugin.json").writeText(
                """{"manifestVersion":1,"id":"$DOCUMENT_ID","name":"Document picker fixture","version":"1.0.0",
                    "miniApp":{"entry":"index.html","permissions":["files.import","files.export"]},"contributes":{}}""",
            )
            store.recordPrivilegedApproval(store.installFromDirectory(source), granted = true)
            val permissions = manager.permissionStore
            permissions.setGrant(DOCUMENT_ID, MiniAppPermissions.FILES_IMPORT, false)
            permissions.setGrant(DOCUMENT_ID, MiniAppPermissions.FILES_EXPORT, true)
            val page = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as DocumentPickerActivity
            activity = page
            runOnMainSync {
                page.setContent {
                    AgentAppTheme(appearance = AppearanceSettings(), applyInterfaceScale = false) {
                        NexoSettingsTheme {
                            Plugin2PageHost(pluginId = DOCUMENT_ID, pagePath = "index.html", onBack = {})
                        }
                    }
                }
            }

            withTimeout(15_000L) {
                while (evaluatePage(page, "typeof window.runDocument") != "\"function\"") delay(100)
            }
            fun requestDocument(operation: String) {
                runOnMainSync {
                    val webView = requireNotNull(findWebView(page.window.decorView))
                    page.selectedDocument = null
                    webView.evaluateJavascript(
                        "window.runDocument(${JSONObject.quote(operation)}, ${JSONObject.quote(exportName)})", null,
                    )
                }
            }
            suspend fun launch(operation: String) {
                requestDocument(operation)
                val opened = withTimeoutOrNull(10_000L) {
                    while (pickerRoot() == null) delay(150)
                    true
                }
                check(opened == true) { "Picker did not open for $operation; active=${uiAutomation.rootInActiveWindow?.packageName}" }
            }
            suspend fun result(): JSONObject = withTimeout(10_000L) {
                var raw = evaluatePage(page, "window.documentResult")
                while (!raw.startsWith("{")) {
                    delay(100)
                    raw = evaluatePage(page, "window.documentResult")
                }
                JSONObject(raw)
            }

            requestDocument("import")
            val denied = result()
            check(denied.optString("code") == "PLUGIN2_PERMISSION_NOT_GRANTED" && pickerRoot() == null) {
                "Unapproved import did not stop before opening DocumentsUI: $denied"
            }
            receipt.putString("picker_unapproved", "import permission rejected before opening DocumentsUI")
            permissions.setGrant(DOCUMENT_ID, MiniAppPermissions.FILES_IMPORT, true)
            requestDocument("check")
            val availability = result()
            check(availability.optBoolean("available") && availability.optBoolean("requiresUserSelection"))
            check(pickerRoot() == null) { "A permission query cannot open DocumentsUI" }
            receipt.putString("picker_availability", "production SDK reports import readiness and still requires user selection")
            launch("import")
            selectPickerDocument(filename)
            val imported = result()
            check(imported.optBoolean("imported") && imported.optString("content") == payload) { "Import failed: $imported" }
            receipt.putString("picker_import", "production WebView received the selected fixture from DocumentsUI")

            launch("import")
            permissions.setGrant(DOCUMENT_ID, MiniAppPermissions.FILES_IMPORT, false)
            permissions.setGrant(DOCUMENT_ID, MiniAppPermissions.FILES_IMPORT, true)
            val stale = result()
            check(stale.optString("code") == "PLUGIN2_FILE_GRANT_CHANGED" && !stale.has("content") && pickerRoot() != null) {
                "Page did not deny the request while the picker was open: $stale"
            }
            selectPickerDocument(filename)
            withTimeout(8_000) { while (pickerRoot() != null || page.selectedDocument == null) delay(100) }
            check(result().toString() == stale.toString())
            launch("import")
            selectPickerDocument(filename)
            check(result().optString("content") == payload)
            receipt.putString("picker_revocation", "page denied before selection; late selection discarded; fresh import passed")

            launch("export")
            permissions.setGrant(DOCUMENT_ID, MiniAppPermissions.FILES_EXPORT, false)
            val revokedExport = result()
            check(revokedExport.optString("code") == "PLUGIN2_FILE_GRANT_CHANGED" && pickerRoot() != null)
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            withTimeout(8_000) { while (pickerRoot() != null) delay(100) }
            permissions.setGrant(DOCUMENT_ID, MiniAppPermissions.FILES_EXPORT, true)
            receipt.putString("picker_export_revocation", "page denied before destination selection; late cancellation drained")

            launch("export")
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            check(result().optBoolean("cancelled")) { "Export cancellation did not reach the WebView" }
            receipt.putString("picker_export_cancel", "production CreateDocument cancellation returned to the WebView")

            launch("export")
            savePickerDocument()
            val created = withTimeout(8_000L) {
                var uri = page.selectedDocument
                while (uri == null) {
                    delay(100)
                    uri = page.selectedDocument
                }
                uri
            }
            val name = resolver.query(created, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
            check(name == exportName) { "Unexpected export destination name" }
            exportedUri = created
            val exported = result()
            check(exported.optBoolean("exported") && exported.optInt("bytes") == exportPayload.toByteArray().size)
            check(resolver.openInputStream(created)?.bufferedReader()?.use { it.readText() } == exportPayload)
            receipt.putString("picker_export", "production WebView saved the fixture through CreateDocument")
        } finally {
            if (pickerRoot() != null) sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            val removedExport = exportedUri?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) }.getOrDefault(false) }
            runOnMainSync { activity?.finish() }
            fixtureUri?.let { resolver.delete(it, null, null) }
            manager.permissionStore.clearForApp(DOCUMENT_ID)
            store.findRecord(DOCUMENT_ID)?.let { store.uninstall(DOCUMENT_ID) }
            source.deleteRecursively()
            check(removedExport != false) { "Could not remove exported fixture" }
        }
    }

    private fun pickerRoot(): AccessibilityNodeInfo? =
        (sequenceOf(uiAutomation.rootInActiveWindow) + uiAutomation.windows.asSequence().map { it.root })
            .filterNotNull().firstOrNull { it.packageName?.toString()?.endsWith(".documentsui") == true }

    private suspend fun selectPickerDocument(filename: String) {
        withTimeout(10_000L) {
            while (true) {
                val row = pickerRoot()?.findAccessibilityNodeInfosByText(filename)?.firstOrNull { it.text?.toString() == filename }
                if (clickPickerRow(row)) return@withTimeout
                delay(150)
            }
        }
    }

    private suspend fun savePickerDocument() {
        val clicked = withTimeoutOrNull(10_000L) {
            while (true) {
                val button = pickerRoot()?.findAccessibilityNodeInfosByViewId("android:id/button1")?.firstOrNull()
                if (clickPickerRow(button)) return@withTimeoutOrNull true
                delay(150)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }
        check(clicked == true) { "CreateDocument Save button was not available" }
    }

    private fun clickPickerRow(start: AccessibilityNodeInfo?): Boolean {
        var node = start
        while (node != null) {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            node = node.parent
        }
        return false
    }

    private suspend fun exercise(receipt: Bundle) {
        val manager = Plugin2RuntimeManager.get(targetContext)
        check(manager.store.findRecord(ID) == null) { "Fixture ID already in use" }
        val dir = Files.createTempDirectory(targetContext.cacheDir.toPath(), "quickjs-device-").toFile()
        try {
            for (factor in 2..3) {
                val version = "1.0.$factor"
                val manifest = JSONObject("""{"manifestVersion":1,"id":"$ID","name":"Fixture","version":"$version",
                    "runtime":{"type":"quickjs","entry":"main.js"},"contributes":{"tools":[{"id":"multiply",
                    "title":"Multiply","description":"Multiply fixture input","handler":"multiply","inputSchema":"args.json"}]}}""")
                File(dir, "plugin.json").writeText(manifest.toString())
                File(dir, "args.json").writeText("""{"type":"object","properties":{"value":{"type":"integer"}},"required":["value"]}""")
                File(dir, "main.js").writeText("const handlers = {multiply: async (args) => ({value: args.value * $factor})};")
                val report = Plugin2Validator.validateDirectory(dir)
                check(report.ok) { report.errors.toString() }
                val commit = factor.toString().repeat(40)
                val project = GitHubPluginProject("fixture", "https://github.com/example/fixture/tree/$commit",
                    dir, requireNotNull(report.manifest), GitHubPluginProject.digest(dir))
                val sample = JSONObject().put("tool", "multiply").put("arguments", JSONObject().put("value", 7))
                val args = JSONObject().put("action", "install").put("plugin_id", ID).put("prepared_project", project.token)
                    .put("sample", sample)
                sample.put("expected", JSONObject().put("value", -1))
                val rejection = try {
                    Plugin2AgentTool.execute(targetContext, args, mapOf(project.token to project))
                    null
                } catch (error: IllegalArgumentException) { error }
                check(rejection?.message == "插件样例结果与预期不一致") { "Expected a sample mismatch: $rejection" }
                check(manager.store.findRecord(ID)?.version == if (factor == 2) null else "1.0.2")
                sample.put("expected", JSONObject().put("value", factor * 7))
                val result = JSONObject(Plugin2AgentTool.execute(targetContext, args, mapOf(project.token to project)))
                check(result.getBoolean("ok") && result.getString("verification") == "quickjs_sample_passed")
                if (factor == 2) {
                    val installed = requireNotNull(manager.store.findRecord(ID))
                    check(result.getString("status") == "installed_pending_approval")
                    check(manager.store.activeTools().none { it.plugin.id == ID })
                    manager.store.recordPrivilegedApproval(installed, granted = true)
                    receipt.putString("approval", "fixture hidden before approval, exposed after approval")
                } else {
                    check(result.getString("status") == "installed_operational")
                }
                val output = callInstalled(manager, 11)
                check(output == factor * 11)
                receipt.putString("version_$factor", "wrong sample rejected; verified 7 -> ${factor * 7}; installed 11 -> $output")
            }
            val restored = manager.store.rollback(ID)
            val output = callInstalled(manager, 13)
            check(restored.version == "1.0.2" && restored.sourcePath.endsWith("2".repeat(40)) && output == 26)
            receipt.putString("rollback", "${restored.version}: 13 -> $output")
        } finally {
            manager.store.findRecord(ID)?.let { manager.store.uninstall(ID) }
            dir.deleteRecursively()
        }
    }

    private suspend fun callInstalled(manager: Plugin2RuntimeManager, value: Int): Int {
        val entry = manager.store.activeTools().single { it.plugin.id == ID && it.tool.id == "multiply" }
        check(Plugin2ToolCatalog.isCurrent(entry, manager.store))
        return manager.invokeHandler(ID, entry.tool.handler, JSONObject().put("value", value)).getInt("value")
    }

    private suspend fun exerciseExport(receipt: Bundle, throughPage: Boolean = false) {
        val manager = Plugin2RuntimeManager.get(targetContext)
        val store = manager.store
        check(store.findRecord(CALLER_ID) == null && store.findRecord(PROVIDER_ID) == null)
        val temp = Files.createTempDirectory(targetContext.cacheDir.toPath(), "quickjs-export-device-").toFile()
        try {
            val caller = File(temp, "caller").apply { mkdir() }
            File(caller, "index.html").writeText("""<!doctype html><title>Fixture</title><script src="/__nexo/nexo.js"></script>""")
            File(caller, "plugin.json").writeText(JSONObject()
                .put("manifestVersion", 1).put("id", CALLER_ID).put("name", "Caller").put("version", "1.0.0")
                .put("contributes", JSONObject())
                .put("miniApp", JSONObject().put("entry", "index.html")
                    .put("permissions", JSONArray().put(MiniAppPermissions.TOOLS_INVOKE))).toString())
            store.recordPrivilegedApproval(store.installFromDirectory(caller), granted = true)
            manager.permissionStore.setGrant(CALLER_ID, MiniAppPermissions.TOOLS_INVOKE, true)

            val provider = File(temp, "provider").apply { mkdir() }
            File(provider, "main.js").writeText(
                "const handlers = {callFixture: args => ({value: args.value * 2, internal: 'fixture'})};",
            )
            File(provider, "args.json").writeText(
                """{"type":"object","properties":{"value":{"type":"integer"}},"required":["value"],"additionalProperties":false}""",
            )
            val tool = JSONObject().put("id", "fixture").put("title", "Fixture").put("description", "Double fixture input")
                .put("handler", "callFixture").put("inputSchema", "args.json")
                .put("export", JSONObject().put("contractVersion", 1).put("resultFields", JSONArray().put("value")))
            File(provider, "plugin.json").writeText(JSONObject()
                .put("manifestVersion", 1).put("id", PROVIDER_ID).put("name", "Provider").put("version", "1.0.0")
                .put("runtime", JSONObject().put("type", "quickjs").put("entry", "main.js"))
                .put("contributes", JSONObject().put("tools", JSONArray().put(tool))).toString())
            val record = store.recordPrivilegedApproval(store.installFromDirectory(provider), granted = true)
            val call = JSONObject().put("name", Plugin2Store.qualifyToolName(PROVIDER_ID, "fixture"))
                .put("providerId", PROVIDER_ID).put("providerVersion", record.version).put("contractVersion", 1)
                .put("args", JSONObject().put("value", 11))
            val broker = manager.capabilityBroker
            if (throughPage) {
                exerciseToolDialog(receipt, call)
                return
            }
            val denied = runCatching { broker.dispatch(CALLER_ID, "tools.invoke", call) }.exceptionOrNull()
            check((denied as? Plugin2InvocationDenied)?.code == "PLUGIN2_TOOL_APPROVAL_REQUIRED")
            val stale = runCatching {
                broker.dispatch(CALLER_ID, "tools.invoke", call, approveToolCall = {
                    manager.permissionStore.setGrant(CALLER_ID, MiniAppPermissions.TOOLS_INVOKE, false)
                    manager.permissionStore.setGrant(CALLER_ID, MiniAppPermissions.TOOLS_INVOKE, true)
                    true
                })
            }.exceptionOrNull()
            check((stale as? Plugin2InvocationDenied)?.code == "PLUGIN2_TOOL_GRANT_CHANGED")
            receipt.putString("tool_export_revocation", "an old approval could not use a renewed permission")
            val result = broker.dispatch(CALLER_ID, "tools.invoke", call, approveToolCall = { request ->
                check(request.requesterId == CALLER_ID && request.providerId == PROVIDER_ID)
                true
            }).getJSONObject("result")
            check(result.length() == 1 && result.getInt("value") == 22)
            receipt.putString("tool_export", "confirmation required; approved call returned only value=22")
        } finally {
            manager.permissionStore.setGrant(CALLER_ID, MiniAppPermissions.TOOLS_INVOKE, false)
            listOf(CALLER_ID, PROVIDER_ID).forEach { id -> store.findRecord(id)?.let { store.uninstall(id) } }
            temp.deleteRecursively()
        }
    }

    private suspend fun exerciseToolDialog(receipt: Bundle, call: JSONObject) {
        val page = startActivitySync(Intent(targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        try {
            runOnMainSync {
                page.setContent {
                    AgentAppTheme(appearance = AppearanceSettings(), applyInterfaceScale = false) {
                        NexoSettingsTheme { Plugin2PageHost(CALLER_ID, "index.html", onBack = {}) }
                    }
                }
            }
            uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            val journal = ApprovalAuditJournal.forPluginBridge(targetContext)
            fun records() = journal.records().filter { it.optString("type") == "plugin_tool_call" &&
                it.optString("source_plugin_id") == CALLER_ID && it.optString("target_plugin_id") == PROVIDER_ID }
            val oldIds = records().map { it.getString("request_id") }.toSet()
            val tool = call.getString("name")
            withTimeout(15_000) {
                while (evaluatePage(page, "typeof window.nexo?.tools?.invoke") != "\"function\"") delay(100)
            }
            for (allow in listOf(false, true, false)) {
                evaluatePage(page, """window.answer = null;
                    nexo.tools.invoke(${JSONObject.quote(tool)}, ${call.getJSONObject("args")}, $call)
                      .then(value => window.answer = value, err => window.answer = {code: err.code}); void 0""")
                val label = if (allow) "仅允许本次" else "拒绝"
                withTimeout(10_000) {
                    while (true) {
                        val nodes = uiAutomation.windows.asSequence().mapNotNull { it.root }
                            .filter { it.packageName == targetContext.packageName }.flatMap(::accessibleNodes).toList()
                        val summary = nodes.mapNotNull { it.text?.toString() }.firstOrNull {
                            it.contains(CALLER_ID) && it.contains(PROVIDER_ID) && it.contains(tool)
                        }
                        if (summary != null && clickPickerRow(nodes.firstOrNull { it.text?.toString() == label })) break
                        delay(100)
                    }
                }
                val answer = withTimeout(10_000) {
                    var raw = evaluatePage(page, "window.answer")
                    while (!raw.startsWith("{")) { delay(100); raw = evaluatePage(page, "window.answer") }
                    JSONObject(raw)
                }
                if (allow) {
                    val output = answer.getJSONObject("result")
                    check(output.length() == 1 && output.getInt("value") == 22)
                } else check(answer.optString("code") == "PLUGIN2_TOOL_APPROVAL_REQUIRED") { answer.toString() }
            }
            val byRequest = records().filter { it.getString("request_id") !in oldIds }.groupBy { it.getString("request_id") }
            val stages = byRequest.values.map { rows -> rows.map { it.getString("stage") } }
            check(stages.count { it == listOf("denied") } == 2 && stages.count { it == listOf("admitted", "result_ready") } == 1)
            receipt.putString("tool_dialog", "three real dialogs; deny, one approved IPC result, deny; three separate audit IDs")
        } finally {
            runOnMainSync { page.finish() }
        }
    }

    private fun exercisePageInspection(receipt: Bundle) {
        val store = Plugin2RuntimeManager.get(targetContext).store
        val page = Files.createTempDirectory(store.devRoot.toPath(), "page-audit-").toFile()
        try {
            File(page, "plugin.json").writeText(
                """{"manifestVersion":1,"id":"nexotest.webview","name":"Page probe","version":"1.0.0",
                    "contributes":{},"miniApp":{"entry":"index.html","permissions":[]}}""",
            )
            File(page, "index.html").writeText(
                """<!doctype html><title>Script not loaded</title><script src="local.js"></script>
                    <body><img src="https://resource-fixture.invalid/probe.png?fixture=do-not-log"></body>""",
            )
            File(page, "local.js").writeText("document.title = 'Local resource loaded';")
            val result = JSONObject(Plugin2PageInspector.inspect(targetContext, JSONObject()
                .put("path", page.absolutePath).put("page_path", "index.html")
                .put("read_image", false).put("wait_ms", 1000)).content)
            check(result.getBoolean("ok") && result.getBoolean("loaded")) { "Fixture page did not load" }
            check(result.getJSONObject("dom").getString("title") == "Local resource loaded")
            val errors = result.getJSONArray("resource_errors")
            check((0 until errors.length()).any {
                errors.getString(it) == "HTTP 403 RESOURCE_NOT_ALLOWED: resource-fixture.invalid"
            }) { "Expected structured denial in WebView: $errors" }
            check(!errors.toString().contains("do-not-log"))
            receipt.putString("webview_inspect", "local script ran; external image blocked with HTTP 403 RESOURCE_NOT_ALLOWED")
        } finally {
            page.deleteRecursively()
        }
    }

    private suspend fun exerciseDocumentTransfer(receipt: Bundle) {
        val manager = Plugin2RuntimeManager.get(targetContext)
        val store = manager.store
        check(store.findRecord(DOCUMENT_ID) == null)
        val source = Files.createTempDirectory(targetContext.cacheDir.toPath(), "document-plugin-").toFile()
        val shareRoot = File(targetContext.cacheDir, "workspace-share").apply { mkdirs() }
        val document = Files.createTempFile(shareRoot.toPath(), "document-audit-", ".txt").toFile()
        try {
            File(source, "index.html").writeText("<!doctype html><title>Document fixture</title>")
            File(source, "plugin.json").writeText(
                """{"manifestVersion":1,"id":"$DOCUMENT_ID","name":"Document fixture","version":"1.0.0",
                    "miniApp":{"entry":"index.html","permissions":["files.import","files.export"]},"contributes":{}}""",
            )
            val record = store.recordPrivilegedApproval(store.installFromDirectory(source), granted = true)
            val resolver = targetContext.contentResolver
            val uri = FileProvider.getUriForFile(targetContext, "${targetContext.packageName}.files", document)
            val broker = manager.capabilityBroker

            manager.permissionStore.setGrant(DOCUMENT_ID, MiniAppPermissions.FILES_EXPORT, true)
            val export = broker.authorizeDocumentTransfer(record, Plugin2DocumentTransfer.Operation.EXPORT)
            check(export.exportDocument(resolver, uri, "fixture document", false) {}.getBoolean("exported"))

            manager.permissionStore.setGrant(DOCUMENT_ID, MiniAppPermissions.FILES_IMPORT, true)
            val import = broker.authorizeDocumentTransfer(record, Plugin2DocumentTransfer.Operation.IMPORT)
            check(import.importDocument(resolver, uri) {}.getString("content") == "fixture document")

            val stale = broker.authorizeDocumentTransfer(record, Plugin2DocumentTransfer.Operation.EXPORT)
            manager.permissionStore.setGrant(DOCUMENT_ID, MiniAppPermissions.FILES_EXPORT, false)
            manager.permissionStore.setGrant(DOCUMENT_ID, MiniAppPermissions.FILES_EXPORT, true)
            val result = runCatching { stale.exportDocument(resolver, uri, "must not write", false) {} }
            check((result.exceptionOrNull() as? Plugin2InvocationDenied)?.code == "PLUGIN2_FILE_GRANT_CHANGED")
            check(document.readText() == "fixture document")
            receipt.putString("document_transfer", "Android content provider read and write passed; stale grant could not write")
            exerciseAgentFileReference(uri, receipt)

            val link = source.toPath().resolve("linked.html")
            Files.createSymbolicLink(link, source.toPath().resolve("index.html"))
            try {
                val validation = Plugin2Validator.validateDirectory(source)
                check(!validation.ok && validation.errors.any { it.contains("linked.html") })
                val installFailure = runCatching { store.installFromDirectory(source) }.exceptionOrNull()
                check(installFailure is IllegalArgumentException)
                check(store.findRecord(DOCUMENT_ID)?.installDir == record.installDir)
                receipt.putString("linked_package", "symbolic link rejected; installed record preserved")
            } finally {
                Files.deleteIfExists(link)
            }
        } finally {
            manager.permissionStore.clearForApp(DOCUMENT_ID)
            store.findRecord(DOCUMENT_ID)?.let { store.uninstall(DOCUMENT_ID) }
            source.deleteRecursively()
            document.delete()
        }
    }

    private fun exerciseAgentFileReference(uri: android.net.Uri, receipt: Bundle) {
        val gateway = AgentFileReferenceGateway(targetContext, AndroidAgentLogger, rootAvailable = { false })
        val reference = (gateway.resolveDocumentUri(uri, AgentFileReferenceKind.File)
            as AgentFileReferenceGateway.Resolution.Success).reference
        val file = File(reference.absolutePath)
        try {
            val workspace = TerminalPrivateStorage.workspace(targetContext.filesDir)
            val attached = setOf(reference.absolutePath)
            val mapping = requireNotNull(
                TerminalInputPathMapping.attachedInput(reference.absolutePath, workspace.absolutePath, null, attached),
            )
            check(mapping.guestPath.startsWith("/nexo-inputs/imports/"))
            check(mapping.hostFile(workspace)?.readText() == "fixture document")
            check(TerminalInputPathMapping.attachedInput(file.parentFile!!.path, workspace.absolutePath, null, attached) == null)
            receipt.putString("attachment_mapping", "content URI copied; exact attached file mapped to Linux")
            exerciseBoundReadInAndroidShell(file, workspace, receipt)
        } finally {
            file.delete()
            file.parentFile?.delete()
        }
    }

    private fun exerciseBoundReadInAndroidShell(file: File, workspace: File, receipt: Bundle) {
        val root = workspace.canonicalFile.path
        val path = file.canonicalFile.path
        fun identity(value: String): String = android.system.Os.stat(value).let { "${it.st_dev}:${it.st_ino}" }
        // The emulator cannot start the PRoot guest. Exercise the same commands in its system shell.
        val mapping = TerminalInputPathMapping.Input(root, root, path)
        val bound = ShellFileToolBackend.MountedInput(path, mapping, identity(root), identity(path))
        val supervisor = ShellProcessSupervisor(rootAvailable = { false })
        fun read(input: ShellFileToolBackend.MountedInput): JSONObject {
            val backend = ShellFileToolBackend("android", "user", root, root, mountedInput = input) { command, stdin, limit ->
                runOneShotShell(supervisor, "user", command, 5, stdin, maxOutputBytes = limit)
            }
            val operations = AgentFileOperations(backend)
            val first = JSONObject(operations.readFile(path, maxBytes = 7))
            if (!first.optBoolean("ok")) return first
            check(first.getString("content") == "fixture" && first.getLong("next_offset_bytes") == 7L)
            return JSONObject(operations.readFile(path, offsetBytes = 7, expectedRevision = first.getString("revision")))
        }
        val verified = read(bound)
        check(verified.optString("content") == " document") { "Verified descriptor read failed: $verified" }
        val mismatch = read(bound.copy(fileId = "0:0"))
        check(mismatch.optString("code") == "LINUX_INPUT_UNMAPPED" && !mismatch.has("content")) { mismatch.toString() }
        receipt.putString("attachment_descriptor", "Android shell verified opened file before reading and rejected mismatched identity")
    }

    private companion object {
        const val ID = "nexotest.quickjsdevice"
        const val CALLER_ID = "nexotest.exportcaller"
        const val PROVIDER_ID = "nexotest.exportprovider"
        const val DOCUMENT_ID = "nexotest.documenttransfer"
        const val CHAT_ID = "nexotest.chatpage"
    }
}
