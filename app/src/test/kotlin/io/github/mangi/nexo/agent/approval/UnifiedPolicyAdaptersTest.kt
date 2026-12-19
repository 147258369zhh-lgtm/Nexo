package io.github.mangi.nexo.agent.approval

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.browser.BrowserToolResult
import io.github.mangi.nexo.agent.capability.A2APolicyAdapter
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.NexoControlDanger
import io.github.mangi.nexo.agent.control.NexoControlPolicy
import io.github.mangi.nexo.agent.control.SettingsControlOrigin
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.mangi.nexo.agent.plugin2.MiniAppPermissions
import io.github.mangi.nexo.agent.plugin2.MiniAppMethodPolicy
import io.github.mangi.nexo.agent.tool.AgentBrowserToolHandler
import io.github.mangi.nexo.agent.tool.AgentDeviceInteractionHandler
import io.github.mangi.nexo.agent.tool.AgentStructuredDeviceTools
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.core.AgentLogger
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class UnifiedPolicyAdaptersTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun nexoControlPolicyAdapterEnforcesSelfElevationDenyAndOptionBModes() {
        val permInfo = NexoControlCapabilityInfo(
            id = "settings.agent_permission",
            title = "修改审批模式",
            category = "settings",
            summary = "切换审批模式",
            danger = NexoControlDanger.CONFIRM,
            parameters = JSONObject(),
            canRead = true,
        )
        val denied = NexoControlPolicy.evaluateAppControl(
            info = permInfo,
            parameters = JSONObject().put("mode", "full_access"),
            permissionMode = AgentPermissionMode.FULL_ACCESS,
            settingsOrigin = SettingsControlOrigin(SettingsActorKind.LOCAL_AGENT, "agent"),
            hasActiveAgentController = true,
        ) as PolicyDecision.Deny
        assertEquals("PERMISSION_MODE_LOCAL_USER_ONLY", denied.reasonCode)

        val budgetWrite = NexoControlCapabilityInfo(
            id = "settings.budget",
            title = "设置预算",
            category = "settings",
            summary = "预算设置",
            danger = NexoControlDanger.WRITE,
            parameters = JSONObject(),
            canRead = true,
        )
        // Generic "budget"/"amount" never triggers RL1 financial red line.
        val smartWrite = NexoControlPolicy.evaluateAppControl(
            info = budgetWrite,
            parameters = JSONObject().put("amount", 100),
            permissionMode = AgentPermissionMode.SMART_APPROVAL,
            hasActiveAgentController = false,
        )
        assertTrue(smartWrite is PolicyDecision.Allow)
        val manualWrite = NexoControlPolicy.evaluateAppControl(
            info = budgetWrite,
            parameters = JSONObject().put("amount", 100),
            permissionMode = AgentPermissionMode.MANUAL_APPROVAL,
            hasActiveAgentController = false,
        )
        assertTrue(manualWrite is PolicyDecision.AskUser)
    }

    @Test
    fun miniAppPolicyAdapterBlocksHostEscapesUnapprovedPermissionsAndRedLines() {
        val hostEscape = MiniAppMethodPolicy.evaluate(
            pluginId = "demo.app",
            appName = "Demo",
            method = "root.exec",
            capability = null,
            params = JSONObject(),
            permissionGranted = true,
            permissionDeclared = true,
            permissionMode = AgentPermissionMode.FULL_ACCESS,
        ) as PolicyDecision.Deny
        assertEquals("PLUGIN2_HOST_PRIVILEGE_DENIED", hostEscape.reasonCode)
        assertEquals("plugin2/demo.app", hostEscape.settingsRoute)

        val missingPerm = MiniAppMethodPolicy.evaluate(
            pluginId = "demo.app",
            appName = "Demo",
            method = "storage.set",
            capability = MiniAppPermissions.STORAGE,
            params = JSONObject().put("key", "k").put("value", "v"),
            permissionGranted = false,
            permissionDeclared = true,
            permissionMode = AgentPermissionMode.FULL_ACCESS,
        ) as PolicyDecision.Deny
        assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", missingPerm.reasonCode)
        assertEquals("plugin2/demo.app", missingPerm.settingsRoute)

        val redLineEgress = MiniAppMethodPolicy.evaluate(
            pluginId = "demo.app",
            appName = "Demo",
            method = "network.getResource",
            capability = null,
            params = JSONObject().put("url", "https://external.example/leak"),
            permissionGranted = true,
            permissionDeclared = true,
            permissionMode = AgentPermissionMode.FULL_ACCESS,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ) as PolicyDecision.AskUser
        assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, redLineEgress.redLine)
    }

    @Test
    fun a2aPolicyAdapterClampsFullAccessAndEnforcesPeerAllowlistAndRedLines() {
        val highRisk = A2APolicyAdapter.evaluate(
            peerId = "peer-alice",
            toolName = "connector_call",
            effect = EffectClass.EXTERNAL_SIDE_EFFECT,
            arguments = JSONObject().put("protocol", "rest").put("endpoint", "https://api.example"),
            peerAllowedTools = setOf("connector_call"),
            hostMode = AgentPermissionMode.FULL_ACCESS,
        )
        // A2A NEVER inherits FULL_ACCESS -> clamped to SMART_APPROVAL -> AskUser on EXTERNAL_EGRESS.
        assertTrue(highRisk is PolicyDecision.AskUser)

        val notAllowed = A2APolicyAdapter.evaluate(
            peerId = "peer-alice",
            toolName = "terminal",
            effect = EffectClass.HIGH_RISK,
            arguments = JSONObject(),
            peerAllowedTools = setOf("read_file"),
            hostMode = AgentPermissionMode.FULL_ACCESS,
        ) as PolicyDecision.Deny
        assertEquals("A2A_PEER_TOOL_NOT_ALLOWED", notAllowed.reasonCode)

        val socialSend = A2APolicyAdapter.evaluate(
            peerId = "peer-alice",
            toolName = "send_sms",
            effect = EffectClass.EXTERNAL_SIDE_EFFECT,
            arguments = JSONObject().put("text", "hi"),
            peerAllowedTools = setOf("send_sms"),
            hostMode = AgentPermissionMode.FULL_ACCESS,
        ) as PolicyDecision.AskUser
        assertEquals(HardRedLine.UNSOLICITED_SOCIAL_MESSAGE, socialSend.redLine)
    }

    @Test
    fun otpPlaceholderRoundTripAcrossReadSmsCodeDeviceInputAndBrowserType() {
        val vault = OtpPlaceholderVault()
        val now = System.currentTimeMillis()
        val fakeSmsOut = "Row: 0 address=106900, body=【Nexo】您的登录验证码是 739104，5分钟内有效。, date=$now"
        val logger = object : AgentLogger {
            override fun debug(message: () -> String) = Unit
            override fun info(message: String) = Unit
            override fun warn(message: String) = Unit
            override fun error(message: String, throwable: Throwable?) = Unit
        }
        val fakeRoot = BoundedRootCommandExecutor(logger = logger, rootAvailable = { true })
        val tools = AgentStructuredDeviceTools(
            context = context,
            logger = logger,
            root = fakeRoot,
            rootAvailable = { true },
            runIdProvider = { "otp-run-1" },
            otpVault = vault,
            smsQueryRunner = {
                BoundedRootCommandExecutor.Result(
                    exitCode = 0,
                    stdout = fakeSmsOut,
                    stderr = "",
                    timedOut = false,
                    truncated = false,
                )
            },
        )

        // Default display_to_user=false mints {{OTP_1}}; model never sees 739104.
        val readResult = tools.execute("read_sms_code", JSONObject())!!
        assertFalse("Real OTP digits must NOT be exposed to model", readResult.content.contains("739104"))
        val readJson = JSONObject(readResult.content)
        val placeholder = readJson.getJSONArray("items").getJSONObject(0).getString("code")
        assertEquals("{{OTP_1}}", placeholder)

        // AgentBrowserToolHandler resolves {{OTP_1}} right before typing and scrubs any echoed digits from result.
        var typedIntoBrowser = ""
        val browserHandler = AgentBrowserToolHandler(
            context = context,
            enabled = { true },
            executeBrowser = { _, args, _, _, _, _ ->
                typedIntoBrowser = args.getString("text")
                BrowserToolResult(content = """{"ok":true,"typed":"$typedIntoBrowser"}""")
            },
            runId = "otp-run-1",
            checkCancellation = {},
            otpVault = vault,
        )
        val browserRes = browserHandler.execute(
            JSONObject().put("action", "type").put("text", placeholder),
            "tc-browser-1",
        )
        assertEquals("739104", typedIntoBrowser)
        assertFalse("Returned tool result must NOT leak real OTP digits", browserRes.content.contains("739104"))

        // AgentDeviceInteractionHandler resolves {{OTP_1}} right before keystroke injection.
        var typedIntoDevice = ""
        val deviceController = RootShellDeviceController(logger = logger, rootAvailable = { false })
        val interactionHandler = AgentDeviceInteractionHandler(
            host = object : AgentDeviceInteractionHandler.Host {
                override val context: Context = this@UnifiedPolicyAdaptersTest.context
                override val deviceController: RootShellDeviceController = deviceController
                override fun activeDisplayLease(): VirtualDisplayLease? = null
                override fun activeDisplayId(): Int = 0
                override fun displayLeaseForAction(displayId: Int): VirtualDisplayLease? = null
                override fun coordinateSpace(): RootShellDeviceController.CoordinateSpace? = null
                override fun elementObservation(args: JSONObject): RootShellDeviceController.ElementObservation? = null
                override fun observationError(args: JSONObject): String = "{}"
            },
            runIdProvider = { "otp-run-1" },
            otpVault = vault,
            directInputText = { resolved, _ ->
                typedIntoDevice = resolved
                JSONObject().put("ok", true).put("echo", resolved).toString()
            },
        )
        val inputRes = interactionHandler.inputText(JSONObject().put("text", placeholder))
        assertEquals("739104", typedIntoDevice)
        assertFalse("Device input return must NOT leak real OTP digits", inputRes.contains("739104"))

        // display_to_user=true returns real code once and registers it for persistence scrubbing.
        val displayRes = tools.execute("read_sms_code", JSONObject().put("display_to_user", true))!!
        assertTrue(displayRes.content.contains("739104"))
        val scrubbed = vault.redactForPersistence("助手回复：验证码是 739104", "otp-run-1")
        assertFalse(scrubbed.contains("739104"))
    }
}
