package io.github.mangi.nexo.fork.tasks

import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAutomationToolsSchemaTest {
    @Test fun automationToolSchemaPlacesAllArgumentsInsideProperties() {
        val function = AgentAutomationTools.schema().getJSONObject("function")
        val properties = function.getJSONObject("parameters").getJSONObject("properties")
        for (field in listOf("action", "id", "title", "prompt", "workflow", "trigger", "schedule", "confirmed")) assertTrue(field, properties.has(field))
    }
}
