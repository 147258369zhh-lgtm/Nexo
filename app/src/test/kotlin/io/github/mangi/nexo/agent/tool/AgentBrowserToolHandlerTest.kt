package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.browser.BrowserLocalPreviewResolver
import io.github.mangi.nexo.agent.browser.BrowserToolResult
import io.github.mangi.nexo.agent.cli.BrowserCliBridgeHandler
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.core.AgentLogger
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentBrowserToolHandlerTest {
    @Test
    fun browserOtpRoundTripMatchesSmsPlaceholderAcrossCanonicalizedRunIdAndRedactsDigits() {
        val context = RuntimeEnvironment.getApplication()
        val rawRunId = "chat run 中文 001"
        val canonicalRunId = NexoRunMapper.canonicalRunId(rawRunId)
        assertTrue(canonicalRunId.value.startsWith("run-"))

        val vault = OtpPlaceholderVault()
        val now = System.currentTimeMillis()
        val structured = AgentStructuredDeviceTools(
            context = context,
            logger = NoopLogger,
            root = BoundedRootCommandExecutor(NoopLogger, rootAvailable = { true }),
            rootAvailable = { true },
            otpVault = vault,
            smsQueryRunner = {
                BoundedRootCommandExecutor.Result(
                    exitCode = 0,
                    stdout = "Row: 0 address=10690000, body=【Nexo】您的登录验证码为 482910，5分钟内有效, date=$now",
                    stderr = "",
                    timedOut = false,
                    truncated = false,
                )
            },
        )
        val controller = AgentRunController().apply {
            bindExecutionIdentity(
                RunRequest(
                    runId = canonicalRunId,
                    source = RunSource.CHAT,
                    mode = RunMode.CHAT,
                    hostId = HostId("native-android"),
                ),
            )
        }

        val typedText = AtomicReference<String?>(null)
        val browserHandler = AgentBrowserToolHandler(
            context = context,
            enabled = { true },
            executeBrowser = { _, args, _, _, _, _ ->
                typedText.set(args.optString("text"))
                BrowserToolResult(JSONObject().put("ok", true).put("echo", args.optString("text")).toString())
            },
            runId = rawRunId,
            checkCancellation = {},
            otpRunIdProvider = { OtpRunKeyNormalizer.current(rawRunId) },
            otpVault = vault,
        )

        RuntimeInvocationScope.withController(controller) {
            val smsResult = structured.execute("read_sms_code", JSONObject().put("display_to_user", false))
            requireNotNull(smsResult)
            val smsJson = JSONObject(smsResult.content)
            assertTrue(smsJson.getBoolean("ok"))
            val placeholder = smsJson.getJSONArray("items").getJSONObject(0).getString("code")
            assertEquals("{{OTP_1}}", placeholder)

            val browserRes = browserHandler.execute(
                JSONObject().put("action", "type").put("selector", "#otp").put("text", placeholder),
                "call-otp-browser",
            )
            assertEquals("482910", typedText.get())
            assertTrue(JSONObject(browserRes.content).getBoolean("ok"))
            assertFalse("Real OTP digits must be redacted from tool output", browserRes.content.contains("482910"))
            assertTrue(browserRes.content.contains(OtpPlaceholderVault.REDACTED_OTP_TOKEN))
        }

        // Also works without RuntimeInvocationScope when both sides share raw non-ASCII runId.
        val standaloneVault = OtpPlaceholderVault()
        val standaloneStructured = AgentStructuredDeviceTools(
            context = context,
            logger = NoopLogger,
            root = BoundedRootCommandExecutor(NoopLogger, rootAvailable = { true }),
            rootAvailable = { true },
            runIdProvider = { rawRunId },
            otpVault = standaloneVault,
            smsQueryRunner = {
                BoundedRootCommandExecutor.Result(
                    exitCode = 0,
                    stdout = "Row: 0 address=10690000, body=Verification code: 913572, date=$now",
                    stderr = "",
                    timedOut = false,
                    truncated = false,
                )
            },
        )
        val standaloneBrowser = AgentBrowserToolHandler(
            context = context,
            enabled = { true },
            executeBrowser = { _, args, _, _, _, _ ->
                typedText.set(args.optString("text"))
                BrowserToolResult(JSONObject().put("ok", true).toString())
            },
            runId = rawRunId,
            checkCancellation = {},
            otpVault = standaloneVault,
        )
        val placeholder2 = JSONObject(standaloneStructured.execute("read_sms_code", JSONObject())!!.content)
            .getJSONArray("items").getJSONObject(0).getString("code")
        standaloneBrowser.execute(JSONObject().put("action", "type").put("selector", "#otp").put("text", placeholder2), "call-2")
        assertEquals("913572", typedText.get())
    }

    @Test
    fun cliBrowserOpenWiresLocalPreviewResolverAndBrowserHandlerResolvesLegacyArtifactAndHandleIds() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val workspaceRoot = TerminalPrivateStorage.workspace(context.filesDir).apply { mkdirs() }
        val previewHtml = File(workspaceRoot, "demo/index.html").apply {
            parentFile!!.mkdirs()
            writeText("<html><body>Hello Nexo</body></html>")
        }
        val projectRoot = File(workspaceRoot, "projects/p1/r1/files").apply { mkdirs() }
        File(projectRoot, "index.html").writeText("<html><body>Project Copy</body></html>")
        File(workspaceRoot, "index.html").writeText("<html><body>Shared Copy</body></html>")

        // 1. nexo browser open /workspace/demo/index.html wires WorkspaceLocalPreviewResolver.
        val capturedArgs = AtomicReference<JSONObject?>(null)
        val capturedResolver = AtomicReference<BrowserLocalPreviewResolver?>(null)
        val cliHandler = BrowserCliBridgeHandler(
            context = context,
            previewAwareExecutor = { _, args, _, resolver ->
                capturedArgs.set(args)
                capturedResolver.set(resolver)
                JSONObject().put("ok", true).toString()
            },
        )
        val cliResponse = cliHandler.handle(
            CliBridgeRequest(
                namespace = "browser",
                action = "open",
                positional = listOf("/workspace/demo/index.html"),
            ),
        )
        assertTrue(cliResponse.ok)
        assertEquals("preview_file", capturedArgs.get()?.getString("action"))
        assertEquals("/workspace/demo/index.html", capturedArgs.get()?.getString("path"))
        val previewFile = capturedResolver.get()?.invoke("/workspace/demo/index.html")
        assertNotNull(previewFile)
        assertTrue(previewFile!!.mimeType.contains("html"))
        assertEquals("<html><body>Hello Nexo</body></html>", previewFile.bytes.decodeToString())

        // 2. WorkspaceLocalPreviewResolver supports /nexo-inputs/... and prioritizes active project workspace for relative paths.
        val viaInputs = WorkspaceLocalPreviewResolver.resolve(
            requestedPath = "/nexo-inputs/demo/index.html",
            androidWorkspaceRoot = workspaceRoot,
            linuxWorkspacePath = "/workspace",
            linuxHostWorkspacePath = projectRoot.absolutePath,
            projectHostPath = projectRoot.absolutePath,
        )
        assertEquals("<html><body>Hello Nexo</body></html>", viaInputs?.bytes?.decodeToString())

        val relativeProject = WorkspaceLocalPreviewResolver.resolve(
            requestedPath = "index.html",
            androidWorkspaceRoot = workspaceRoot,
            linuxWorkspacePath = "/workspace",
            linuxHostWorkspacePath = projectRoot.absolutePath,
            projectHostPath = projectRoot.absolutePath,
        )
        assertEquals("<html><body>Project Copy</body></html>", relativeProject?.bytes?.decodeToString())

        // 3. AgentBrowserToolHandler resolves both legacy artifact_id and canonical handle_id.
        val bus = NexoArtifactBus(userWorkspaceProvider = { workspaceRoot.absolutePath })
        val handle = ArtifactBusEndpointBridges.registerWorkspaceFile(
            bus = bus,
            hostPath = previewHtml.absolutePath,
            label = "index.html",
            metadata = mapOf("artifactId" to "artifact-legacy-99"),
            workspaceRoot = workspaceRoot.absolutePath,
        )
        val seenPaths = mutableListOf<String>()
        val handler = AgentBrowserToolHandler(
            context = context,
            enabled = { true },
            executeBrowser = { _, args, _, _, _, _ ->
                seenPaths += args.optString("path")
                BrowserToolResult(JSONObject().put("ok", true).toString())
            },
            runId = "run-art",
            checkCancellation = {},
            artifactBus = bus,
        )
        handler.execute(JSONObject().put("action", "upload_file").put("selector", "#f").put("artifact_id", "artifact-legacy-99"), "c1")
        handler.execute(JSONObject().put("action", "preview_file").put("handle_id", handle.id), "c2")
        assertEquals(listOf(previewHtml.absolutePath, previewHtml.absolutePath), seenPaths)
    }

    private object NoopLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
