package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.AgentLoop
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.AgentToolCatalog
import io.github.mangi.nexo.agent.model.AgentTraceFormatter
import io.github.mangi.nexo.agent.model.EndpointKind
import io.github.mangi.nexo.agent.model.ProviderCapabilities
import io.github.mangi.nexo.agent.model.ProviderEvent
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.model.ProviderResponse
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SubagentTest {
    @Test
    fun permissionCategoriesCoverEveryCatalogToolAndPreserveExplicitEmptySelection() {
        assertEquals(
            SubagentPermissionCatalog.allTools,
            SubagentPermissionCatalog.categories.flatMapTo(linkedSetOf()) { it.tools },
        )
        assertTrue(SubagentPermissionCatalog.categories.any { it.risk == SubagentPermissionCategory.Risk.READ })
        assertTrue(SubagentPermissionCatalog.categories.any { it.risk == SubagentPermissionCategory.Risk.WRITE })
        assertTrue(SubagentPermissionCatalog.categories.any { it.risk == SubagentPermissionCategory.Risk.DESTRUCTIVE })
        assertTrue(SubagentPermissionCatalog.normalizeSavedTools(emptySet()).isEmpty())
        assertEquals(
            listOf("*"),
            SubagentPermissionCatalog.normalizeSavedTools(SubagentPermissionCatalog.allTools),
        )
    }

    @Test
    fun builtinProfilesEnforceReadOnlyAndForbidRecursiveOrGuiTools() {
        val fullCatalog = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceDirectTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            skillGitHubDiscovery = true,
            memoryTools = true,
            capabilities = AgentToolCapabilities(rootAvailable = true),
        ).also { it.put(AgentSubagentToolCatalog.schema()) }

        SubagentProfile.BUILTIN_PROFILES.forEach { profile ->
            val allowed = profile.filterTools(fullCatalog).toolNames()
            assertFalse("subagent" in allowed)
            assertFalse("observe_screen" in allowed)
            assertFalse("tap_element" in allowed)
            assertFalse("type_text" in allowed)
            assertFalse("browser_use" in allowed)
            assertFalse("memory_write" in allowed)
            assertTrue("read_file" in allowed)
            assertTrue("glob_files" in allowed)
            assertTrue("grep_files" in allowed)
            assertFalse("schedule_create" in allowed)
            if (profile.name != "personal-assistant") assertFalse("search_messages" in allowed)
        }

        val exploreTools = SubagentProfile.EXPLORE.filterTools(fullCatalog).toolNames()
        assertFalse("write_file" in exploreTools)
        assertFalse("edit_file" in exploreTools)
        assertFalse("terminal" in exploreTools)

        val planTools = SubagentProfile.PLAN.filterTools(fullCatalog).toolNames()
        assertFalse("write_file" in planTools)
        assertFalse("edit_file" in planTools)
        assertFalse("terminal" in planTools)

        val coderTools = SubagentProfile.CODER.filterTools(fullCatalog).toolNames()
        assertTrue("write_file" in coderTools)
        assertTrue("edit_file" in coderTools)
        assertTrue("terminal" in coderTools)
        assertEquals(13, SubagentProfile.BUILTIN_PROFILES.size)
        assertTrue(SubagentProfile.BUILTIN_NAMES.containsAll(setOf("explore", "coder", "plan", "meeting-host")))
        assertTrue(SubagentProfile.resolve("research").isToolAllowed("web_search"))
        assertFalse(SubagentProfile.EXPLORE.isToolAllowed("web_search"))
        assertTrue(SubagentProfile.resolve("personal-assistant").isToolAllowed("search_messages"))
        val personalTools = SubagentProfile.resolve("personal-assistant").filterTools(fullCatalog).toolNames()
        assertTrue(personalTools.containsAll(setOf("search_messages", "search_contacts", "search_calendar_events", "summarize_bills")))
        val uncategorizedPersonalTools = personalTools - setOf(
            "read_file", "file_sha256", "stat_file", "list_directory", "glob_files", "grep_files", "read_image",
            "project_workspace_status", "memory_get", "memory_search", "character_memory_get",
            "skills_list", "skills_read", "skills_read_resource",
        ) - SubagentPermissionCatalog.category("personal-read")!!.tools
        assertTrue("Uncategorized personal-read tools: $uncategorizedPersonalTools", uncategorizedPersonalTools.isEmpty())
        assertFalse("set_alarm" in personalTools)
        assertFalse("set_setting" in personalTools)
        assertFalse(SubagentProfile.resolve("device-diagnostics").isToolAllowed("search_messages"))
        assertTrue(SubagentProfile.CODER.isToolAllowed("mcp_repository_edit"))
    }

    @Test
    fun subagentSchemaExposesExplicitModelAndReasoningOverrides() {
        val schema = AgentSubagentToolCatalog.schema()
        val properties = schema.getJSONObject("function")
            .getJSONObject("parameters")
            .getJSONObject("properties")
        assertTrue(properties.has("provider_id"))
        assertTrue(properties.has("model_id"))
        assertTrue(properties.has("reasoning_effort"))
    }

    @Test
    fun customProfileDescriptionAndUsageRoundTripQuotedYaml() {
        val directory = java.nio.file.Files.createTempDirectory("nexo-profile-yaml").toFile()
        try {
            val description = "查找: \"A#B\" 和 C:\\work"
            val whenToUse = "检索路径 C:\\work # 汇总"
            SubagentProfileCatalog.saveCustomProfile("yaml-fixture", description, "Fixture role", whenToUse,
                agentsDir = directory)
            val saved = SubagentProfileCatalog.listAll(directory).single { it.name == "yaml-fixture" }
            assertEquals(description, saved.summary)
            assertEquals(whenToUse, saved.whenToUse)
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun newBuiltinNamesDoNotHideOrPreventEditingOlderCustomProfiles() {
        val directory = java.nio.file.Files.createTempDirectory("nexo-profile-compat").toFile()
        try {
            java.io.File(directory, "research.md").writeText("""
                ---
                name: research
                description: 原有用户研究员
                tools: read_file
                ---
                保留用户职责。
            """.trimIndent())
            val old = SubagentProfileCatalog.listAll(directory).single { it.name == "research" }
            assertFalse(old.builtin)
            assertEquals("保留用户职责。", old.roleInstruction)
            SubagentProfileCatalog.saveCustomProfile("research", "原有用户研究员", "已更新用户职责。", agentsDir = directory)
            assertEquals("已更新用户职责。", SubagentProfileCatalog.listAll(directory).single { it.name == "research" }.roleInstruction)
        } finally { directory.deleteRecursively() }
    }

    @Test
    fun modelToolRequestsCannotExpandConfiguredPrivileges() {
        val exploration = SubagentProfile.resolve("explore", catalog = listOf(SubagentProfile.EXPLORE),
            customTools = listOf("read_file", "write_file", "mcp_*"))
        assertTrue(exploration.isToolAllowed("read_file"))
        assertFalse(exploration.isToolAllowed("write_file"))
        assertFalse(exploration.isToolAllowed("mcp_external_write"))
        val configured = exploration.withRuntimeToolPolicy(listOf("read_file", "grep_files"), emptySet())
        assertTrue(configured.isToolAllowed("read_file"))
        assertFalse(configured.isToolAllowed("grep_files"))
        assertFalse(configured.withRequestedTools(listOf("write_file")).isToolAllowed("write_file"))
        assertFalse(exploration.withRequestedTools(emptyList()).isToolAllowed("read_file"))
    }

    @Test
    fun longSubagentSnapshotRemainsDecodableAtTheWireLimit() {
        val escaped = "\u0000\n\"😀".repeat(9_000)
        val steps = List(80) { index ->
            SubagentStepSnapshot("step-$index", SubagentStepSnapshot.KIND_TOOL, detail = escaped)
        }
        val encoded = SubagentActivitySnapshot(subagentId = "sub_1", output = escaped, prompt = escaped, steps = steps,
            status = SubagentActivitySnapshot.STATUS_COMPLETED).encodeForWire()
        assertTrue(encoded.length <= 15_000)
        val decoded = requireNotNull(SubagentActivitySnapshot.decode(encoded))
        assertEquals("sub_1", decoded.subagentId)
        assertEquals(SubagentActivitySnapshot.STATUS_COMPLETED, decoded.status)
        assertTrue(decoded.steps.size <= 24)
    }

    @Test
    fun retainedSubagentHistoryStartsOnAUserTurnAfterTrimming() {
        val key = java.util.UUID.randomUUID().toString()
        val entry = SubagentSessionStore.create(key, SubagentProfile.EXPLORE)
        val history = List(31) { turn -> listOf("user", "assistant", "tool", "assistant").map {
            ConversationMessage(role = it, content = "$turn-$it")
        } }.flatten()
        SubagentSessionStore.complete(key, entry, history)
        assertTrue(entry.history.size <= 64)
        assertEquals("user", entry.history.first().role)
        assertEquals(history.last(), entry.history.last())
        assertFalse(entry.running.get())
    }

    @Test
    fun activeAttemptSurvivesEvictionAndIgnoresLateCompletionAfterResume() {
        val store = SubagentSessionStore
        val key = java.util.UUID.randomUUID().toString()
        val first = store.create(key, SubagentProfile.EXPLORE)
        repeat(17) {
            val other = store.create("$key.$it", SubagentProfile.EXPLORE)
            store.complete("$key.$it", other, emptyList())
        }
        val second = store.create(key, SubagentProfile.CODER)
        assertTrue(first.subagentId != second.subagentId)
        assertTrue(store.get(key, first.subagentId) === first)
        store.releaseRunning(key, first)
        val resumed = requireNotNull(store.resume(key, first))
        assertTrue(store.resume(key, first) == null)
        store.complete(key, first, listOf(ConversationMessage(role = "user", content = "late")))
        store.releaseRunning(key, first)
        assertTrue(resumed.running.get() && second.running.get())
        assertTrue(resumed.history.isEmpty() && second.history.isEmpty())
        store.releaseRunning(key, resumed)
        store.releaseRunning(key, second)
    }

    @Test
    fun runtimeToolPolicyCanOverrideProfileAllowlistAndAddDenyRules() {
        val profile = SubagentProfile.EXPLORE.withRuntimeToolPolicy(
            toolsOverride = listOf("grep_files", "read_file"),
            additionalDisallowedTools = setOf("read_file"),
        )

        assertTrue(profile.isToolAllowed("grep_files"))
        assertFalse(profile.isToolAllowed("read_file"))
        assertFalse(profile.isToolAllowed("web_search"))
    }

    @Test
    fun customSubagentProfileCanBeSavedDiscoveredAndFilteredSafely() {
        val tempDir = java.nio.file.Files.createTempDirectory("nexo-subagent-test").toFile()
        try {
            val saved = SubagentProfileCatalog.saveCustomProfile(
                name = "bill-analyzer",
                description = "专门检索与汇总个人账单与订单",
                whenToUse = "当用户需要统计账单或查询订单时使用",
                tools = listOf("summarize_bills", "search_personal_orders", "observe_screen", "subagent"),
                prompt = "你是专门负责账单分析的 Subagent。",
                agentsDir = tempDir,
            )
            assertFalse(saved.builtin)
            assertEquals("bill-analyzer", saved.name)
            assertTrue(saved.isToolAllowed("summarize_bills"))
            assertTrue(saved.isToolAllowed("search_personal_orders"))
            assertFalse(saved.isToolAllowed("observe_screen"))
            assertFalse(saved.isToolAllowed("subagent"))
            assertFalse(saved.isToolAllowed("subagent_profile"))
            assertFalse(saved.isToolAllowed("write_file"))

            val all = SubagentProfileCatalog.listAll(tempDir)
            assertTrue(all.any { it.name == "bill-analyzer" && !it.builtin })
            val schemaText = AgentSubagentToolCatalog.schema(all).toString()
            assertTrue(schemaText.contains("bill-analyzer"))

            assertTrue(SubagentProfileCatalog.deleteCustomProfile("bill-analyzer", tempDir))
            assertFalse(SubagentProfileCatalog.listAll(tempDir).any { it.name == "bill-analyzer" })

            // 未保存在磁盘的任意 subagent_type 可直接当场生成临时专职 Subagent 运行，不落盘
            val ephemeral = SubagentProfile.resolve(
                name = "ad-hoc-auditor",
                catalog = SubagentProfileCatalog.listAll(tempDir),
                customRole = "专门核对近三天通知与日程冲突",
                customTools = listOf("search_calendar_events", "recent_notifications", "observe_screen"),
            )
            assertEquals("ad-hoc-auditor", ephemeral.name)
            assertTrue(ephemeral.isToolAllowed("search_calendar_events"))
            assertTrue(ephemeral.isToolAllowed("recent_notifications"))
            assertFalse(ephemeral.isToolAllowed("observe_screen"))
            assertFalse(ephemeral.isToolAllowed("write_file"))
            assertFalse(SubagentProfileCatalog.listAll(tempDir).any { it.name == "ad-hoc-auditor" })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun agentLoopExecutesMultipleSubagentCallsInParallelAndPreservesOrder() = runBlocking {
        val startedLatch = CountDownLatch(2)
        val releaseLatch = CountDownLatch(1)
        val events = mutableListOf<AgentEvent>()

        val provider = object : AgentProviderClient {
            override val id: String = "fake-provider"
            override val capabilities = ProviderCapabilities(
                endpoint = EndpointKind.CHAT_COMPLETIONS,
                streamingText = true,
                streamingToolCalls = true,
                imageInput = false,
                toolResultImages = false,
                strictTools = false,
                parallelToolCalls = true,
            )
            private var callCount = 0
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                callCount += 1
                if (callCount == 1) {
                    val toolCalls = JSONArray()
                        .put(
                            JSONObject()
                                .put("id", "call_1")
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "subagent")
                                        .put(
                                            "arguments",
                                            JSONObject()
                                                .put("subagent_type", "explore")
                                                .put("description", "检索日历")
                                                .put("prompt", "查找本周日历")
                                                .toString(),
                                        ),
                                ),
                        )
                        .put(
                            JSONObject()
                                .put("id", "call_2")
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "subagent")
                                        .put(
                                            "arguments",
                                            JSONObject()
                                                .put("subagent_type", "coder")
                                                .put("description", "检查日志")
                                                .put("prompt", "分析错误日志")
                                                .toString(),
                                        ),
                                ),
                        )
                    return ProviderResponse(
                        assistantMessage = JSONObject()
                            .put("role", "assistant")
                            .put("content", "")
                            .put("finish_reason", "tool_calls")
                            .put("tool_calls", toolCalls),
                    )
                }
                return ProviderResponse(
                    assistantMessage = JSONObject()
                        .put("role", "assistant")
                        .put("content", "汇总完成")
                        .put("finish_reason", "stop"),
                )
            }
        }

        val tools = JSONArray().put(AgentSubagentToolCatalog.schema())
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "开始"))
        val loop = AgentLoop(
            config = ModelConfig(
                baseUrl = "https://example.com/v1",
                apiKey = "test-key",
                model = "test-model",
                systemPrompt = "",
            ),
            messages = messages,
            tools = tools,
            provider = provider,
            toolExecutor = AgentToolProtocol.ToolExecutor { call ->
                startedLatch.countDown()
                // 只有两个调用真正并发进入时，startedLatch 才能归零。
                assertTrue(
                    "Multiple subagent tool calls in the same turn must run concurrently",
                    startedLatch.await(3, TimeUnit.SECONDS),
                )
                releaseLatch.countDown()
                val snapshot = SubagentActivitySnapshot(
                    subagentId = "sub_${call.id}",
                    subagentType = "explore",
                    description = call.id,
                    status = SubagentActivitySnapshot.STATUS_COMPLETED,
                    output = "result-${call.id}",
                ).encode()
                AgentToolProtocol.ToolResult(
                    content = JSONObject()
                        .put("ok", true)
                        .put("tool_calls", 2)
                        .put("summary", "result-${call.id}")
                        .toString(),
                    command = snapshot,
                )
            },
            runController = AgentRunController(),
            traceFormatter = AgentTraceFormatter(),
            onEvent = { synchronized(events) { events += it } },
        )

        val result = loop.run()
        assertEquals("汇总完成", result.content)
        val toolMessages = (0 until messages.length())
            .map { messages.getJSONObject(it) }
            .filter { it.optString("role") == "tool" }
        assertEquals(listOf("call_1", "call_2"), toolMessages.map { it.optString("tool_call_id") })

        val finishedEvents = events.filterIsInstance<AgentEvent.ToolFinished>()
        assertEquals(2, finishedEvents.size)
        finishedEvents.forEach { finished ->
            assertNotNull(SubagentActivitySnapshot.decode(finished.command))
        }
    }

    @Test
    fun agentLoopQueuesExcessSubagentsAboveConfiguredConcurrency() = runBlocking {
        val releaseLatch = CountDownLatch(1)
        val queueObserved = CountDownLatch(1)
        val events = mutableListOf<AgentEvent>()
        val running = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val provider = object : AgentProviderClient {
            override val id: String = "concurrency-provider"
            override val capabilities = ProviderCapabilities(
                endpoint = EndpointKind.CHAT_COMPLETIONS,
                streamingText = true,
                streamingToolCalls = true,
                imageInput = false,
                toolResultImages = false,
                strictTools = false,
                parallelToolCalls = true,
            )
            private var calls = 0
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                calls += 1
                if (calls == 1) {
                    val toolCalls = JSONArray()
                    for (index in 1..4) {
                        toolCalls.put(JSONObject()
                            .put("id", "call_$index")
                            .put("type", "function")
                            .put("function", JSONObject()
                                .put("name", "subagent")
                                .put("arguments", JSONObject()
                                    .put("subagent_type", "explore")
                                    .put("description", "task-$index")
                                    .put("prompt", "run-$index")
                                    .toString())))
                    }
                    return ProviderResponse(assistantMessage = JSONObject()
                        .put("role", "assistant").put("content", "")
                        .put("finish_reason", "tool_calls").put("tool_calls", toolCalls))
                }
                return ProviderResponse(assistantMessage = JSONObject()
                    .put("role", "assistant").put("content", "done").put("finish_reason", "stop"))
            }
        }
        val loop = AgentLoop(
            config = ModelConfig(
                baseUrl = "https://example.com/v1", apiKey = "test-key", model = "test-model", systemPrompt = "",
            ),
            messages = JSONArray().put(JSONObject().put("role", "user").put("content", "start")),
            tools = JSONArray().put(AgentSubagentToolCatalog.schema()),
            provider = provider,
            toolExecutor = AgentToolProtocol.ToolExecutor { call ->
                val count = running.incrementAndGet()
                peak.accumulateAndGet(count, ::maxOf)
                try {
                    if (count == 3) {
                        check(queueObserved.await(10, TimeUnit.SECONDS)) { "expected the fourth subagent to queue" }
                        releaseLatch.countDown()
                    }
                    releaseLatch.await(10, TimeUnit.SECONDS)
                    Thread.sleep(25)
                    AgentToolProtocol.ToolResult(JSONObject().put("ok", true).put("id", call.id).toString())
                } finally {
                    running.decrementAndGet()
                }
            },
            runController = AgentRunController(),
            traceFormatter = AgentTraceFormatter(),
            onEvent = { event ->
                synchronized(events) { events += event }
                if (event is AgentEvent.SubagentQueued) queueObserved.countDown()
            },
            maxParallelAgents = 3,
        )
        assertEquals("done", loop.run().content)
        assertEquals(3, peak.get())
        assertEquals(1, events.count { it is AgentEvent.SubagentQueued })
        assertEquals(1, events.count { it is AgentEvent.SubagentAdmitted })
    }

    @Test
    fun subagentProgressEventRoundTripsThroughRuntimeWire() {
        val snapshot = SubagentActivitySnapshot(
            subagentId = "sub_1",
            subagentType = "explore",
            description = "检索近期便签",
            prompt = "查找最近 7 天的便签记录",
            model = "GPT-5.4 Mini",
            provider = "Fixture Provider",
            modelSource = "profile",
            reasoningEffort = "medium",
            reasoningSource = "global",
            toolsSummary = "read_file, grep_files",
            maxToolCalls = 12,
            fallbackReason = "全局模型不可用，已回退到主模型",
            status = SubagentActivitySnapshot.STATUS_RUNNING,
            currentAction = "正在调用 search_notes",
            steps = listOf(
                SubagentStepSnapshot(
                    id = "tool-1-tc1",
                    kind = SubagentStepSnapshot.KIND_TOOL,
                    title = "查询便签",
                    detail = "",
                    status = SubagentStepSnapshot.STATUS_RUNNING,
                    toolName = "search_notes",
                ),
            ),
        )
        val event = AgentEvent.SubagentProgress(
            round = 2,
            toolCallId = "call_99",
            subagentId = "sub_1",
            subagentType = "explore",
            snapshotJson = snapshot.encode(),
        )
        val bundle = AgentRuntimeWire.eventToBundle(event)
        val decoded = AgentRuntimeWire.eventFromBundle(bundle) as? AgentEvent.SubagentProgress
        assertEquals(event, decoded)
        assertEquals(snapshot, SubagentActivitySnapshot.decode(decoded?.snapshotJson))
    }

    private fun JSONArray.toolNames(): Set<String> =
        (0 until length()).mapTo(linkedSetOf()) { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }
}
