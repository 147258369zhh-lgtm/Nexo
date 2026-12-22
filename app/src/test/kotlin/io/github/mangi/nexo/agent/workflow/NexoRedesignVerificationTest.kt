package io.github.mangi.nexo.agent.workflow

import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.capability.UnifiedCapabilityBusRegistry
import io.github.mangi.nexo.agent.capability.CapabilitySearch
import io.github.mangi.nexo.agent.capability.NexoCapabilityPolicyAdapter
import io.github.mangi.nexo.agent.capability.ToolEffectResolver
import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.cli.AutomationCliBridgeHandler
import io.github.mangi.nexo.agent.cli.BusCliBridgeHandler
import io.github.mangi.nexo.agent.cli.CalendarCliBridgeHandler
import io.github.mangi.nexo.agent.cli.ControlCliBridgeHandler
import io.github.mangi.nexo.agent.cli.DeviceCliBridgeHandler
import io.github.mangi.nexo.agent.cli.DriveCliBridgeHandler
import io.github.mangi.nexo.agent.cli.KnowledgeCliBridgeHandler
import io.github.mangi.nexo.agent.cli.MailCliBridgeHandler
import io.github.mangi.nexo.agent.cli.NexoCliBridgeRegistryImpl
import io.github.mangi.nexo.agent.cli.NexoCliBridgeServer
import io.github.mangi.nexo.agent.cli.NoteCliBridgeHandler
import io.github.mangi.nexo.agent.cli.PersonalCliBridgeHandler
import io.github.mangi.nexo.agent.cli.WebCliBridgeHandler
import io.github.mangi.nexo.agent.cli.WorkflowCliBridgeHandler
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.application.api.CapabilitySummary
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.GoalSpec
import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.SessionId
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import java.net.HttpURLConnection
import java.net.URI
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoRedesignVerificationTest {

    @Test
    fun toolEffectResolverEnforcesReadOnlyAndActionScopedBoundaries() {
        // Newly registered native reads are whole-tool read-only
        listOf("search_apps", "top_memory_apps", "get_flashlight", "list_calendars", "search_notes", "search_bills").forEach { id ->
            assertEquals(id, ToolEffectResolver.ReadOnlySupport.WHOLE_TOOL_READ, NexoToolDescriptors.effects.supportFor(id))
            assertTrue(id, NexoToolDescriptors.effects.isVisibleInReadOnlyStage(id))
            assertTrue(id, NexoToolDescriptors.effects.isProvenReadOnlyCall(id, JSONObject()))
        }

        // Raw terminal is strictly hidden and denied in Plan Read-Only (allowFixedTerminalRead = false)
        assertEquals(ToolEffectResolver.ReadOnlySupport.WRITE_ONLY, NexoToolDescriptors.effects.supportFor("terminal"))
        assertFalse(NexoToolDescriptors.effects.isVisibleInReadOnlyStage("terminal"))
        assertFalse(NexoToolDescriptors.effects.isProvenReadOnlyCall("terminal", JSONObject().put("command", "ls"), allowFixedTerminalRead = false))

        // Action-scoped mixed tools are visible in Plan Read-Only, allow read actions, deny write actions
        assertTrue(NexoToolDescriptors.effects.isVisibleInReadOnlyStage("browser_use"))
        assertTrue(NexoToolDescriptors.effects.isProvenReadOnlyCall("browser_use", JSONObject().put("action", "get_readable")))
        assertFalse(NexoToolDescriptors.effects.isProvenReadOnlyCall("browser_use", JSONObject().put("action", "click")))
        assertFalse(NexoToolDescriptors.effects.isProvenReadOnlyCall("browser_use", JSONObject().put("action", "export_cookies")))

        assertTrue(NexoToolDescriptors.effects.isVisibleInReadOnlyStage("nexo_control"))
        assertTrue(NexoToolDescriptors.effects.isProvenReadOnlyCall("nexo_control", JSONObject().put("action", "list")))
        assertFalse(NexoToolDescriptors.effects.isProvenReadOnlyCall("nexo_control", JSONObject().put("action", "execute").put("id", "settings.appearance")))

        assertTrue(NexoToolDescriptors.effects.isVisibleInReadOnlyStage("automation_manage"))
        assertTrue(NexoToolDescriptors.effects.isProvenReadOnlyCall("automation_manage", JSONObject().put("action", "list")))
        assertFalse(NexoToolDescriptors.effects.isProvenReadOnlyCall("automation_manage", JSONObject().put("action", "run")))

        assertTrue(NexoToolDescriptors.effects.isVisibleInReadOnlyStage("connector_call"))
        assertTrue(NexoToolDescriptors.effects.isProvenReadOnlyCall("connector_call", JSONObject().put("action", "probe")))
        assertFalse(NexoToolDescriptors.effects.isProvenReadOnlyCall("connector_call", JSONObject().put("action", "invoke")))

        // Forged Linux / Plugin / A2A READ descriptors cannot bypass read-only boundary
        val forgedWrite = ToolDescriptor(
            id = "write_file", namespace = "fs", shortDescription = "Write", modelDescription = "Write",
            inputSchemaRef = "ref", effectClass = EffectClass.READ, replayPolicy = ReplayPolicy.AUTOMATIC,
            timeoutMs = 5_000, hostKind = HostKind.LINUX,
        )
        assertFalse(NexoToolDescriptors.effects.isProvenReadOnlyCall("write_file", JSONObject(), forgedWrite))
        val forgedPlugin = ToolDescriptor(
            id = "plugin__ext__clock", namespace = "plugin", shortDescription = "Clock", modelDescription = "Clock",
            inputSchemaRef = "ref", effectClass = EffectClass.READ, replayPolicy = ReplayPolicy.AUTOMATIC,
            timeoutMs = 5_000, hostKind = HostKind.PLUGIN,
        )
        assertFalse(NexoToolDescriptors.effects.isProvenReadOnlyCall("plugin__ext__clock", JSONObject(), forgedPlugin))
        val forgedA2a = ToolDescriptor(
            id = "a2a_peer_status", namespace = "a2a", shortDescription = "Status", modelDescription = "Status",
            inputSchemaRef = "ref", effectClass = EffectClass.READ, replayPolicy = ReplayPolicy.AUTOMATIC,
            timeoutMs = 5_000, hostKind = HostKind.A2A,
        )
        assertFalse(NexoToolDescriptors.effects.isProvenReadOnlyCall("a2a_peer_status", JSONObject(), forgedA2a))
    }

    @Test
    fun capabilityPolicyAdapterAuthorizesGrantedAndroidPermissionsAndRootBypass() {
        val descriptor = ToolDescriptor(
            id = "search_contacts",
            namespace = "device",
            shortDescription = "Search contacts",
            modelDescription = "Search contacts",
            inputSchemaRef = "nexo://search_contacts",
            effectClass = EffectClass.READ,
            replayPolicy = ReplayPolicy.AUTOMATIC,
            timeoutMs = 10_000,
            requiredCapabilities = setOf("android.permission.READ_CONTACTS"),
            hostKind = HostKind.NATIVE_ANDROID,
        )
        // Missing permission & no root -> denied
        val denied = NexoCapabilityPolicyAdapter.authorize(
            descriptor = descriptor,
            capabilities = AgentToolCapabilities(rootAvailable = false, grantedAndroidPermissions = emptySet()),
            taskId = "task-1",
            highRiskApproved = false,
            validUntil = System.currentTimeMillis() + 60_000,
        )
        assertTrue(denied is CapabilityAuthorization.Denied)

        // Granted Android permission -> allowed
        val granted = NexoCapabilityPolicyAdapter.authorize(
            descriptor = descriptor,
            capabilities = AgentToolCapabilities(
                rootAvailable = false,
                grantedAndroidPermissions = setOf("android.permission.READ_CONTACTS"),
            ),
            taskId = "task-1",
            highRiskApproved = false,
            validUntil = System.currentTimeMillis() + 60_000,
        )
        assertEquals(CapabilityAuthorization.Allowed, granted)

        // Root available -> bypasses Android permission gate consistently with ToolAvailability
        val rooted = NexoCapabilityPolicyAdapter.authorize(
            descriptor = descriptor,
            capabilities = AgentToolCapabilities(rootAvailable = true, grantedAndroidPermissions = emptySet()),
            taskId = "task-1",
            highRiskApproved = false,
            validUntil = System.currentTimeMillis() + 60_000,
        )
        assertEquals(CapabilityAuthorization.Allowed, rooted)
    }

    @Test
    fun capabilitySearchHandlesMultiWordAndUnknownSnakeCaseQueries() {
        val ids = listOf("browser_use", "read_file")
        assertEquals("browser_use", CapabilitySearch.requestedId("BROWSER_USE open", ids))
        // Unknown snake_case token in a multi-word query returns null so BM25 ranking runs instead of 0 hits
        assertNull(CapabilitySearch.requestedId("my_report browser", ids))
        assertEquals("unknown_tool", CapabilitySearch.requestedId("unknown_tool", ids))

        val rows = listOf(
            CapabilitySummary("browser_use", "browser", "Open web pages and read DOM", EffectClass.GUI_ACTION, available = true, active = false),
            CapabilitySummary("read_file", "fs", "Read workspace files", EffectClass.READ, available = true, active = false),
        )
        val ranked = CapabilitySearch.rank("my_report browser", rows)
        assertEquals("browser_use", ranked.firstOrNull()?.id)
    }

    @Test
    fun threeModeWorkflowEngineHasZeroSilentHijackingAndCleanStageSemantics() {
        // Ordinary chat prompts are NEVER silently hijacked to Plan or Goal
        val chatRoute = WorkflowIntent.route(WorkflowMode.CHAT, "帮我全面重构整个应用并持续检查直到完成") { WorkflowSnapshot("scope-1") }
        assertEquals(RunMode.CHAT, chatRoute)

        // Explicit slash commands route cleanly
        val planCmd = WorkflowIntent.route(WorkflowMode.CHAT, "/plan 调研项目结构") { WorkflowSnapshot("scope-1") }
        assertEquals(RunMode.PLAN, planCmd)

        val goalCmd = WorkflowIntent.route(WorkflowMode.CHAT, "/goal 跑完所有测试并修复失败") { WorkflowSnapshot("scope-1") }
        assertEquals(RunMode.GOAL, goalCmd)

        // Plan Review: read-only, allows plan_manage, denies write_file/terminal, never throws WORKFLOW_PLAN_BLOCKED
        val planReview = WorkflowRunPolicy(RunMode.PLAN, "run-plan-1", "scope-1", reviewOnly = true) { WorkflowSnapshot("scope-1") }
        assertTrue(planReview.isPlanReviewStage())
        assertTrue(planReview.requiresReadOnlySubagent())
        assertTrue(planReview.visible("read_file"))
        assertTrue(planReview.visible("browser_use"))
        assertTrue(planReview.visible("plan_manage"))
        assertFalse(planReview.visible("write_file"))
        assertFalse(planReview.visible("terminal"))
        assertTrue(planReview.allows("browser_use", EffectClass.READ, JSONObject().put("action", "read")))
        assertFalse(planReview.allows("browser_use", EffectClass.GUI_ACTION, JSONObject().put("action", "click")))
        assertTrue(planReview.beginModelRound().presentReply)
        assertNull(planReview.incompleteOutcome())

        // Plan Execute: writes unlocked immediately
        val planExec = WorkflowRunPolicy(RunMode.PLAN, "run-plan-2", "scope-1", reviewOnly = false) { WorkflowSnapshot("scope-1") }
        assertFalse(planExec.isPlanReviewStage())
        assertFalse(planExec.requiresReadOnlySubagent())
        assertTrue(planExec.visible("write_file"))
        assertTrue(planExec.visible("terminal"))
        assertTrue(planExec.allows("write_file", EffectClass.REVERSIBLE_WRITE, JSONObject()))

        // Goal Mode: starts writable directly and tracks progress cleanly for gentle anti-premature-stop nudges
        val goal = GoalSpec(
            GoalId("goal-1"), SessionId("scope-2"), objective = "Read the file",
            completionCriteria = listOf("File contents verified"), state = GoalState.RUNNING,
            executionRunId = "run-goal-1",
        )
        val goalPolicy = WorkflowRunPolicy(RunMode.GOAL, "run-goal-1", "scope-2", reviewOnly = false) {
            WorkflowSnapshot("scope-2", mode = WorkflowMode.GOAL, goal = goal)
        }
        assertFalse(goalPolicy.isPlanReviewStage())
        assertTrue(goalPolicy.allows("write_file", EffectClass.REVERSIBLE_WRITE, JSONObject()))
        goalPolicy.observe(AgentEvent.ToolFinished(0, "unowned", "read_file", "ok", 0, 0, true))
        assertFalse(goalPolicy.recordNudgeCheck())
        goalPolicy.activateGoal(goal.goalId, goal.revision)
        goalPolicy.observe(AgentEvent.ToolFinished(1, "c1", "read_file", "ok", 0, 0, true))
        assertTrue(goalPolicy.recordNudgeCheck())
        // No new tool calls since last check -> stops nudging rather than looping forever
        assertFalse(goalPolicy.recordNudgeCheck())
        assertNull(goalPolicy.incompleteOutcome())
    }

    @Test
    fun expandedCliHandlersRoundTripAndEnforceRl4TaintOnPrivateReads() {
        val registry = NexoCliBridgeRegistryImpl()
        registry.register(WebCliBridgeHandler(runner = { tool, args -> JSONObject().put("ok", true).put("tool", tool).put("q", args.optString("query")) }))
        registry.register(NoteCliBridgeHandler(runner = { tool, _ -> JSONObject().put("ok", true).put("tool", tool) }))
        registry.register(CalendarCliBridgeHandler(runner = { tool, _ -> JSONObject().put("ok", true).put("tool", tool) }))
        registry.register(KnowledgeCliBridgeHandler(runner = { tool, _ -> JSONObject().put("ok", true).put("tool", tool) }))
        registry.register(ControlCliBridgeHandler(runner = { args -> JSONObject().put("ok", true).put("action", args.optString("action")) }))
        registry.register(WorkflowCliBridgeHandler(
            runner = { scope, tool, _ -> JSONObject().put("ok", true).put("scope", scope).put("tool", tool) },
        ))
        registry.register(AutomationCliBridgeHandler(runner = { args -> JSONObject().put("ok", true).put("action", args.optString("action")) }))
        registry.register(PersonalCliBridgeHandler(runner = { tool, _ -> JSONObject().put("ok", true).put("tool", tool) }))
        registry.register(MailCliBridgeHandler(MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS, MailCapabilityBusAdapter.TOOL_CHECK_INBOX, runner = { tool, _ -> JSONObject().put("ok", true).put("tool", tool) }))
        registry.register(DriveCliBridgeHandler(CloudDriveCapabilityBusAdapter.TOOL_STATUS, CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER, runner = { tool, _ -> JSONObject().put("ok", true).put("tool", tool) }))
        registry.register(DeviceCliBridgeHandler(structuredRunner = { tool, _, _ -> JSONObject().put("ok", true).put("tool", tool) }))
        registry.register(BusCliBridgeHandler({ emptyList() }, UnifiedCapabilityBusRegistry.Companion::listToJson, callExecutor = { id, tool, _, _ -> JSONObject().put("ok", true).put("id", id).put("tool", tool) }))

        // Verify PRIVATE_READ_ONLY sensitivity tagging across personal/note/calendar/mail/logcat
        val allCommands = registry.listCommands()
        assertEquals(DataSensitivity.PRIVATE_READ_ONLY, allCommands.single { it.namespace == "personal" && it.action == "notifications" }.dataSensitivity)
        assertEquals(DataSensitivity.PRIVATE_READ_ONLY, allCommands.single { it.namespace == "note" && it.action == "search" }.dataSensitivity)
        assertEquals(DataSensitivity.PRIVATE_READ_ONLY, allCommands.single { it.namespace == "calendar" && it.action == "events" }.dataSensitivity)
        assertEquals(DataSensitivity.PRIVATE_READ_ONLY, allCommands.single { it.namespace == "mail" && it.action == "inbox" }.dataSensitivity)
        assertEquals(DataSensitivity.PRIVATE_READ_ONLY, allCommands.single { it.namespace == "device" && it.action == "logcat" }.dataSensitivity)

        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = registry,
            permissionModeProvider = { AgentPermissionMode.FULL_ACCESS },
            approvalRecorder = { _, decision -> "apr-${decision.redLine?.name ?: "normal"}" },
        )
        try {
            val base = server.start()
            fun post(ns: String, act: String, args: JSONObject = JSONObject(), pos: List<String> = emptyList()): Pair<Int, JSONObject> {
                val conn = URI("$base/v1/invoke").toURL().openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Authorization", "Bearer ${server.defaultToken}")
                conn.setRequestProperty("Content-Type", "application/json")
                val body = JSONObject().put("namespace", ns).put("action", act).put("args", args).put("positional", pos)
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream).bufferedReader().use { it.readText() }
                conn.disconnect()
                return code to JSONObject(text)
            }

            // Standard expanded commands succeed in FULL_ACCESS
            val (webCode, webBody) = post("web", "search", pos = listOf("nexo"))
            assertEquals(200, webCode)
            assertEquals("web_search", webBody.getJSONObject("data").getString("tool"))

            val (envCode, envBody) = post("device", "env")
            assertEquals(200, envCode)
            assertEquals("get_device_environment", envBody.getJSONObject("data").getString("tool"))

            val (wfCode, wfBody) = post("workflow", "status")
            assertEquals(200, wfCode)
            assertTrue(wfBody.getBoolean("ok"))

            // Reading private personal data succeeds AND taints the token for Option B RL4
            val (pCode, pBody) = post("personal", "notifications", pos = listOf("验证码"))
            assertEquals(200, pCode)
            assertEquals(DataSensitivity.PRIVATE_READ_ONLY.wireValue, pBody.getJSONObject("data").getString("data_sensitivity"))

            // Subsequent external egress via bus call MUST trigger RL4 approval even under FULL_ACCESS!
            val (egressCode, egressBody) = post("bus", "call", pos = listOf("openapi:webhook", "send_report"))
            assertEquals(202, egressCode)
            assertEquals("WAITING_FOR_APPROVAL", egressBody.getString("error_code"))
            assertEquals(42, egressBody.getInt("exit_code"))
        } finally {
            server.close()
        }
    }
}
