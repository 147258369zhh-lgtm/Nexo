package io.github.mangi.nexo.agent.cloud

import android.app.Application
import android.Manifest
import android.content.pm.ProviderInfo
import android.net.Uri
import android.provider.DocumentsContract
import android.util.AtomicFile
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.model.CloudBailianConfig
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.data.repository.GeneratedFilesArchiveSettingsStore
import io.github.mangi.nexo.data.repository.GeneratedFilesPublicationStore
import io.github.mangi.nexo.data.repository.NexoArtifactLedger
import io.github.mangi.nexo.fork.projects.ProjectTestDocumentsProvider
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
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
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.annotation.Config

/** In-memory HTTP fixtures: these tests never reach a real API or create billable work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, shadows = [CloudAtomicFileRenameShadow::class])
class CloudMediaRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val config get() = CloudToolsRuntimeConfig(CloudToolsSettings(enabled = true,
        bailian = CloudBailianConfig(workspaceId = "fixture")), CloudToolsCredentials(bailianApiKey = "fixture-key"))

    @Test fun changedRequestIdCannotRepeatAnUnresolvedGeneration() = runBlocking {
        val ledger = CloudRequestLedger(app, "dedupe-${UUID.randomUUID()}")
        val fingerprint = CloudRequestLedger.fingerprint(JSONObject().put("prompt", "fixture"))
        val submissions = AtomicInteger()
        val first = ledger.execute("first-request", "video_generate", fingerprint) {
            submissions.incrementAndGet()
            JSONObject().put("task_id", "task-1").put("task_status", "PENDING")
        }
        assertEquals("task-1", first.getString("task_id"))
        val blocked = ledger.execute("second-request", "video_generate", fingerprint,
            resolvePending = { JSONObject().put("task_status", "RUNNING") }) {
            submissions.incrementAndGet()
            JSONObject()
        }
        assertEquals("matching_request_unresolved", blocked.getString("error"))
        assertEquals(1, submissions.get())
        ledger.execute("third-request", "video_generate", fingerprint,
            resolvePending = { JSONObject().put("task_status", "FAILED").put("error", "media_task_failed") }) {
            submissions.incrementAndGet()
            JSONObject().put("ok", true)
        }
        assertEquals(2, submissions.get())
    }

    @Test fun unresolvedGenerationBlocksDifferentRouteAndRequestId() = runBlocking {
        val scope = "cross-route-${UUID.randomUUID()}"
        val legacyScope = "legacy-$scope"
        val old = CloudRequestLedger(app, legacyScope)
        try {
            old.execute("first-request", "video_generate", "route-a") {
                throw CloudApiException("timeout", outcomeUnknown = true)
            }
            fail("Expected timeout")
        } catch (expected: CloudApiException) {
            assertTrue(expected.outcomeUnknown)
        }
        val ledger = CloudRequestLedger(app, scope, setOf(legacyScope))
        val blocked = ledger.execute("second-request", "video_generate", "route-b") {
            fail("Must not submit after an unconfirmed request")
            JSONObject()
        }
        assertEquals("matching_request_unresolved", blocked.getString("error"))
        assertEquals("request_id_conflict", assertThrows(CloudApiException::class.java) {
            runBlocking { ledger.execute("first-request", "video_generate", "route-b") { JSONObject() } }
        }.code)
    }

    @Test fun completedLegacyRequestIsReusedAndRejectedRequestDoesNotBlock() = runBlocking {
        val scope = "legacy-result-${UUID.randomUUID()}"
        val legacyScope = "legacy-$scope"
        val old = CloudRequestLedger(app, legacyScope)
        old.execute("success-request", "image_generate", "route-a") { JSONObject().put("ok", true) }
        val ledger = CloudRequestLedger(app, scope, setOf(legacyScope))
        assertTrue(ledger.execute("success-request", "image_generate", "route-a") {
            fail("Must reuse the completed request")
            JSONObject()
        }.getBoolean("reused_request"))
        try {
            old.execute("rejected-request", "video_generate", "route-a") {
                throw CloudApiException("http_404", httpStatus = 404)
            }
            fail("Expected rejection")
        } catch (expected: CloudApiException) {
            assertFalse(expected.outcomeUnknown)
        }
        assertTrue(ledger.execute("new-request", "video_generate", "route-b") {
            JSONObject().put("ok", true)
        }.getBoolean("ok"))
    }

    @Test fun concurrentDifferentIdsShareOnePendingSubmission() = runBlocking {
        val ledger = CloudRequestLedger(app, "concurrent-${UUID.randomUUID()}")
        val fingerprint = CloudRequestLedger.fingerprint(JSONObject().put("prompt", "fixture"))
        val submissions = AtomicInteger()
        val results = (1..2).map { index ->
            async(Dispatchers.IO) {
                ledger.execute("request-$index", "video_generate", fingerprint) {
                    submissions.incrementAndGet()
                    delay(50)
                    JSONObject().put("task_id", "task-1").put("task_status", "PENDING")
                }
            }
        }.map { it.await() }
        assertEquals(1, submissions.get())
        assertEquals(1, results.count { it.optString("error") == "matching_request_unresolved" })
    }

    @Test fun unknownSubmissionCannotBeRepeatedWithAnotherRequestId() = runBlocking {
        val ledger = CloudRequestLedger(app, "unknown-${UUID.randomUUID()}")
        val fingerprint = CloudRequestLedger.fingerprint(JSONObject().put("prompt", "fixture"))
        try {
            ledger.execute("first-request", "music_generate", fingerprint) {
                throw CloudApiException("timeout", outcomeUnknown = true)
            }
            fail("Expected timeout")
        } catch (expected: CloudApiException) {
            assertTrue(expected.outcomeUnknown)
        }
        val result = ledger.execute("second-request", "music_generate", fingerprint) {
            fail("Must not resubmit")
            JSONObject()
        }
        assertEquals("matching_request_unresolved", result.getString("error"))
    }

    @Test fun duplicateImageTaskCannotReplaceAnExistingVideoFromAnotherAccount() {
        val store = CloudMediaTaskStore(context("task-conflict-${UUID.randomUUID()}"))
        val id = "collision"
        store.create(id, "video", "https://fixture.example", "original", "video-model", pending(id))
        val failure = assertThrows(CloudApiException::class.java) {
            store.create(id, "image", "https://other.example", "second", "image-model", pending(id))
        }
        assertTrue(failure.outcomeUnknown)
        assertEquals("media_task_id_conflict", failure.code)
        assertEquals("original", store.load(id).getString("account"))
        assertEquals("video", store.load(id).getString("kind"))
    }

    @Test fun failedSpeechSaveCannotProduceSuccessOrASecondBillableRequest() = runBlocking {
        val scope = "speech-${UUID.randomUUID()}"
        val ctx = CloudToolContext(app, context(scope).controller, { error("No input") },
            { _, _, _ -> JSONObject().put("ok", false) }, scope)
        val args = JSONObject().put("operation", "speech_synthesize").put("text", "fixture")
            .put("request_id", "speech-${UUID.randomUUID()}")
        val runtime = CloudToolsRuntimeConfig(CloudToolsSettings(enabled = true),
            CloudToolsCredentials(deepSeekApiKey = "fixture-key"))
        val requests = AtomicInteger()
        val wire = CloudApiTransport(OkHttpClient.Builder().addInterceptor { chain ->
            requests.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("RIFF1234WAVE".toResponseBody("audio/wav".toMediaType())).build()
        }.build())
        val first = CloudMediaTools.executeConfigured(ctx, args, runtime, wire)
        assertFalse(first.getBoolean("ok"))
        assertFalse(first.getBoolean("retry_safe"))
        assertEquals("media_result_save_failed", first.getString("error"))
        val retry = CloudMediaTools.executeConfigured(ctx, args, runtime, wire)
        assertEquals("request_outcome_unknown", retry.getString("error"))
        assertEquals(1, requests.get())
    }

    @Test fun restartedRunCanFindItsOwnTaskButAnotherSubjectOrProjectCannot() {
        val scope = "subject-${UUID.randomUUID()}"
        val first = context(scope, "project-a")
        val store = CloudMediaTaskStore(first)
        val task = "task-${UUID.randomUUID()}"
        store.create(task, "video", "https://fixture.cn-beijing.maas.aliyuncs.com", "account-hash", "wan2.7-t2v", pending(task))
        assertEquals(task, CloudMediaTaskStore(context(scope, "project-a")).load(task).getString("task_id"))
        assertEquals(1, CloudMediaTaskStore(context(scope, "project-a")).list().length())
        assertTrue(runCatching { CloudMediaTaskStore(context("other-$scope", "project-a")).load(task) }.isFailure)
        assertTrue(runCatching { CloudMediaTaskStore(context(scope, "project-b")).load(task) }.isFailure)
        val text = app.noBackupFilesDir.resolve("cloud-media-tasks-v1").walkTopDown().filter { it.extension == "json" }.joinToString { it.readText() }
        assertFalse(text.contains("fixture-key"))
    }

    @Test fun repeatingVideoSubmissionRestoresTaskWithoutCreatingAnotherBillableJob() = runBlocking {
        val task = "task-${UUID.randomUUID()}"
        val posts = AtomicInteger(); val gets = AtomicInteger()
        val transport = transport { request ->
            if (request.method == "POST") { posts.incrementAndGet(); assertEquals("enable", request.header("X-DashScope-Async")); pending(task) }
            else { gets.incrementAndGet(); pending(task) }
        }
        val ctx = context("repeat-${UUID.randomUUID()}")
        val args = JSONObject().put("operation", "video_generate").put("request_id", "request-${UUID.randomUUID()}").put("prompt", "a tree moves")
        val first = CloudMediaTools.executeConfigured(ctx, args, config, transport)
        val second = CloudMediaTools.executeConfigured(ctx, args, config, transport)
        assertTrue(first.toString(), first.getBoolean("ok"))
        assertTrue(first.getBoolean("pending"))
        assertTrue(second.toString(), second.getBoolean("ok"))
        assertEquals(task, second.getString("task_id"))
        assertEquals(1, posts.get())
        assertEquals(2, gets.get())
        assertTrue(second.getBoolean("reused_request"))
    }

    @Test fun providerWanPollsWithOriginalProviderKeyAcrossRunsWithoutReposting() = runBlocking {
        val task = "task-${UUID.randomUUID()}"
        val provider = io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting(
            id = "wan", name = "Wan", baseUrl = "https://dashscope.aliyuncs.com",
            sourceType = io.github.mangi.nexo.data.model.ProviderSourceTypes.BAILIAN, apiKey = "fixture-provider-key",
            models = listOf(io.github.mangi.nexo.data.model.Model("image", "wan2.6-t2i", "Wan", outputModalities = listOf("image"))),
        )
        val runtime = CloudToolsRuntimeConfig(CloudToolsSettings(), CloudToolsCredentials(), listOf(provider))
        val subject = "provider-scope-${UUID.randomUUID()}"
        var posts = 0; var gets = 0
        val fixture = transport { request ->
            assertEquals("Bearer fixture-provider-key", request.header("Authorization"))
            if (request.method == "POST") {
                posts++
                assertEquals("enable", request.header("X-DashScope-Async"))
                assertEquals("/api/v1/services/aigc/image-generation/generation", request.url.encodedPath)
            } else {
                gets++
                assertEquals("/api/v1/tasks/$task", request.url.encodedPath)
            }
            pending(task)
        }
        val args = JSONObject().put("operation", "image_generate").put("request_id", "request-${UUID.randomUUID()}")
            .put("prompt", "leaf").put("async", true)
        val started = CloudMediaTools.executeConfigured(context(subject), args, runtime, fixture)
        assertTrue(started.toString(), started.getBoolean("pending"))
        val query = JSONObject().put("operation", "image_status").put("task_id", task)
        val resumed = CloudMediaTools.executeConfigured(context(subject), query, runtime, fixture)
        assertTrue(resumed.toString(), resumed.getBoolean("pending"))
        assertEquals(1, posts)
        assertEquals(2, gets)
        val changed = CloudToolsRuntimeConfig(runtime.settings, runtime.credentials, listOf(provider.copy(apiKey = "fixture-different-key")))
        assertEquals("media_task_account_changed", CloudMediaTools.executeConfigured(context(subject), query, changed, fixture).getString("error"))
        assertEquals(2, gets)
    }

    @Test fun cancelledPollingStopsImmediatelyAndKeepsSubmittedTaskForRecovery() = runBlocking {
        val task = "task-${UUID.randomUUID()}"
        val gets = AtomicInteger()
        val transport = transport { request -> if (request.method == "GET") gets.incrementAndGet(); pending(task) }
        val ctx = context("cancel-${UUID.randomUUID()}")
        val args = JSONObject().put("operation", "video_generate").put("request_id", "request-${UUID.randomUUID()}")
            .put("prompt", "a tree moves").put("wait_seconds", 180)
        val result = async(Dispatchers.IO) { runCatching { CloudMediaTools.executeConfigured(ctx, args, config, transport) } }
        withTimeout(3_000) { while (gets.get() == 0) delay(10) }
        ctx.controller.cancel()
        assertTrue(withTimeout(2_000) { result.await() }.isFailure)
        assertEquals(task, CloudMediaTaskStore(context(ctx.scopeKey)).list().getJSONObject(0).getString("task_id"))
    }

    @Test fun savedResultsSurviveRunRestartAndDoNotQueryAgain() = runBlocking {
        val scope = "saved-${UUID.randomUUID()}"
        val task = "task-${UUID.randomUUID()}"
        val keyHash = java.security.MessageDigest.getInstance("SHA-256").digest("fixture-key".toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val ctx = context(scope)
        val store = CloudMediaTaskStore(ctx)
        fun selectArchive(authority: String) = GeneratedFilesArchiveSettingsStore.selectTree(app,
            DocumentsContract.buildTreeDocumentUri(authority, "root"), authority)
        val archives = listOf("nexo.video.first", "nexo.video.second")
        for (authority in archives) {
            val provider = ProjectTestDocumentsProvider()
            provider.attachInfo(app, ProviderInfo().apply {
                this.authority = authority
                exported = true
                grantUriPermissions = true
                readPermission = Manifest.permission.MANAGE_DOCUMENTS
                writePermission = Manifest.permission.MANAGE_DOCUMENTS
            })
            ShadowContentResolver.registerProviderInternal(authority, provider)
        }
        selectArchive(archives.first())
        val artifactId = "video-$task"
        val file = TerminalPrivateStorage.workspace(app.filesDir).resolve("result.mp4")
        file.parentFile!!.mkdirs()
        val bytes = ByteArray(100) { it.toByte() }
        file.writeBytes(bytes)
        NexoArtifactLedger(app).record(ArtifactRecord(id = artifactId, runId = "run-fixture", path = file.name,
            label = file.name, kind = "file", status = ArtifactStatus.VERIFIED, createdAt = 1L, location = "workspace"))
        val original = GeneratedFilesPublicationStore.attachReceipt(app, artifactId, JSONObject().put("artifact_id", artifactId)
            .put("ok", true).put("path", file.path).put("content_uri", "content://fixture/result").put("mime_type", "video/mp4").put("bytes", 100))
        assertEquals("published", original.getString("publication"))
        val record = store.create(task, "video", config.bailianBaseUrl(), keyHash, "wan2.7-t2v", pending(task))
            .put("task_status", "SUCCEEDED")
            .put("result_urls", JSONArray().put("https://dashscope-result-sh.oss-accelerate.aliyuncs.com/result.mp4"))
            .put("files", JSONArray().put(original))
        store.save(record)
        val persisted = CloudMediaTaskStore(context(scope)).load(task)
        assertEquals("SUCCEEDED", persisted.getString("task_status"))
        assertEquals(1, persisted.getJSONArray("files").length())
        val never = transport { error("saved results must not call HTTP") }
        suspend fun query() = CloudMediaTools.executeConfigured(context(scope), JSONObject().put("operation", "video_status").put("task_id", task), config, never)
        selectArchive(archives.last())
        val result = query()
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals("content://fixture/result", result.getString("content_uri"))
        val changed = result.getJSONArray("files").getJSONObject(0)
        assertEquals("failed", changed.getString("publication"))
        assertFalse(changed.has("visible_uri"))
        assertFalse(changed.has("visible_path"))
        selectArchive(archives.first())
        val restored = query().getJSONArray("files").getJSONObject(0)
        assertEquals(original.getString("visible_uri"), restored.getString("visible_uri"))
        assertArrayEquals(bytes, app.contentResolver.openInputStream(Uri.parse(restored.getString("visible_uri")))!!.use { it.readBytes() })
    }

    @Test fun atomicReplacementCommitsSecondWriteAndFailedWritePreservesCommittedValue() {
        val target = app.noBackupFilesDir.resolve("atomic-fixture-${UUID.randomUUID()}.json")
        fun commit(value: String) {
            val file = AtomicFile(target)
            val output = file.startWrite()
            output.write(value.toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
        }
        commit("first-committed")
        commit("second-committed")
        assertEquals("second-committed", AtomicFile(target).readFully().toString(Charsets.UTF_8))
        val file = AtomicFile(target)
        val incomplete = file.startWrite()
        incomplete.write("uncommitted-partial".toByteArray(Charsets.UTF_8))
        file.failWrite(incomplete)
        assertEquals("second-committed", AtomicFile(target).readFully().toString(Charsets.UTF_8))
    }

    @Test fun ambiguousSubmitCannotBeRepeatedWithTheSameRequestId() = runBlocking {
        val calls = AtomicInteger()
        val ctx = context("unknown-${UUID.randomUUID()}")
        val args = JSONObject().put("operation", "video_generate").put("request_id", "request-${UUID.randomUUID()}").put("prompt", "a tree moves")
        val client = OkHttpClient.Builder().addInterceptor { calls.incrementAndGet(); throw java.io.IOException("fixture timeout") }.build()
        val first = CloudMediaTools.executeConfigured(ctx, args, config, CloudApiTransport(client))
        assertTrue(first.getBoolean("outcome_unknown"))
        val second = CloudMediaTools.executeConfigured(ctx, args, config, CloudApiTransport(client))
        assertEquals("request_outcome_unknown", second.getString("error"))
        assertFalse(second.getBoolean("retry_safe"))
        assertEquals(1, calls.get())
    }

    private fun context(scope: String, project: String? = null): CloudToolContext {
        val controller = AgentRunController()
        controller.bindExecutionIdentity(RunRequest(RunId("run-${UUID.randomUUID()}"), RunSource.CHAT, RunMode.CHAT, HostId("local"), projectId = project))
        return CloudToolContext(app, controller, { error("No file input expected") }, { _, _, _ -> error("No output expected") }, scope)
    }

    private fun pending(task: String) = JSONObject().put("output", JSONObject().put("task_id", task).put("task_status", "PENDING"))

    private fun transport(answer: (okhttp3.Request) -> JSONObject): CloudApiTransport = CloudApiTransport(OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain -> Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(200).message("OK").body(answer(chain.request()).toString().toResponseBody("application/json".toMediaType())).build() }).build())
}
