package io.github.mangi.nexo.agent.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class CliModelRouterTest {
    private val local = CliModelDescriptor("model", "installed", "local", true)
    private val remote = local.copy(displayName = "configured", isLocal = false)
    private val cloud = remote.copy(id = "vision", displayName = "vision", supportsVision = true)
    private val requests = mutableListOf<String>()
    private val router = CliModelRouter(
        initialize = {},
        localModels = { listOf(local) },
        configuredModels = { requests.add("catalog"); listOf(remote, cloud) },
        local = { id, vision -> local.takeIf { (id == null || id == it.id) && !vision } },
        configured = { requests.add("configured"); remote },
        primary = { requests.add("primary"); remote },
        vision = { requests.add("vision"); cloud },
        supportsVision = CliModelDescriptor::supportsVision,
    )

    private suspend fun select(id: String, localOnly: Boolean, vision: Boolean = false): String =
        router.complete(CliLlmCompletionRequest(JSONArray(), id, localOnly, requireVision = vision)) { model, _ ->
            CliLlmCompletionResult(model.id, model.providerId, model.isLocal, model.displayName)
        }.content

    @Test fun localOnlyAndAliasesNeverConsultTheConfiguredCatalog() = runBlocking {
        assertEquals(listOf(local), router.listModels(true))
        assertEquals("installed", select("local", false))
        assertEquals("installed", select(" NEXO-local ", false))
        assertEquals("installed", select("model", false))
        assertTrue(runCatching { select("unknown", true) }.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { select("local", false, vision = true) }.exceptionOrNull() is IllegalStateException)
        assertTrue(requests.isEmpty())
    }

    @Test fun installedIdsWinAndVisionFallsBackInOrder() = runBlocking {
        assertEquals(listOf(local, cloud), router.listModels(false))
        assertEquals(cloud.displayName, select("other", false, vision = true))
        assertEquals(listOf("catalog", "configured", "primary", "vision"), requests)
    }

    @Test fun mixedContentPreservesOnlyTextReasoningAndToolCalls() {
        val parts = JSONArray().put(JSONObject().put("type", "text").put("text", "one"))
            .put(JSONObject().put("type", "image").put("text", "ignored"))
            .put(JSONObject().put("type", "text").put("text", "two"))
        val tools = JSONArray().put(JSONObject().put("id", "call"))
        val msg = JSONObject().put("content", parts).put("reasoning_content", "notes").put("tool_calls", tools)
        val result = cliCompletionResult("m", "p", false, msg, "TOOL_USE", null, 11)
        assertEquals("onetwo", result.content)
        assertEquals("notes", result.reasoningContent)
        assertEquals("tool_use", result.finishReason)
        assertEquals(0, result.promptTokens)
        assertEquals(11, result.completionTokens)
        assertEquals(tools, result.toolCalls)
    }

    @Test fun embeddingHintSkipsRegistryAndOfflineFailureDoesNotReachCloud() = runBlocking {
        val router = CliEmbeddingRouter(
            registered = { requests.add("registered"); CliEmbeddingResult("default", floatArrayOf(1f), true) },
            installed = { text, id -> requests.add("$text/$id"); null },
            cloud = { _, _ -> error("unexpected cloud") },
        )
        assertEquals("default", router.embed("text", true, null).model)
        val failure = runCatching { router.embed(" text ", true, "local:missing") }.exceptionOrNull()
        assertEquals("未找到可用的本地向量模型（LiteRT-LM Embedding）", failure?.message)
        assertEquals(listOf("registered", "text/local:missing"), requests)
    }

    @Test fun cloudRequiresCredentialsAndAUsableVectorAndPropagatesCancellation() = runBlocking {
        val denied = runCatching { cliCloudEmbedding("input", null, false, "default") { _, _ -> error("called") } }
        assertEquals("未安装本地向量模型且未配置云端百炼 Embedding 凭据", denied.exceptionOrNull()?.message)
        val empty = runCatching {
            cliCloudEmbedding("input", null, true, "default") { _, save ->
                save("name", "json", "{}".toByteArray())
            }
        }
        assertEquals("云端向量响应为空", empty.exceptionOrNull()?.message)
        val cancelled = CancellationException("cancelled")
        assertEquals(cancelled, runCatching {
            cliCloudEmbedding("input", null, true, "default") { _, _ -> throw cancelled }
        }.exceptionOrNull())
        val result = cliCloudEmbedding("input", "override", true, "default") { args, save ->
            assertEquals("override", args.getString("model"))
            assertEquals("input", args.getJSONArray("texts").getString(0))
            save("name", "json", """{"model":"actual","data":[{"embedding":[1.5,2]}]}""".toByteArray())
        }
        assertEquals("actual", result.model)
        assertEquals(listOf(1.5f, 2f), result.vector.toList())
    }
}
