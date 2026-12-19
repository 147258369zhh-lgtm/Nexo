package io.github.mangi.nexo.agent.memory

import android.app.Application
import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.runtime.AgentRuntimePolicy
import io.github.mangi.nexo.agent.runtime.AgentRuntimeRunExecutor
import io.github.mangi.nexo.agent.runtime.AgentRuntimeSession
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.AgentUiHandoffPayload
import io.github.mangi.nexo.agent.runtime.GuiControlCoordinator
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.McpServerRepository
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.testProviderApiKeyCipher
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeLayeredMemoryProviderTest {
    @Test(timeout = 35_000) fun ordinaryRuntimeWritesAndRecallsPersonalMemoryWithoutScopeLeaks() {
        val context = RuntimeEnvironment.getApplication()
        SettingsDataStore.init(context)
        McpServerRepository.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
        AgentMemoryRepository.resetForTests(context)
        val chatId = "fixture-persona-chat"
        val global = AgentMemoryScope.GLOBAL
        val current = AgentMemoryScope.conversation(chatId)
        val foreign = AgentMemoryScope.conversation("fixture-other-chat")
        val persona = "先给出简短结论，再用两句补充理由。"
        val humanTurn = "以后答复请优先给结论吧"
        val followUp = "请按我的偏好解释这个例子。"
        val topic = "答复结构偏好"
        val personalFact = "用户希望答复优先给出结论。"
        val foreignFact = "foreign-conversation-marker-excluded"
        val legacyMarker = "legacy-marker-excluded"
        val callId = "call_fixture_memory_write"
        val arguments = JSONObject().put("scope", "global").put("topic", topic).put("content", personalFact)
            .put("kind", "stated").put("evidence", humanTurn)
        val write = toolCall(callId, "memory_write", arguments)
        val requests = CopyOnWriteArrayList<JSONObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { call ->
            val incoming = call.requestBody.use { JSONObject(it.bufferedReader(Charsets.UTF_8).readText()) }
            requests.add(incoming)
            val index = requests.size - 1
            val message = JSONObject().put("role", "assistant")
            val response = when (index) {
                // Do not call an unadvertised tool or let discovery hide a missing initial schema.
                0 -> if ("memory_write" in toolNames(incoming)) {
                    completion("tool_calls", message.put("content", JSONObject.NULL)
                        .put("tool_calls", JSONArray().put(write)))
                } else {
                    completion("stop", message.put("content", "memory_write was not offered"))
                }
                1, 2 -> completion("stop", message.put("content", "fixture reply"))
                else -> JSONObject().put("error", JSONObject().put("message", "Unexpected fixture request $index"))
            }.toString().toByteArray(Charsets.UTF_8)
            call.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            call.sendResponseHeaders(if (index < 3) 200 else 400, response.size.toLong())
            call.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val legacySnapshots = runBlocking(Dispatchers.IO) {
                AgentMemoryRepository.setEnabled(true)
                assertTrue("Fixture needs active memory capture", MemoryAutomationSettingsStore.read(context).extractMemory)
                AgentMemoryRepository.replaceAll(global, legacyMarker)
                assertTrue(NexoMemoryWorkspace.savePersona(context, persona))
                listOf(global, current, foreign).associateWith { AgentMemoryRepository.snapshot(it) }
            }
            val repository = MemoryReviewRepository.open(context)
            val foreignEntry = runBlocking(Dispatchers.IO) {
                assertTrue(repository.active(listOf(global, current)).isEmpty())
                requireNotNull(repository.writeActive(foreign, "working", topic, foreignFact, foreignFact,
                    "fixture:other-chat", MemoryWriteOrigin.USER))
            }
            val config = ModelConfig(baseUrl = "http://127.0.0.1:${server.address.port}",
                apiKey = "fixture", model = "fixture", systemPrompt = "Original system instruction",
                terminalTools = false, browserTools = false, deviceDirectTools = false,
                autoCompactionEnabled = false, subagentTools = false)
            val runtime = AgentRuntimeRunExecutor(context,
                { AgentRuntimePolicy.Permissions(terminalTools = false, browserTools = false, thinking = false) },
                { it }, GuiControlCoordinator(), { _, _ -> }, { _, _, _ -> })
            fun execute(runId: String, prompt: String) {
                val request = AgentRuntimeWire.RunRequest(
                    runId = runId, prompt = prompt, images = emptyList(), history = emptyList(), config = config,
                    handoff = AgentRuntimeWire.EntryHandoff(runId, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                        AgentUiHandoffPayload(chatId).toJson()),
                )
                val outcome = runBlocking(Dispatchers.IO) { runtime.execute(AgentRuntimeSession(runId, AgentRunController()), request) }
                assertTrue("$runId: ${outcome.result.error}", outcome.result.ok)
            }

            execute("personal-memory-write-fixture", humanTurn)
            val initial = requireNotNull(requests.firstOrNull()) { "Runtime did not contact the fixture" }
            val missingTools = setOf("memory_write", "memory_get") - toolNames(initial).toSet()
            assertTrue("Initial eligible chat request is missing memory tools: $missingTools", missingTools.isEmpty())
            assertEquals("One initial chat request and one tool-result continuation", 2, requests.size)
            val initialMessages = initial.getJSONArray("messages").objects()
            assertTrue(initialMessages.any { it.optString("role") == "user" && it.optString("content") == humanTurn })
            val initialSystem = systemText(initial)
            assertTrue(initialSystem.contains("Original system instruction"))
            assertTrue(initialSystem.contains(persona))
            assertFalse("The personal fact must not be present before the write", initialSystem.contains(personalFact))

            val receipt = toolResult(requests[1], callId)
            assertTrue(receipt.toString(), receipt.getBoolean("ok"))
            assertTrue(receipt.toString(), receipt.getBoolean("active"))
            assertEquals(global.key, receipt.getString("scope"))
            assertEquals("active", receipt.getString("status"))
            val saved = runBlocking(Dispatchers.IO) { repository.active(listOf(global)).single() }
            assertEquals(receipt.getString("id"), saved.id)
            assertEquals(topic, saved.topic)
            assertEquals(personalFact, saved.content)
            assertEquals(humanTurn, saved.evidence)

            // Same chat, fresh run ID, no transcript: only stored context can supply the fact.
            execute("personal-memory-recall-fixture", followUp)
            assertEquals(3, requests.size)
            val recall = requests[2]
            val recalledSystem = systemText(recall)
            assertTrue("Saved personal fact was not injected into the system prompt", recalledSystem.contains(personalFact))
            assertTrue(recall.getJSONArray("messages").objects().any {
                it.optString("role") == "user" && it.optString("content") == followUp
            })
            assertFalse("Recall must not reuse the source turn", recall.getJSONArray("messages").toString().contains(humanTurn))
            requests.forEachIndexed { index, request ->
                val messages = request.getJSONArray("messages").toString()
                assertFalse("Archived Markdown leaked into request $index", messages.contains(legacyMarker))
                assertFalse("Foreign chat memory leaked into request $index", messages.contains(foreignFact))
            }
            runBlocking(Dispatchers.IO) {
                val activeGlobal = repository.active(listOf(global))
                assertEquals(1, activeGlobal.size)
                assertTrue("Recall must increment accessCount", activeGlobal.single().accessCount >= 1)
                assertEquals(saved, activeGlobal.single().copy(accessCount = saved.accessCount, lastAccessedAt = saved.lastAccessedAt))
                assertTrue("Personal write must not create a conversation-scoped fact", repository.active(listOf(current)).isEmpty())
                assertEquals(listOf(foreignEntry), repository.active(listOf(foreign)))
                legacySnapshots.forEach { (scope, before) ->
                    assertEquals("Legacy Markdown changed in ${scope.key}", before, AgentMemoryRepository.snapshot(scope))
                }
            }
        } finally {
            server.stop(0)
            runBlocking(Dispatchers.IO) {
                NexoMemoryWorkspace.savePersona(context, "")
                AgentMemoryRepository.replaceAll(global, "")
            }
            LearningDatabase.closeForTests()
            AgentMemoryRepository.resetForTests(context)
        }
    }

    private fun toolCall(id: String, name: String, arguments: JSONObject): JSONObject = JSONObject()
        .put("id", id).put("type", "function")
        .put("function", JSONObject().put("name", name).put("arguments", arguments.toString()))

    private fun toolNames(request: JSONObject): List<String> = (request.optJSONArray("tools") ?: JSONArray()).objects()
        .mapNotNull { it.optJSONObject("function")?.optString("name") }

    private fun toolResult(request: JSONObject, callId: String): JSONObject {
        val toolMessage = requireNotNull(request.getJSONArray("messages").objects().singleOrNull {
            it.optString("role") == "tool" && it.optString("tool_call_id") == callId
        }) { "The next API request did not contain the result for $callId" }
        return JSONObject(toolMessage.getString("content"))
    }

    private fun completion(finishReason: String, message: JSONObject): JSONObject = JSONObject().put(
        "choices", JSONArray().put(JSONObject().put("finish_reason", finishReason).put("message", message)),
    )

    private fun systemText(request: JSONObject): String = request.getJSONArray("messages").objects()
        .filter { it.optString("role") == "system" }.joinToString("\n") { it.getString("content") }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
}
