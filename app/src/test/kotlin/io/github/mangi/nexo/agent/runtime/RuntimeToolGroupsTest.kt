package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ModelConfig
import org.junit.Assert.*
import org.junit.Test

class RuntimeToolGroupsTest {
    @Test fun liveRevocationHidesWholeGroupAndCannotRaiseTheRequestCeiling() {
        val config = ModelConfig(baseUrl = "", apiKey = "", model = "fixture", systemPrompt = "",
            terminalTools = true, browserTools = true, deviceDirectTools = true, subagentTools = true)
        var permissions = AgentRuntimePolicy.Permissions(terminalTools = true, browserTools = true,
            deviceDirectTools = true, subagentTools = true, thinking = false, autoCompaction = false, virtualDisplay = false)
        val groups = listOf("read_file", "terminal", "deliver_file", "browser_use", "web_search", "get_flashlight", "subagent")
        fun allowed(name: String) = RuntimeToolGroups.allowed(name, config) { permissions }
        groups.forEach { assertTrue(it, allowed(it)) }
        permissions = permissions.copy(terminalTools = false, browserTools = false, deviceDirectTools = false, subagentTools = false)
        groups.forEach { assertFalse(it, allowed(it)) }
        assertTrue(allowed("plan_manage"))
        assertTrue(allowed("skills_read"))
        permissions = permissions.copy(terminalTools = true)
        assertTrue(allowed("deliver_file"))
        assertFalse(RuntimeToolGroups.allowed("deliver_file", config.copy(terminalTools = false)) { permissions })
    }
}
