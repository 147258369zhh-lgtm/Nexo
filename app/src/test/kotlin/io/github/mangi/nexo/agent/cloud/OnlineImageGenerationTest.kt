package io.github.mangi.nexo.agent.cloud

import android.app.Application
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.model.*
import io.github.mangi.nexo.data.repository.CatalogCredentials
import io.github.mangi.nexo.data.repository.RemoteModelFetcher
import io.github.mangi.nexo.data.repository.reconcileRemoteModels
import java.util.Base64
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** All requests use an in-memory HTTP interceptor; no external API is contacted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [CloudAtomicFileRenameShadow::class])
class OnlineImageGenerationTest {
    private fun mediaController() = AgentRunController().apply {
        bindExecutionIdentity(RunRequest(RunId("run-${UUID.randomUUID()}"), RunSource.CHAT,
            RunMode.CHAT, HostId("local")))
    }

    @Test fun relayAliasUsesExplicitEditCapabilityDespiteChatOptions() {
        val alias = Model("image", "relay-image-alias", "Alias", outputModalities = listOf("image"),
            supportsImageEditing = true, customHeaders = listOf(io.github.mangi.nexo.data.model.CustomHeader("X-Chat-Only", "fixture")))
        val provider = OpenAiCompatibleProviderSetting(id = "relay", name = "Relay", baseUrl = "https://relay.example/v1",
            apiKey = "fixture", models = listOf(alias))
        assertEquals(alias, OnlineImageGeneration.candidates(listOf(provider), edit = true).single().model)
        assertTrue(OnlineImageGeneration.candidates(listOf(provider.copy(models = listOf(alias.copy(supportsImageEditing = false)))), edit = true).isEmpty())
        assertEquals(alias, OnlineImageGeneration.candidates(listOf(provider)).single().model)
    }

    @Test fun geminiImageUsesNativeGenerationRequest() {
        val image = Model(id = "image", modelId = "gemini-2.5-flash-image", displayName = "Image",
            outputModalities = listOf("text", "image"))
        val provider = GeminiProviderSetting(id = "gemini", name = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta", apiKey = "fixture", models = listOf(image))
        val candidate = OnlineImageGeneration.candidates(listOf(provider)).single()
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-image:generateContent",
            OnlineImageGeneration.geminiEndpoint(candidate))
        val request = OnlineImageGeneration.geminiRequest(JSONObject().put("prompt", "a tree"))
        assertEquals("a tree", request.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
        assertEquals("IMAGE", request.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(1))
        assertTrue(runCatching { OnlineImageGeneration.geminiRequest(JSONObject().put("prompt", "tree").put("n", 2)) }.isFailure)
    }
    @Test fun normalProviderImageSelectionRequiresKnownProtocolAndUnambiguousModel() {
        val image = Model(id = "image-id", modelId = "gpt-image-1", displayName = "Image",
            outputModalities = listOf("image"))
        val provider = OpenAiCompatibleProviderSetting(id = "provider", name = "OpenAI", baseUrl = "https://api.openai.com/v1",
            sourceType = ProviderSourceTypes.OPENAI, apiKey = "fixture", models = listOf(image))
        assertEquals(image, OnlineImageGeneration.select(listOf(provider), JSONObject())?.model)
        assertNull(OnlineImageGeneration.select(listOf(provider.copy(isEnabled = false)), JSONObject()))
        assertEquals(1, OnlineImageGeneration.candidates(listOf(provider.copy(sourceType = ProviderSourceTypes.CUSTOM))).size)
        assertEquals(1, OnlineImageGeneration.candidates(listOf(provider.copy(sourceType = ProviderSourceTypes.CUSTOM,
            baseUrl = "https://unknown.example/v1"))).size)
        val relay = provider.copy(sourceType = ProviderSourceTypes.CUSTOM, baseUrl = "https://unknown.example/v1")
        assertEquals(image.id, OnlineImageGeneration.candidates(listOf(relay.copy(
            models = listOf(image.copy(outputModalities = listOf("text")))))).single().model.id)
        assertTrue(OnlineImageGeneration.candidates(listOf(relay.copy(
            models = listOf(image.copy(modelId = "chat-with-image-input", outputModalities = listOf("text")))))).isEmpty())
        assertTrue(runCatching { OnlineImageGeneration.select(listOf(provider, provider.copy(id = "other")), JSONObject()) }.isFailure)
        assertEquals("provider", OnlineImageGeneration.select(listOf(provider, provider.copy(id = "other")),
            JSONObject().put("provider_id", "provider"))?.provider?.id)
        val bailian = provider.copy(sourceType = ProviderSourceTypes.BAILIAN,
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            models = listOf(image.copy(modelId = "qwen-image-2.0-pro")))
        assertEquals("https://dashscope.aliyuncs.com", OnlineImageGeneration.bailianBase(bailian))
        assertTrue(OnlineImageGeneration.candidateValid(OnlineImageGeneration.candidates(listOf(bailian)).single()))
        assertFalse(OnlineImageGeneration.candidateValid(OnlineImageGeneration.candidates(
            listOf(bailian.copy(baseUrl = "https://untrusted.example/v1"))).single()))
        assertNull(OnlineImageGeneration.select(listOf(bailian.copy(baseUrl = "https://untrusted.example/v1")), JSONObject()))
        assertNull(OnlineImageGeneration.select(listOf(provider.copy(apiKey = "bad\nkey")), JSONObject()))
    }

    @Test fun unknownExplicitProviderNeverFallsBackToAnotherPaidRoute() = runBlocking {
        val image = Model(id = "image", modelId = "gpt-image-1", displayName = "Image", outputModalities = listOf("image"))
        val provider = OpenAiCompatibleProviderSetting(id = "configured", name = "OpenAI", baseUrl = "https://api.openai.com/v1",
            sourceType = ProviderSourceTypes.OPENAI, apiKey = "fixture", models = listOf(image))
        val config = CloudToolsRuntimeConfig(CloudToolsSettings(enabled = true), CloudToolsCredentials(), listOf(provider))
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
            { _, _, _ -> error("No output") }, "no-fallback-${UUID.randomUUID()}")
        val result = CloudMediaTools.executeConfigured(context, JSONObject().put("operation", "image_generate")
            .put("provider_id", "missing").put("prompt", "tree").put("request_id", "request-${UUID.randomUUID()}"), config)
        assertEquals("image_model_not_found", result.getString("error"))
    }

    @Test fun unknownExplicitModelNeverFallsBackToAnotherPaidRoute() = runBlocking {
        val runtime = CloudToolsRuntimeConfig(CloudToolsSettings(enabled = true), CloudToolsCredentials())
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
            { _, _, _ -> error("No output") }, "no-fallback-${UUID.randomUUID()}")
        val result = CloudMediaTools.executeConfigured(context, JSONObject().put("operation", "image_generate")
            .put("model", "missing-image").put("prompt", "tree").put("request_id", "request-${UUID.randomUUID()}"), runtime)
        assertEquals("image_model_not_found", result.getString("error"))
    }

    @Test fun invalidProviderDoesNotFallBackToAnotherImageService() = runBlocking {
        val image = Model("image", "qwen-image", "Image", outputModalities = listOf("image"))
        val provider = OpenAiCompatibleProviderSetting(id = "invalid", name = "Invalid",
            baseUrl = "https://untrusted.example/v1", sourceType = ProviderSourceTypes.BAILIAN,
            apiKey = "fixture", models = listOf(image))
        val runtime = CloudToolsRuntimeConfig(CloudToolsSettings(enabled = true, onlineImage = online),
            CloudToolsCredentials(onlineImageApiKey = "legacy-key"), listOf(provider))
        assertEquals("cloud_configuration_invalid", CloudToolAvailability.unavailableCode("cloud_media", "image_generate", runtime))
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
            { _, _, _ -> error("No output") }, "no-fallback-${UUID.randomUUID()}")
        val result = CloudMediaTools.executeConfigured(context, JSONObject().put("operation", "image_generate")
            .put("prompt", "tree").put("request_id", "request-${UUID.randomUUID()}"), runtime)
        assertEquals("image_model_not_found", result.getString("error"))
    }

    @Test fun providerImageAvailabilityRejectsInvalidRouteLimits() {
        val image = Model("image", "gpt-image-1", "Image", outputModalities = listOf("image"))
        val provider = CustomProviderSetting("custom", "Custom", "https://example.invalid/v1",
            apiKey = "fixture", models = listOf(image))
        val runtime = CloudToolsRuntimeConfig(CloudToolsSettings(routes = mapOf("image_generate" to
            CloudCapabilityRoute(primary = "bailian", timeoutSeconds = 0))), CloudToolsCredentials(), listOf(provider))
        assertEquals("cloud_configuration_invalid", CloudToolAvailability.unavailableCode("cloud_media", "image_generate", runtime))
    }

    @Test fun relayCatalogWithoutModalitiesImportsRoutesAndPublishesAnImage() = runBlocking {
        val provider = CustomProviderSetting(id = "relay", name = "Relay", baseUrl = "https://relay.example/v1\u00a0",
            apiKey = "fixture-relay")
        val imageIds = listOf("gpt-image-2", "gpt-image-2.5-flare", "gpt-image-2.5-sunburst",
            "gpt-image-2.6-flare", "gpt-image-2.6-sunburst")
        val rows = JSONArray()
        imageIds.forEach { rows.put(JSONObject().put("id", it).put("object", "model")) }
        rows.put(JSONObject().put("id", "chat-vision").put("input_modalities", JSONArray(listOf("text", "image")))
            .put("output_modalities", JSONArray(listOf("text"))))
        rows.put(JSONObject().put("id", "some-image-understander"))
        rows.put(JSONObject().put("id", "custom-render").put("output_modalities", JSONArray(listOf("image"))))
        rows.put(JSONObject().put("id", "gpt-image-text-only").put("output_modalities", JSONArray(listOf("text"))))
        val submits = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("relay.example", request.url.host)
            assertEquals("Bearer fixture-relay", request.header("Authorization"))
            val response = when (request.method) {
                "GET" -> {
                    assertEquals("/v1/models", request.url.encodedPath)
                    JSONObject().put("object", "list").put("data", rows)
                }
                "POST" -> {
                    assertEquals("/v1/images/generations", request.url.encodedPath)
                    submits.incrementAndGet()
                    val body = JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                    assertEquals("gpt-image-2", body.getString("model"))
                    assertEquals("blue circle", body.getString("prompt"))
                    assertEquals(1, body.getInt("n"))
                    assertFalse(body.has("response_format"))
                    JSONObject().put("data", JSONArray().put(JSONObject()
                        .put("b64_json", Base64.getEncoder().encodeToString(png)).put("width", 1).put("height", 1)))
                }
                else -> error("Unexpected relay call")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val noOAuth = object : CatalogCredentials<AgentRunController> {
            override fun binding(providerId: String, authMode: String): ProviderCredentialBinding = error("Unexpected OAuth")
            override fun isCurrent(binding: ProviderCredentialBinding): Boolean = error("Unexpected OAuth")
            override fun accessToken(binding: ProviderCredentialBinding, controller: AgentRunController, rejected: String?): String =
                error("Unexpected OAuth")
        }
        val fetched = RemoteModelFetcher.fetchCatalog(provider, client, noOAuth).getOrThrow().models
        val imported = reconcileRemoteModels(emptyList(), fetched, fetched.map { it.modelId }.toSet(), provider.authMode).models
        assertEquals(imageIds + listOf("custom-render", "gpt-image-text-only"), imported.filterNot { it.isChatModel() }.map(Model::modelId))
        assertEquals("chat-vision", imported.single { it.isChatModel() }.modelId)
        val withModels = provider.copy(models = imported)
        val before = CloudToolsRuntimeConfig(CloudToolsSettings(), CloudToolsCredentials(), listOf(withModels))
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
            { name, mime, bytes ->
                assertTrue(name.endsWith(".png"))
                assertEquals("image/png", mime)
                assertArrayEquals(png, bytes)
                JSONObject().put("ok", true).put("artifact_id", "relay-image")
            }, "relay-${UUID.randomUUID()}")
        val args = JSONObject().put("operation", "image_generate").put("prompt", "blue circle")
            .put("request_id", "req-${UUID.randomUUID()}")
        val transport = CloudApiTransport(client)
        assertEquals("image_model_selection_required", CloudMediaTools.executeConfigured(context, args, before, transport).getString("error"))
        assertEquals(0, submits.get())
        val runtime = CloudToolsRuntimeConfig(before.settings.copy(
            defaultImageGeneration = ImageModelBinding(provider.id, imported.first { it.modelId == "gpt-image-2" }.id)),
            before.credentials, before.imageProviders)
        assertNull(CloudToolAvailability.unavailableCode("cloud_media", "image_generate", runtime))
        val result = CloudMediaTools.executeConfigured(context, args, runtime, transport)
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals("relay-image", result.getJSONArray("files").getJSONObject(0).getString("artifact_id"))
        assertTrue(CloudMediaTools.executeConfigured(context, args, runtime, transport).getBoolean("ok"))
        assertEquals(1, submits.get())
    }

    @Test fun selectedProviderTakesPriorityOverLegacyImageConfiguration() = runBlocking {
        val model = Model("manual", "custom-image", "Image", outputModalities = listOf("text", "image"))
        val provider = CustomProviderSetting(id = "custom", name = "Custom", baseUrl = "https://custom.example/v1",
            apiKey = "custom-key", models = listOf(model))
        val runtime = CloudToolsRuntimeConfig(CloudToolsSettings(onlineImage = online),
            CloudToolsCredentials(onlineImageApiKey = "legacy-key"), listOf(provider))
        val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("custom.example", chain.request().url.host)
            assertEquals("Bearer custom-key", chain.request().header("Authorization"))
            val body = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            assertEquals("custom-image", JSONObject(body).getString("model"))
            val response = JSONObject().put("data", JSONArray().put(JSONObject().put("b64_json", Base64.getEncoder().encodeToString(png))))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build())
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
            { _, _, _ -> JSONObject().put("ok", true).put("artifact_id", "manual-image") }, "manual-${UUID.randomUUID()}")
        val result = CloudMediaTools.executeConfigured(context, JSONObject().put("operation", "image_generate")
            .put("provider_id", "custom").put("model", "custom-image").put("prompt", "tree")
            .put("request_id", "request-${UUID.randomUUID()}"), runtime, transport)
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals("manual-image", result.getJSONArray("files").getJSONObject(0).getString("artifact_id"))
    }
    private val online = OnlineImageGenerationConfig(enabled = true, baseUrl = "https://images.example.invalid/v1", model = "fixture-image")
    private val config get() = CloudToolsRuntimeConfig(CloudToolsSettings(onlineImage = online),
        CloudToolsCredentials(onlineImageApiKey = "fixture-key"))
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aTioAAAAASUVORK5CYII=")

    @Test fun geminiResponsesPublishImagesAndRejectInvalidResults() = runBlocking {
        val model = Model("image", "gemini-2.5-flash-image", "Image", outputModalities = listOf("text", "image"))
        val provider = GeminiProviderSetting(id = "gemini", name = "Gemini", apiKey = "fixture-gemini", models = listOf(model))
        val runtime = CloudToolsRuntimeConfig(CloudToolsSettings(enabled = true), CloudToolsCredentials(), listOf(provider))
        val image = Base64.getEncoder().encodeToString(png)
        fun response(part: JSONObject): String = JSONObject().put("candidates", JSONArray().put(JSONObject().put("content",
            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "Here it is")).put(part))))).toString()
        val examples = listOf(
            response(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/png").put("data", image))) to true,
            response(JSONObject().put("inline_data", JSONObject().put("mime_type", "image/png").put("data", image))) to true,
            response(JSONObject().put("text", "No image")) to false,
            response(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/png").put("data", "bad!"))) to false,
            "{\"error\":{\"message\":\"failed\"}}" to false,
        )
        for ((body, expected) in examples) {
            val saves = AtomicInteger()
            val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
                assertEquals("/v1beta/models/gemini-2.5-flash-image:generateContent", chain.request().url.encodedPath)
                assertEquals("fixture-gemini", chain.request().header("x-goog-api-key"))
                assertNull(chain.request().header("Authorization"))
                val code = if (body.contains("\"error\"")) 400 else 200
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }.build())
            val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
                { _, mime, bytes -> saves.incrementAndGet(); assertEquals("image/png", mime); assertArrayEquals(png, bytes)
                    JSONObject().put("ok", true).put("artifact_id", "gemini-artifact") }, "gemini-${UUID.randomUUID()}")
            val result = CloudMediaTools.executeConfigured(context, JSONObject().put("operation", "image_generate")
                .put("prompt", "tree").put("request_id", "request-${UUID.randomUUID()}"), runtime, transport)
            assertEquals(result.toString(), expected, result.optBoolean("ok"))
            assertEquals(if (expected) 1 else 0, saves.get())
            if (expected) assertEquals("gemini-artifact", result.getJSONArray("files").getJSONObject(0).getString("artifact_id"))
        }
    }

    @Test fun vertexUsesGenerateContentWithCloudKeyAndPublishesAnArtifact() = runBlocking {
        val model = Model("image", "gemini-3.1-flash-lite-image", "Vertex image", outputModalities = listOf("image"))
        val provider = GeminiProviderSetting(id = "vertex", name = "Vertex", apiKey = "fixture-cloud-key", models = listOf(model),
            geminiEndpointMode = io.github.mangi.nexo.data.model.GeminiEndpointMode.VERTEX_STANDARD,
            baseUrl = io.github.mangi.nexo.agent.model.VertexEndpoint.standardBase("my-cloud-project", "global"))
        val runtime = CloudToolsRuntimeConfig(CloudToolsSettings(enabled = true), CloudToolsCredentials(), listOf(provider))
        val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("aiplatform.googleapis.com", request.url.host)
            assertEquals("/v1/projects/my-cloud-project/locations/global/publishers/google/models/gemini-3.1-flash-lite-image:generateContent",
                request.url.encodedPath)
            assertEquals("fixture-cloud-key", request.header("x-goog-api-key"))
            assertNull(request.header("Api-Revision"))
            val buffer = okio.Buffer(); request.body!!.writeTo(buffer)
            val config = JSONObject(buffer.readUtf8()).getJSONObject("generationConfig")
            assertEquals("IMAGE", config.getJSONArray("responseModalities").getString(1))
            assertEquals("16:9", config.getJSONObject("imageConfig").getString("aspectRatio"))
            assertEquals("1K", config.getJSONObject("imageConfig").getString("imageSize"))
            val image = JSONObject().put("inlineData", JSONObject().put("mimeType", "image/png").put("data", Base64.getEncoder().encodeToString(png)))
            val body = JSONObject().put("candidates", JSONArray().put(JSONObject().put("content", JSONObject().put("parts", JSONArray().put(JSONObject(image.toString()).put("thought", true)).put(image)))))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(body.toString().toResponseBody("application/json".toMediaType())).build()
        }.build())
        val saves = AtomicInteger()
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
            { _, mime, bytes -> saves.incrementAndGet(); assertEquals("image/png", mime); assertArrayEquals(png, bytes)
                JSONObject().put("ok", true).put("artifact_id", "vertex-artifact") }, "vertex-${UUID.randomUUID()}")
        val args = JSONObject().put("operation", "image_generate").put("prompt", "tree")
            .put("size", "1K").put("aspect_ratio", "16:9").put("request_id", "request-${UUID.randomUUID()}")
        val result = CloudMediaTools.executeConfigured(context, args, runtime, transport)
        assertTrue(result.toString(), result.optBoolean("ok"))
        assertEquals("vertex-artifact", result.getJSONArray("files").getJSONObject(0).getString("artifact_id"))
        assertEquals(1, saves.get())
    }

    @Test fun xaiImageGenerationUsesOfficialRouteAndReusesThePaidReceipt() = runBlocking {
        val model = Model("grok-image", "grok-imagine-image", "Grok Imagine", outputModalities = listOf("image"))
        val provider = OpenAiCompatibleProviderSetting(id = "xai", name = "xAI", baseUrl = "https://api.x.ai/v1",
            sourceType = ProviderSourceTypes.XAI, apiKey = "fixture-xai", models = listOf(model))
        val runtime = CloudToolsRuntimeConfig(CloudToolsSettings(), CloudToolsCredentials(), listOf(provider))
        assertTrue(CloudToolAvailability.isAvailable("cloud_media", runtime))
        var posts = 0
        val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
            posts++
            assertEquals("https://api.x.ai/v1/images/generations", chain.request().url.toString())
            assertEquals("Bearer fixture-xai", chain.request().header("Authorization"))
            val body = JSONObject(okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8())
            assertEquals("grok-imagine-image", body.getString("model"))
            assertEquals("b64_json", body.getString("response_format"))
            assertFalse(body.has("size"))
            val response = JSONObject().put("data", JSONArray().put(JSONObject().put("b64_json", Base64.getEncoder().encodeToString(png))))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build())
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
            { _, _, _ -> JSONObject().put("ok", true).put("artifact_id", "grok-image-receipt") }, "xai-${UUID.randomUUID()}")
        val args = JSONObject().put("operation", "image_generate").put("provider_id", "xai").put("model", "grok-image")
            .put("prompt", "tree").put("size", "auto").put("request_id", "request-${UUID.randomUUID()}")
        val unsupportedSize = JSONObject(args.toString()).put("size", "1024x1024")
        val invalid = CloudMediaTools.executeConfigured(context, unsupportedSize, runtime, transport)
        assertFalse(invalid.getBoolean("ok"))
        assertEquals("invalid_cloud_arguments", invalid.getString("error"))
        assertEquals(0, posts)
        val result = CloudMediaTools.executeConfigured(context, args, runtime, transport)
        val replay = CloudMediaTools.executeConfigured(context, args, runtime, transport)
        assertTrue(result.getBoolean("ok"))
        assertEquals("xai", result.getString("provider"))
        assertEquals("grok-image-receipt", replay.getJSONArray("files").getJSONObject(0).getString("artifact_id"))
        assertEquals(1, posts)
    }

    @Test fun xaiDoesNotOfferProxyOrSubscriptionCredentialsForImageGeneration() {
        val model = Model("grok-image", "grok-imagine-image", "Grok Imagine", outputModalities = listOf("image"))
        val provider = OpenAiCompatibleProviderSetting(id = "xai", name = "xAI", baseUrl = "https://api.x.ai/v1",
            sourceType = ProviderSourceTypes.XAI, apiKey = "fixture-xai", models = listOf(model))
        val unsafe = listOf(provider.copy(baseUrl = "https://api.x.ai.example/v1"),
            provider.copy(baseUrl = "https://cli-chat-proxy.grok.com/v1"),
            provider.copy(authMode = ProviderAuthModes.XAI_GROK),
            provider.copy(models = listOf(model.copy(outputModalities = listOf("text")))))
        unsafe.forEach {
            assertTrue(OnlineImageGeneration.matching(listOf(it), JSONObject().put("model", model.modelId)).isEmpty())
            assertFalse(CloudToolAvailability.isAvailable("cloud_media",
                CloudToolsRuntimeConfig(CloudToolsSettings(), CloudToolsCredentials(), listOf(it))))
        }
    }

    @Test fun seedreamAndSiliconFlowKeepDistinctWireContractsAndUseAnonymousDownloads() = runBlocking {
        for ((host, base, backend) in listOf(
            Triple("ark.cn-beijing.volces.com", "/api/v3", "seedream"),
            Triple("api.siliconflow.com", "/v1", "siliconflow"),
        )) {
            val model = Model("image", "fixture-image", "Image", outputModalities = listOf("image"))
            val provider = CustomProviderSetting(backend, backend, "https://$host$base", apiKey = "fixture-$backend", models = listOf(model))
            val config = CloudToolsRuntimeConfig(CloudToolsSettings(), CloudToolsCredentials(), listOf(provider))
            assertNull(CloudToolAvailability.unavailableCode("cloud_media", "image_generate", config))
            var posts = 0
            var downloads = 0
            val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
                posts++
                assertEquals("https://$host$base/images/generations", chain.request().url.toString())
                assertEquals("Bearer fixture-$backend", chain.request().header("Authorization"))
                val payload = JSONObject(okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8())
                assertFalse(payload.has("n"))
                assertEquals("1024x1024", payload.getString(if (backend == "siliconflow") "image_size" else "size"))
                assertEquals(backend == "seedream", payload.has("response_format"))
                val response = JSONObject().put(if (backend == "siliconflow") "images" else "data",
                    JSONArray().put(JSONObject().put("url", "https://result.example.invalid/image.png")))
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(response.toString().toResponseBody("application/json".toMediaType())).build()
            }.build())
            val downloader = CloudMediaDownload(OkHttpClient.Builder().addInterceptor { chain ->
                downloads++
                assertNull(chain.request().header("Authorization"))
                assertEquals("result.example.invalid", chain.request().url.host)
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(png.toResponseBody("image/png".toMediaType())).build()
            }.build())
            val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
                { _, _, _ -> JSONObject().put("artifact_id", "image-result") }, "fixture-${UUID.randomUUID()}")
            val args = JSONObject().put("operation", "image_generate").put("request_id", "request-fixture-generation")
                .put("provider_id", backend).put("model", model.modelId).put("prompt", "a tree").put("size", "1024*1024")
            val result = CloudMediaTools.executeConfigured(context, args, config, transport, downloader)
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals(backend, result.getString("provider"))
            assertTrue(CloudMediaTools.executeConfigured(context, args, config, transport, downloader).getBoolean("reused_request"))
            assertEquals(1, posts)
            assertEquals(1, downloads)
        }
    }

    @Test fun gptImageEditUsesOnlyAuthorizedInputAndDeduplicatesTheMultipartSubmit() = runBlocking {
        val model = Model("image", "gpt-image-1.5", "Image", outputModalities = listOf("image"))
        val provider = OpenAiCompatibleProviderSetting("openai", "OpenAI", "https://api.openai.com/v1",
            apiKey = "fixture", models = listOf(model))
        val config = CloudToolsRuntimeConfig(CloudToolsSettings(), CloudToolsCredentials(), listOf(provider))
        assertNull(CloudToolAvailability.unavailableCode("cloud_media", "image_edit", config))
        fun input(reference: String): CloudInputFile {
            if (reference != "authorized-artifact") throw CloudApiException("cloud_input_unreadable")
            return CloudInputFile("image.png", "image/png", png.size.toLong()) { png.inputStream() }
        }
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), ::input,
            { _, _, _ -> JSONObject().put("artifact_id", "edited-image") }, "edit-${UUID.randomUUID()}")
        var posts = 0
        val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
            posts++
            assertEquals("https://api.openai.com/v1/images/edits", chain.request().url.toString())
            assertEquals("Bearer fixture", chain.request().header("Authorization"))
            val payload = chain.request().body!!
            assertTrue(payload.isOneShot())
            assertTrue(payload.contentType().toString().startsWith("multipart/form-data"))
            val body = okio.Buffer().also(payload::writeTo).readUtf8()
            assertTrue(body.contains("name=\"image[]\"; filename=\"reference-1.png\""))
            assertTrue(body.contains("name=\"quality\""))
            val response = JSONObject().put("data", JSONArray().put(JSONObject().put("b64_json", Base64.getEncoder().encodeToString(png))))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build())
        val args = JSONObject().put("operation", "image_edit").put("provider_id", "openai").put("model", model.modelId)
            .put("prompt", "make the tree green").put("quality", "high").put("request_id", "fixture-image-edit")
        assertEquals("cloud_input_unreadable", CloudMediaTools.executeConfigured(context,
            args.put("image_path", "not-admitted"), config, transport).getString("error"))
        assertEquals(0, posts)
        val result = CloudMediaTools.executeConfigured(context, args.put("image_path", "authorized-artifact"), config, transport)
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals("image_edit", result.getString("operation"))
        assertTrue(CloudMediaTools.executeConfigured(context, args, config, transport).getBoolean("reused_request"))
        assertEquals(1, posts)
    }

    @Test fun geminiInteractionsEditSendsReferenceAndOnlyPublishesFinalImages() = runBlocking {
        val model = Model("nano", "gemini-nano-banana-2.1", "Nano", outputModalities = listOf("image"))
        val provider = GeminiProviderSetting(id = "gemini", name = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta", apiKey = "fixture-ai-studio", models = listOf(model))
        val config = CloudToolsRuntimeConfig(CloudToolsSettings(), CloudToolsCredentials(), listOf(provider))
        assertNull(CloudToolAvailability.unavailableCode("cloud_media", "image_edit", config))
        val proxy = provider.copy(baseUrl = "https://example.invalid/v1beta")
        assertNotNull(CloudToolAvailability.unavailableCode("cloud_media", "image_edit", CloudToolsRuntimeConfig(config.settings, config.credentials, listOf(proxy))))
        val encoded = Base64.getEncoder().encodeToString(png)
        var posts = 0
        var saves = 0
        val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
            posts++
            val request = chain.request()
            assertEquals("https://generativelanguage.googleapis.com/v1beta/interactions", request.url.toString())
            assertEquals("fixture-ai-studio", request.header("x-goog-api-key"))
            assertEquals("2026-05-20", request.header("Api-Revision"))
            val body = JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            assertEquals(model.modelId, body.getString("model"))
            assertFalse(body.getBoolean("store"))
            assertEquals("2K", body.getJSONObject("response_format").getString("image_size"))
            assertEquals("3:2", body.getJSONObject("response_format").getString("aspect_ratio"))
            val ref = body.getJSONArray("input").getJSONObject(1)
            assertEquals("image", ref.getString("type"))
            assertEquals("image/png", ref.getString("mime_type"))
            assertEquals(encoded, ref.getString("data"))
            fun part(data: String) = JSONObject().put("type", "image").put("data", data).put("mime_type", "image/png")
            val response = JSONObject().put("steps", JSONArray()
                .put(JSONObject().put("type", "thought").put("content", JSONArray().put(part("not a final image"))))
                .put(JSONObject().put("type", "model_output").put("content", JSONArray()
                    .put(part("not a final image").put("thought", true)).put(part(encoded)))))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build())
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { reference ->
            if (reference != "admitted") throw CloudApiException("cloud_input_unreadable")
            CloudInputFile("image.png", "image/png", png.size.toLong()) { png.inputStream() }
        }, { _, mime, bytes ->
            saves++; assertEquals("image/png", mime); assertArrayEquals(png, bytes)
            JSONObject().put("artifact_id", "gemini-edit")
        }, "gemini-interactions-${UUID.randomUUID()}")
        val args = JSONObject().put("operation", "image_edit").put("provider_id", "gemini").put("prompt", "change color")
            .put("size", "2K").put("aspect_ratio", "3:2").put("request_id", "fixture-edit")
        assertEquals("cloud_input_unreadable", CloudMediaTools.executeConfigured(context, args.put("image_path", "denied"),
            config, transport).getString("error"))
        assertEquals(0, posts)
        val result = CloudMediaTools.executeConfigured(context, args.put("image_path", "admitted"), config, transport)
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals("gemini-edit", result.getJSONArray("files").getJSONObject(0).getString("artifact_id"))
        assertTrue(CloudMediaTools.executeConfigured(context, args, config, transport).getBoolean("reused_request"))
        assertEquals(1, posts)
        assertEquals(1, saves)
    }

    @Test fun otherProviderEditsUseTheirOwnReferenceFormatAndReuseReceipts() = runBlocking {
        val encoded = Base64.getEncoder().encodeToString(png)
        val dataUri = "data:image/png;base64,$encoded"
        val cases = listOf(
            Triple("xai", "https://api.x.ai/v1", "grok-imagine-image-2.0"),
            Triple("seedream", "https://ark.cn-beijing.volces.com/api/v3", "fixture-seedream"),
            Triple("siliconflow", "https://api.siliconflow.com/v1", "fixture-siliconflow"),
            Triple("bailian", "https://dashscope.aliyuncs.com", "qwen-image-edit"),
        )
        for ((backend, base, modelId) in cases) {
            val downloadUrl = if (backend == "bailian") "https://fixture.oss-cn-beijing.aliyuncs.com/edit.png"
                else "https://result.example.invalid/edit.png"
            val model = Model("image", modelId, "Image", outputModalities = listOf("image"))
            val provider = CustomProviderSetting(backend, backend, base, apiKey = "fixture-$backend", models = listOf(model),
                sourceType = if (backend == "bailian") ProviderSourceTypes.BAILIAN else ProviderSourceTypes.CUSTOM)
            val runtime = CloudToolsRuntimeConfig(CloudToolsSettings(), CloudToolsCredentials(), listOf(provider))
            assertNull(backend, CloudToolAvailability.unavailableCode("cloud_media", "image_edit", runtime))
            var posts = 0
            var downloads = 0
            val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
                posts++
                val request = chain.request()
                assertEquals("Bearer fixture-$backend", request.header("Authorization"))
                val body = JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals(modelId, body.getString("model"))
                val urlArray = JSONArray().put(JSONObject().put("url", downloadUrl))
                val response = when (backend) {
                    "xai" -> {
                        assertTrue(request.url.encodedPath.endsWith("/images/edits"))
                        assertEquals("2k", body.getString("resolution"))
                        assertEquals("3:2", body.getString("aspect_ratio"))
                        val input = body.getJSONObject("image")
                        assertEquals(dataUri, input.getString("url"))
                        assertEquals("image_url", input.getString("type"))
                        JSONObject().put("data", JSONArray().put(JSONObject().put("b64_json", encoded)))
                    }
                    "bailian" -> {
                        assertTrue(request.url.encodedPath.endsWith("/multimodal-generation/generation"))
                        assertEquals(dataUri, body.getJSONObject("input").getJSONArray("messages").getJSONObject(0)
                            .getJSONArray("content").getJSONObject(0).getString("image"))
                        JSONObject().put("output", JSONObject().put("results", urlArray))
                    }
                    else -> {
                        assertTrue(request.url.encodedPath.endsWith("/images/generations"))
                        assertEquals(dataUri, body.getString("image"))
                        JSONObject().put(if (backend == "siliconflow") "images" else "data", urlArray)
                    }
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(response.toString().toResponseBody("application/json".toMediaType())).build()
            }.build())
            val downloader = CloudMediaDownload(OkHttpClient.Builder().addInterceptor { chain ->
                downloads++
                assertEquals(downloadUrl, chain.request().url.toString())
                assertNull(chain.request().header("Authorization"))
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(png.toResponseBody("image/png".toMediaType())).build()
            }.build())
            val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { reference ->
                if (reference != "admitted") throw CloudApiException("cloud_input_unreadable")
                CloudInputFile("image.png", "image/png", png.size.toLong()) { png.inputStream() }
            }, { _, _, _ -> JSONObject().put("artifact_id", "edit-result") }, "fixture-${UUID.randomUUID()}")
            val args = JSONObject().put("operation", "image_edit").put("provider_id", backend).put("model", modelId)
                .put("prompt", "change color").put("request_id", "fixture-edit").put("image_path", "denied")
            if (backend == "xai") args.put("size", "2K").put("aspect_ratio", "3:2")
            assertEquals(backend, "cloud_input_unreadable", CloudMediaTools.executeConfigured(context, args, runtime,
                transport, downloader).getString("error"))
            assertEquals(0, posts)
            val result = CloudMediaTools.executeConfigured(context, args.put("image_path", "admitted"), runtime, transport, downloader)
            assertTrue("$backend: $result", result.getBoolean("ok"))
            assertTrue(CloudMediaTools.executeConfigured(context, args, runtime, transport, downloader).getBoolean("reused_request"))
            assertEquals(1, posts)
            assertEquals(if (backend == "xai") 0 else 1, downloads)
        }
    }

    @Test fun explicitImageModelIsAvailableWhileOtherCloudToolsRemainDisabled() {
        assertNull(CloudToolAvailability.unavailableCode("cloud_media", "image_generate", config))
        assertEquals("cloud_tools_disabled", CloudToolAvailability.unavailableCode("cloud_media", "video_generate", config))
        assertEquals("cloud_credentials_missing", CloudToolAvailability.unavailableCode("cloud_media", "image_generate",
            CloudToolsRuntimeConfig(config.settings, CloudToolsCredentials())))
    }

    @Test fun defaultProtocolOmitsUnsupportedLegacyResponseFormatAndNormalizesEndpoint() {
        assertEquals("https://images.example.invalid/v1/images/generations", OnlineImageGeneration.endpoint(online))
        assertEquals("https://images.example.invalid/v1/images/generations", OnlineImageGeneration.endpoint(
            online.copy(baseUrl = "https://images.example.invalid/v1/images/generations/")))
        val body = OnlineImageGeneration.request(JSONObject().put("prompt", "a tree").put("size", "1024*1024"), online)
        assertFalse(body.has("response_format"))
        assertEquals("1024x1024", body.getString("size"))
        assertEquals("b64_json", OnlineImageGeneration.request(JSONObject().put("prompt", "a tree"),
            online.copy(responseFormat = "b64_json")).getString("response_format"))
        assertTrue(runCatching { OnlineImageGeneration.endpoint(online.copy(protocol = "unknown")) }.isFailure)
    }

    @Test fun generationPublishesImageReceiptAndReplayNeverBillsAgain() = runBlocking {
        val calls = AtomicInteger(); val saves = AtomicInteger()
        val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            assertEquals("/v1/images/generations", chain.request().url.encodedPath)
            assertEquals("Bearer fixture-key", chain.request().header("Authorization"))
            val body = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            assertEquals("fixture-image", JSONObject(body).getString("model"))
            val response = JSONObject().put("data", JSONArray().put(JSONObject().put("b64_json", Base64.getEncoder().encodeToString(png))))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(response.toString().toResponseBody("application/json".toMediaType())).build()
        }.build())
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(),
            { error("No input") }, { _, mime, bytes ->
                saves.incrementAndGet(); assertEquals("image/png", mime); assertArrayEquals(png, bytes)
                JSONObject().put("ok", true).put("artifact_id", "fixture-artifact").put("mime_type", mime)
                    .put("content_uri", "content://fixture/image")
            }, "image-scope-${UUID.randomUUID()}")
        val args = JSONObject().put("operation", "image_generate").put("prompt", "a tree")
            .put("request_id", "request-${UUID.randomUUID()}")
        val first = CloudMediaTools.executeConfigured(context, args, config, transport)
        val replay = CloudMediaTools.executeConfigured(context, args, config, transport)
        assertTrue(first.toString(), first.getBoolean("ok"))
        assertEquals("fixture-artifact", first.getJSONArray("files").getJSONObject(0).getString("artifact_id"))
        assertTrue(replay.getBoolean("reused_request"))
        assertEquals(1, calls.get()); assertEquals(1, saves.get())
    }

    @Test fun ambiguousNetworkFailureCannotResubmitPaidGeneration() = runBlocking {
        val calls = AtomicInteger()
        val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor {
            calls.incrementAndGet(); throw java.io.IOException("fixture timeout")
        }.build())
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
            { _, _, _ -> error("No output") }, "unknown-image-${UUID.randomUUID()}")
        val args = JSONObject().put("operation", "image_generate").put("prompt", "a tree").put("request_id", "request-${UUID.randomUUID()}")
        assertTrue(CloudMediaTools.executeConfigured(context, args, config, transport).getBoolean("outcome_unknown"))
        assertEquals("request_outcome_unknown", CloudMediaTools.executeConfigured(context, args, config, transport).getString("error"))
        assertEquals(1, calls.get())
    }

    @Test fun wrongResponseContentTypeCannotBeTreatedAsAValidPaidResultOrRetried() = runBlocking {
        val calls = AtomicInteger()
        val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{}".toResponseBody("text/html".toMediaType())).build()
        }.build())
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
            { _, _, _ -> error("No output") }, "content-type-${UUID.randomUUID()}")
        val args = JSONObject().put("operation", "image_generate").put("prompt", "a tree").put("request_id", "request-${UUID.randomUUID()}")
        assertEquals("invalid_json_content_type", CloudMediaTools.executeConfigured(context, args, config, transport).getString("error"))
        assertEquals("request_outcome_unknown", CloudMediaTools.executeConfigured(context, args, config, transport).getString("error"))
        assertEquals(1, calls.get())
    }

    @Test fun unsupportedOrUnboundedImagePayloadsFailClosed() {
        assertTrue(runCatching { OnlineImageGeneration.decodeImage("not base64", 1024) }.isFailure)
        assertTrue(runCatching { OnlineImageGeneration.decodeImage(Base64.getEncoder().encodeToString("<svg/>".toByteArray()), 1024) }.isFailure)
        assertTrue(runCatching { OnlineImageGeneration.decodeImage(Base64.getEncoder().encodeToString(png), 4) }.isFailure)
        listOf("http://example.invalid/a", "https://127.0.0.1/a", "https://169.254.169.254/a", "https://key@example.invalid/a").forEach {
            assertTrue(it, runCatching { CloudMediaDownload.validatedPublicImageUrl(it) }.isFailure)
        }
    }
    @Test fun roleBindsAccountAndCanBeExplicitlyOverriddenWithoutFallingBackWhenDisabled() = runBlocking {
        val model = Model(id = "local-row", modelId = "gpt-image-1", displayName = "Image", outputModalities = listOf("image"))
        val first = OpenAiCompatibleProviderSetting(id = "a", name = "One", baseUrl = "https://api.openai.com/v1",
            apiKey = "key-a", models = listOf(model))
        val second = first.copy(id = "b", name = "Two", apiKey = "key-b")
        val settings = CloudToolsSettings(defaultImageGeneration = io.github.mangi.nexo.data.model.ImageModelBinding("b", "local-row"),
            defaultImageEditing = io.github.mangi.nexo.data.model.ImageModelBinding("a", "local-row"))
        val runtime = CloudToolsRuntimeConfig(settings, CloudToolsCredentials(), listOf(first, second))
        val headers = mutableListOf<String?>()
        val transport = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
            headers += chain.request().header("Authorization")
            val json = JSONObject().put("data", JSONArray().put(JSONObject().put("b64_json", Base64.getEncoder().encodeToString(png))))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(json.toString().toResponseBody("application/json".toMediaType())).build()
        }.build())
        val context = CloudToolContext(RuntimeEnvironment.getApplication(), mediaController(), { error("No input") },
            { _, _, _ -> JSONObject().put("ok", true).put("artifact_id", "generated") }, "binding-${UUID.randomUUID()}")
        fun args() = JSONObject().put("operation", "image_generate").put("prompt", "tree").put("request_id", "req-${UUID.randomUUID()}")
        assertTrue(CloudMediaTools.executeConfigured(context, args(), runtime, transport).optBoolean("ok"))
        assertTrue(CloudMediaTools.executeConfigured(context, args().put("provider_id", "a"), runtime, transport).optBoolean("ok"))
        val disabled = CloudToolsRuntimeConfig(settings, CloudToolsCredentials(), listOf(first, second.copy(isEnabled = false)))
        assertEquals("default_image_model_unavailable", CloudMediaTools.executeConfigured(context, args(), disabled, transport).optString("error"))
        assertEquals("default_image_model_unavailable", CloudToolAvailability.unavailableCode(io.github.mangi.nexo.agent.model.AgentCloudToolCatalog.MEDIA, "image_generate", disabled))
        assertEquals("a", OnlineImageGeneration.boundCandidate(runtime.imageProviders, true, checkNotNull(settings.defaultImageEditing))?.provider?.id)
        assertEquals(listOf("Bearer key-b", "Bearer key-a"), headers)
    }

}
