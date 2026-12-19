package io.github.mangi.nexo.agent.cloud

import android.app.Application
import io.github.mangi.nexo.agent.model.AgentCloudToolCatalog
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.model.CloudBailianConfig
import io.github.mangi.nexo.data.model.CloudCapabilities
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.VideoModelBinding
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Transport fixtures never leave the process or bill a provider. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [CloudAtomicFileRenameShadow::class])
class OnlineVideoGenerationTest {
    private val text = Model("local-t2v", "wan2.7-t2v", "Wan T2V")
    private val image = Model("local-i2v", "wan2.6-i2v-flash", "Wan I2V")
    private val cn = OpenAiCompatibleProviderSetting(
        id = "cn-account", name = "CN", baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1/",
        sourceType = ProviderSourceTypes.BAILIAN, apiKey = "fixture-cn", models = listOf(text, image),
    )
    private val sg = cn.copy(id = "sg-account", apiKey = "fixture-media-key-6b9e",
        baseUrl = "https://fixture-sg.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1")
    private val enabled = CloudToolsSettings(enabled = true)
    private val defaults = enabled.copy(defaultVideoGeneration = VideoModelBinding(cn.id, text.id),
        defaultImageToVideo = VideoModelBinding(sg.id, image.id))

    @Test fun bindingsAreModeSpecificStableAndExplicitSelectionCannotBorrowCredentials() {
        val config = config(defaults)
        assertEquals(cn.id, OnlineVideoGeneration.resolve(config, generate())?.provider?.id)
        val withImage = generate().put("path", "artifact:frame")
        assertEquals(sg.id, OnlineVideoGeneration.resolve(config, withImage)?.provider?.id)
        assertEquals(image.id, OnlineVideoGeneration.resolve(config, withImage)?.model?.id)
        assertEquals(sg.id, OnlineVideoGeneration.resolve(config, generate().put("provider_id", sg.id)
            .put("model", text.modelId))?.provider?.id)
        assertEquals(text.id, OnlineVideoGeneration.resolve(config, generate().put("provider_id", sg.id)
            .put("model", text.id))?.model?.id)
        assertEquals(image.id, OnlineVideoGeneration.resolve(config, withImage.put("provider_id", cn.id)
            .put("model_id", image.id))?.model?.id)
        assertEquals("video_model_not_found", unavailable(config, withImage.put("model_id", text.id)))
        assertEquals("video_model_not_found", unavailable(config, generate().put("provider_id", "missing").put("model", text.modelId)))
        assertEquals("video_model_not_found", unavailable(config, generate().put("model_id", text.id)))
        assertEquals(cn.id, OnlineVideoGeneration.resolve(config, generate().put("model", text.modelId))?.provider?.id)
        assertEquals("video_model_conflicts_with_default", unavailable(config, generate().put("model", "wan2.7-t2v-2026-06-12")))
        assertNull(OnlineVideoGeneration.resolve(config(enabled), generate().put("model", text.modelId)))
        assertNull(OnlineVideoGeneration.resolve(config(enabled), generate()))

        val stale = config(defaults, listOf(cn.copy(models = listOf(text.copy(id = "recreated"), image)), sg))
        assertEquals("default_video_model_unavailable", unavailable(stale, generate()))
        assertEquals("default_video_model_unavailable", unavailable(stale, generate().put("model", text.modelId)))
        val ambiguous = config(enabled, listOf(cn.copy(models = listOf(text, text.copy(id = "another-row")))))
        assertEquals("video_model_selection_required", unavailable(ambiguous,
            generate().put("provider_id", cn.id).put("model", text.modelId)))
        assertNull(unavailable(ambiguous, generate().put("provider_id", cn.id).put("model_id", text.id)))
    }

    @Test fun candidatesRequireEnabledCompatibleWanAndAnEligibleProviderConnection() {
        val bad = listOf(
            cn.copy(id = "disabled", isEnabled = false),
            cn.copy(id = "oauth", authMode = ProviderAuthModes.OPENAI_CHATGPT),
            cn.copy(id = "no-key", apiKey = ""),
            cn.copy(id = "header-injection", apiKey = "fixture\r\nkey"),
            cn.copy(id = "non-ascii-key", apiKey = "fixture-雪"),
            cn.copy(id = "wrong-source", sourceType = ProviderSourceTypes.OPENAI),
            cn.copy(id = "host-spoof", baseUrl = "https://dashscope.aliyuncs.com.invalid/compatible-mode/v1"),
            cn.copy(id = "query", baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1?account=x"),
            cn.copy(id = "port", baseUrl = "https://dashscope.aliyuncs.com:8443/compatible-mode/v1"),
            cn.copy(id = "wrong-path", baseUrl = "https://dashscope.aliyuncs.com/v1"),
            cn.copy(id = "workspace-spoof", baseUrl = "https://fixture.cn-beijing.maas.aliyuncs.com.invalid/api/v1"),
            cn.copy(id = "extra-workspace-label", baseUrl = "https://other.fixture.cn-beijing.maas.aliyuncs.com/api/v1"),
            cn.copy(id = "disabled-model", models = listOf(text.copy(isEnabled = false))),
            cn.copy(id = "not-video", models = listOf(text.copy(modelId = "wan2.6-image"))),
        )
        assertEquals(listOf(cn.id, sg.id), OnlineVideoGeneration.candidates(listOf(cn, sg) + bad, false).map { it.provider.id })
        assertEquals(listOf(image.id), OnlineVideoGeneration.candidates(listOf(cn) + bad, true).map { it.model.id })
        val snapshot = text.copy(modelId = "wan2.7-t2v-2026-06-12")
        val public = sg.copy(baseUrl = "https://dashscope-intl.aliyuncs.com/api/v1", models = listOf(snapshot))
        assertEquals(snapshot, OnlineVideoGeneration.candidates(listOf(public), false).single().model)
    }

    @Test fun nativeArkCatalogDoesNotCreateAnOpenAiVideoRoute() {
        val ark = OpenAiCompatibleProviderSetting(
            id = "ark", name = "Ark", baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
            apiKey = "fixture-ark",
            models = listOf(Model("video", "doubao-seedance-fixture", "Video", outputModalities = listOf("video"))),
        )
        for (fromImage in listOf(false, true)) {
            assertTrue(OnlineVideoGeneration.candidates(listOf(ark), fromImage, emptyMap()).isEmpty())
        }
        assertNull(OnlineVideoGeneration.relayVideoGenerationUrl(ark))
        val relay = ark.copy(id = "relay", baseUrl = "https://relay.example/v1")
        assertEquals("https://relay.example/v1/videos/generations", OnlineVideoGeneration.relayVideoGenerationUrl(relay))
        assertEquals("video", OnlineVideoGeneration.candidates(listOf(relay), false, emptyMap()).single().model.id)
    }

    @Test fun cloudAndOperationGatesApplyBeforeConnectedRequests(): Unit = runBlocking {
        val ctx = context()
        val never = transport { error("Denied request made HTTP call") }
        val args = generate().put("provider_id", cn.id).put("model_id", text.id)
        val disabledOperation = CloudCapabilities.defaultRoutes().toMutableMap().apply {
            put("video_generate", getValue("video_generate").copy(enabled = false))
        }
        val invalidOperation = CloudCapabilities.defaultRoutes().toMutableMap().apply {
            put("video_generate", getValue("video_generate").copy(timeoutSeconds = 601))
        }
        val cases = listOf(
            "cloud_tools_disabled" to config(defaults.copy(enabled = false)),
            "cloud_operation_disabled" to config(defaults.copy(routes = disabledOperation)),
            "cloud_configuration_invalid" to config(defaults.copy(routes = invalidOperation)),
        )
        for ((code, runtime) in cases) {
            assertEquals(code, unavailable(runtime, args))
            assertEquals(code, CloudMediaTools.executeConfigured(ctx, args, runtime, never).getString("error"))
        }
        assertNull(unavailable(config(enabled), args))
        assertTrue(CloudToolAvailability.isAvailable(AgentCloudToolCatalog.MEDIA, config(defaults)))
        assertFalse(CloudToolAvailability.isAvailable(AgentCloudToolCatalog.DOCUMENT, config(defaults)))
    }

    @Test fun connectedVideoPersistsOriginalProviderForPollingAcrossRuns(): Unit = runBlocking {
        val id = "connected-wan-task"
        val scope = UUID.randomUUID().toString()
        val runtime = config(defaults)
        val calls = mutableListOf<String>()
        val wire = transport { request ->
            calls += request.method
            assertEquals("fixture-sg.ap-southeast-1.maas.aliyuncs.com", request.url.host)
            assertEquals("Bearer ${sg.apiKey}", request.header("Authorization"))
            if (request.method == "POST") {
                assertEquals("enable", request.header("X-DashScope-Async"))
                assertEquals("/api/v1/services/aigc/video-generation/video-synthesis", request.url.encodedPath)
                val body = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                assertEquals(image.modelId, body.getString("model"))
                assertTrue(body.getJSONObject("input").getString("img_url").startsWith("data:image/png;base64,"))
            } else assertEquals("/api/v1/tasks/$id", request.url.encodedPath)
            pending(id)
        }
        val args = generate().put("image_path", "artifact:frame")
        val submitted = CloudMediaTools.executeConfigured(context(scope), args, runtime, wire, submitVideoOnly = true)
        assertTrue(submitted.toString(), submitted.getBoolean("pending"))
        assertEquals(sg.id, submitted.getString("provider_id"))
        assertEquals(image.id, submitted.getString("model_id"))
        assertEquals(image.modelId, submitted.getString("model"))
        assertEquals(id, submitted.getString("task_id"))
        val replay = CloudMediaTools.executeConfigured(context(scope), args, runtime, wire, submitVideoOnly = true)
        assertTrue(replay.getBoolean("reused_request"))
        val record = CloudMediaTaskStore(context(scope)).load(id)
        assertEquals(sg.id, record.getString("provider_id"))
        assertEquals(image.id, record.getString("model_id"))
        assertEquals("https://fixture-sg.ap-southeast-1.maas.aliyuncs.com", record.getString("endpoint"))
        assertFalse(record.toString().contains(sg.apiKey))
        assertEquals(listOf("POST"), calls)

        val switched = defaults.copy(defaultImageToVideo = VideoModelBinding(cn.id, image.id))
        val query = status(id)
        val withoutModel = config(switched, listOf(cn, sg.copy(models = emptyList())))
        assertNull(unavailable(withoutModel, query))
        val resumed = CloudMediaTools.executeConfigured(context(scope), query, withoutModel, wire)
        assertTrue(resumed.getBoolean("pending"))
        assertEquals(sg.id, resumed.getString("provider_id"))
        assertEquals(image.id, resumed.getString("model_id"))
        val list = JSONObject().put("operation", "media_tasks")
        assertNull(unavailable(withoutModel, list))
        assertEquals(id, CloudMediaTools.executeConfigured(context(scope), list, withoutModel, wire)
            .getJSONArray("tasks").getJSONObject(0).getString("task_id"))
        val rejected = listOf(
            "media_task_account_changed" to listOf(cn, sg.copy(apiKey = "rotated-fixture")),
            "media_task_endpoint_changed" to listOf(cn, sg.copy(baseUrl = cn.baseUrl)),
            "media_task_provider_unavailable" to listOf(cn),
        )
        for ((code, providers) in rejected) {
            assertEquals(code, CloudMediaTools.executeConfigured(context(scope), query, config(switched, providers), wire).getString("error"))
        }
        assertEquals(listOf("POST", "GET"), calls)
    }

    @Test fun connectedSubmitPreservesTaskIdWithoutPollingWhenStatusRouteIsDisabled(): Unit = runBlocking {
        val runtime = config(defaults.copy(routes = CloudCapabilities.defaultRoutes().toMutableMap().apply {
            put("video_status", getValue("video_status").copy(enabled = false))
        }))
        val id = "task-poll-disabled"
        var submitted = 0
        val wire = transport { request ->
            assertEquals("POST", request.method)
            submitted++
            pending(id)
        }
        val ctx = context()
        val result = CloudMediaTools.executeConfigured(ctx, generate(), runtime, wire)
        assertTrue(result.getBoolean("pending"))
        assertEquals(id, result.getString("task_id"))
        assertEquals("cloud_operation_disabled", result.getString("poll_unavailable_code"))
        assertEquals("cloud_operation_disabled", unavailable(runtime, status(id)))
        assertEquals("cloud_operation_disabled", CloudMediaTools.executeConfigured(ctx, status(id), runtime, wire).getString("error"))
        assertEquals(1, submitted)
    }

    @Test fun legacyTaskAndRequestRemainOnLegacyAccountEvenAfterSettingConnectedDefault(): Unit = runBlocking {
        val id = "legacy-wan-task"
        val ctx = context()
        val args = generate()
        val legacy = config(enabled.copy(bailian = CloudBailianConfig(workspaceId = "fixture-workspace")),
            credentials = CloudToolsCredentials(bailianApiKey = "fixture-legacy"))
        val calls = mutableListOf<String>()
        val wire = transport { request ->
            calls += request.method
            assertEquals("fixture-workspace.cn-beijing.maas.aliyuncs.com", request.url.host)
            assertEquals("Bearer fixture-legacy", request.header("Authorization"))
            pending(id)
        }
        val first = CloudMediaTools.executeConfigured(ctx, args, legacy, wire, submitVideoOnly = true)
        assertEquals(id, first.getString("task_id"))
        assertFalse(CloudMediaTaskStore(ctx).load(id).has("provider_id"))
        val switched = config(legacy.settings.copy(defaultVideoGeneration = defaults.defaultVideoGeneration), credentials = legacy.credentials)
        assertEquals("request_id_conflict", CloudMediaTools.executeConfigured(ctx, args, switched, wire, submitVideoOnly = true).getString("error"))
        args.put("model", text.modelId)
        assertEquals("request_id_conflict", CloudMediaTools.executeConfigured(ctx, args, switched, wire, submitVideoOnly = true).getString("error"))
        val replay = CloudMediaTools.executeConfigured(ctx, args, legacy, wire, submitVideoOnly = true)
        assertTrue(replay.getBoolean("reused_request"))
        assertTrue(CloudMediaTools.executeConfigured(ctx, status(id), switched, wire).getBoolean("pending"))
        val noLegacyKey = config(switched.settings)
        assertEquals("media_task_account_changed", CloudMediaTools.executeConfigured(ctx, status(id), noLegacyKey, wire).getString("error"))
        assertEquals(listOf("POST", "GET"), calls)
    }

    @Test fun oldSettingsDecodeWithoutCreatingAnyVideoBinding() {
        val json = Json { ignoreUnknownKeys = true }
        val old = json.decodeFromString<CloudToolsSettings>(
            """{"enabled":true,"bailianAccountId":"legacy","bailian":{"workspaceId":"old","videoGenerationModel":"wan2.7-t2v"}}""",
        )
        assertNull(old.defaultVideoGeneration)
        assertNull(old.defaultImageToVideo)
        assertEquals("legacy", old.bailianAccountId)
        assertEquals("old", old.bailian.workspaceId)
        val updated = old.copy(defaultVideoGeneration = defaults.defaultVideoGeneration, defaultImageToVideo = defaults.defaultImageToVideo)
        assertEquals(updated, json.decodeFromString<CloudToolsSettings>(json.encodeToString(updated)))
    }

    private fun config(settings: CloudToolsSettings, providers: List<OpenAiCompatibleProviderSetting> = listOf(cn, sg),
        credentials: CloudToolsCredentials = CloudToolsCredentials()): CloudToolsRuntimeConfig =
        CloudToolsRuntimeConfig(settings, credentials, providers)

    private fun unavailable(config: CloudToolsRuntimeConfig, args: JSONObject): String? =
        CloudToolAvailability.unavailableCode(AgentCloudToolCatalog.MEDIA, args.getString("operation"), config, args)

    private fun generate() = JSONObject().put("operation", "video_generate").put("request_id", UUID.randomUUID().toString())
        .put("prompt", "A lighthouse turning")

    private fun status(id: String) = JSONObject().put("operation", "video_status").put("task_id", id)

    private fun context(scope: String = UUID.randomUUID().toString()): CloudToolContext {
        val controller = AgentRunController()
        controller.bindExecutionIdentity(RunRequest(RunId("run-${UUID.randomUUID()}"), RunSource.CHAT, RunMode.CHAT, HostId("local")))
        return CloudToolContext(RuntimeEnvironment.getApplication(), controller, { reference ->
            assertEquals("artifact:frame", reference)
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
            CloudInputFile("frame.png", "image/png", png.size.toLong(), { png.inputStream() })
        }, { _, _, _ -> error("No output expected") }, scope)
    }

    private fun pending(id: String) = JSONObject().put("output", JSONObject().put("task_id", id).put("task_status", "PENDING"))

    private fun transport(handle: (Request) -> JSONObject): CloudApiTransport = CloudApiTransport(OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(handle(request).toString().toResponseBody("application/json".toMediaType())).build()
        }.build())
}
