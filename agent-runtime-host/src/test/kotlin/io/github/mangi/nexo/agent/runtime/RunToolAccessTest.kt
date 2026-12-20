package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol.ToolCall
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunToolAccessTest {
    private val owner = testRunController()
    private val child = testRunController(owner)
    private var mode = AgentPermissionMode.FULL_ACCESS
    private val unrestricted = AgentToolPolicy.UNRESTRICTED
    private val policy = RunPolicySnapshot("run", 0, 0, mode, unrestricted)
    private var expires = Long.MAX_VALUE
    private var browser = true
    private val call = ToolCall("1", "web_search", "{}")

    private fun access(simple: Boolean = false) = RunToolAccess(
        AgentRuntimeWire.RunRequest(
            "run", "", ModelConfig(baseUrl = "", apiKey = "", model = "test", systemPrompt = ""), emptyList(),
        ),
        owner, policy, unrestricted, unrestricted, simple,
        currentPermissions = {
            AgentRuntimePolicy.Permissions(
                terminalTools = false, browserTools = browser, thinking = false,
                autoCompaction = false, subagentTools = false, virtualDisplay = false,
            )
        },
        grantExpiresAt = { expires }, loadBoundary = { unrestricted }, effectiveMode = { mode },
        visibleToRun = { true }, activeController = RuntimeInvocationScope::controller,
    )

    private suspend fun denied(access: RunToolAccess) =
        access.beforeDispatch(call)?.let { JSONObject(it.content).getString("code") }

    @Test fun rechecksGrantGroupPolicyAndModeInOriginalOrder() = runBlocking {
        val access = access()
        access.authorized(call, owner)
        assertNull(denied(access))
        mode = AgentPermissionMode.MANUAL_APPROVAL
        assertEquals("APPROVAL_POLICY_CHANGED", denied(access))
        policy.restrictTools(AgentToolPolicy(disallowedTools = listOf("web_search")))
        assertEquals("TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", denied(access))
        browser = false
        assertEquals("TOOL_NOT_OFFERED", denied(access))
        expires = 0L
        assertEquals("GRANT_EXPIRED", denied(access))
        child.steer("update")
        RuntimeInvocationScope.withControllerSuspend(child) {
            assertEquals("USER_UPDATED_TASK", denied(access))
        }
        assertEquals("GRANT_EXPIRED", denied(access))
    }

    @Test fun filtersModelCatalogOnEachPublicationAndExcludesAllToolsInSimpleMode() {
        val access = access()
        val schemas = JSONArray("""[{"function":{"name":"web_search"}}]""")
        assertEquals(1, access.filterSchemas(schemas).length())
        assertEquals(0, this.access(simple = true).filterSchemas(schemas).length())
        browser = false
        assertEquals(0, access.filterSchemas(schemas).length())
    }
}
