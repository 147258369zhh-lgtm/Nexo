package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.model.AgentToolProtocol.ToolCall
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunToolReplayTest {
    private val call = ToolCall("c", "save", """{"id":1}""")
    private var input: RecoveredRunInputStore.Prepared? = null
    private val owner = RunLifecycle()

    private fun replay(mode: RunMode, effect: EffectClass?) = RunToolReplay(
        mode, false, { input }, { _, _ -> effect }, { EffectClass.READ },
        A2AToolCallIdentity::canonicalArgumentsDigest,
    )

    private fun denial(replay: RunToolReplay, request: ToolCall = call) =
        replay.denial(request, JSONObject(request.argumentsJson), owner)?.let { JSONObject(it.content).getString("code") }

    private fun recovered(uncertain: Set<String>) = RecoveredRunInputStore.Prepared(
        "request", "run", "origin", emptyList(), "provider", "model", uncertain, true,
    )

    @Test fun uncertainResumeRequiresAnExplicitReadDescriptorEvenIfFallbackReturnsRead() {
        val policy = replay(RunMode.CHAT, null)
        assertNull(denial(policy))
        input = recovered(setOf("some-tool"))
        assertEquals("RECOVERY_EFFECT_VERIFICATION_REQUIRED", denial(policy))
        assertNull(denial(policy, call.copy(name = "request_user_input")))
        assertNull(denial(replay(RunMode.CHAT, EffectClass.READ)))
        input = recovered(emptySet())
        assertNull(denial(policy))
    }

    @Test fun settledIdentityIncludesEffectAndCanonicalArgumentsAndOnlyRecordsInboundCalls() {
        val policy = replay(RunMode.CHAT, EffectClass.REVERSIBLE_WRITE)
        policy.recordSettled(call, owner)
        assertNull(denial(policy))
        owner.bindRecoverySurface(RunSource.A2A_INBOUND)
        policy.recordSettled(call, owner)
        assertEquals("A2A_ALREADY_SETTLED", denial(policy, call.copy(argumentsJson = """{ "id": 1 }""")))
        assertNull(denial(policy, call.copy(argumentsJson = """{"id":2}""")))
        assertNull(denial(replay(RunMode.CHAT, EffectClass.READ)))
    }
}
