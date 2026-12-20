package io.github.mangi.nexo.agent.permission

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException

class RuntimePermissionPolicyTest {
    @Test
    fun displayFallbackDoesNotRelaxExecutionAndCancellationPropagates() = runBlocking {
        var failure: Exception = IOException("unreadable")
        val policy = RuntimePermissionPolicy(
            modeFlowProvider = { emptyFlow() },
            modeProvider = { throw failure },
            setModeProvider = { error("unexpected write") },
            protectedPackagesFlowProvider = { emptyFlow() },
            protectedPackagesProvider = { throw failure },
            setProtectedPackagesProvider = { error("unexpected write") },
            permissionStateProvider = { throw failure },
            controllerProvider = { null },
        )
        assertEquals(AgentPermissionMode.SMART_APPROVAL, policy.mode())
        assertEquals(AgentPermissionMode.MANUAL_APPROVAL, policy.effectiveMode())
        assertNull(policy.loadProtectedPackages())
        failure = CancellationException("stopped")
        assertSame(failure, runCatching { policy.effectiveMode() }.exceptionOrNull())
        assertSame(failure, runCatching { policy.loadProtectedPackages() }.exceptionOrNull())
    }
}
