package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MiniAppPolicyTest {
    @Test fun promptUsesTheOriginalOwnerAndAuditCancellationStopsThePrompt() = runBlocking {
        var owner = "initial"
        val order = mutableListOf<String>()
        val cancelled = CancellationException("stop")
        var stop = false
        val policy = MiniAppPolicy(
            currentController = { owner },
            effectiveMode = {
                owner = "second"
                AgentPermissionMode.SMART_APPROVAL
            },
            sensitivityOf = { DataSensitivity.NORMAL },
            runIdOf = { it },
            protectedPackages = { emptySet() },
            audit = { _, _, _, kind, _, runId, _, _ ->
                order += "audit:$kind:$runId"
                if (stop) throw cancelled
            },
            prompt = { _, controller, _, _, _, _, _, _ ->
                order += "prompt:$controller"
                false
            },
        )
        suspend fun invoke() = policy.checkAndEnforce(
            RuntimeEnvironment.getApplication(), "demo.app", "Demo", "network.fetch", null,
            JSONObject().put("url", "https://api.example.com/v1"), true, true,
        )
        val failure = runCatching { invoke() }.exceptionOrNull()
        assertEquals("PLUGIN2_APPROVAL_DENIED", (failure as? Plugin2InvocationDenied)?.code)
        assertEquals(listOf("audit:ask_user:initial", "prompt:initial"), order)
        stop = true
        assertSame(cancelled, runCatching { invoke() }.exceptionOrNull())
        assertEquals(listOf("audit:ask_user:initial", "prompt:initial", "audit:ask_user:second"), order)
    }
}
