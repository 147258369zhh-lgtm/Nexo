package io.github.mangi.nexo.agent.capability

import io.github.zhh_lgtm.nexo.application.api.InMemoryCapabilityDirectory
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolExecutionPolicyTest {
    private val policy = ToolExecutionPolicy(ToolEffectResolver { false })

    @Test
    fun publishedReadCannotDowngradeLocalWriteOrPermitPlanOrPausedExecution() {
        val local = ToolDescriptor(
            "delete_file", "file", "delete", "delete", "file/delete",
            effectClass = EffectClass.DESTRUCTIVE,
            replayPolicy = ReplayPolicy.REQUIRE_USER,
            timeoutMs = 10_000,
            hostKind = HostKind.NATIVE_ANDROID,
        )
        val args = JSONObject().put("path", "/fixture")
        val resolved = policy.resolve(
            InMemoryCapabilityDirectory(listOf(local)), local.id, args, local.copy(effectClass = EffectClass.READ),
        )
        assertEquals(EffectClass.READ, resolved.published.effectClass)
        assertEquals(EffectClass.DESTRUCTIVE, resolved.effective.effectClass)
        assertFalse(resolved.provenReadOnly)
        assertFalse(policy.planModeAllows(RunMode.PLAN, local.id, resolved.local, args))
        assertFalse(policy.workflowPausedAllows(local.id, args, resolved.local, resolved.effective))
        assertFalse(policy.workflowTerminalAllows(local.id, args, resolved.local, resolved.effective))
    }

    @Test
    fun validationStripsNullOnlyFromCopyAndChecksTerminalAction() {
        val args = JSONObject().put("action", "read").put("job_id", JSONObject.NULL)
        val schema = JSONObject().put("type", "object")
        val denied = requireNotNull(policy.invalidArguments("terminal_job", args, schema))
        assertEquals("INVALID_TOOL_ARGUMENT", denied.code)
        assertTrue(denied.reason.contains("job_id"))
        assertTrue(args.has("job_id"))
        assertNull(policy.invalidArguments("terminal_job", args.put("job_id", "job"), schema))
    }
}
