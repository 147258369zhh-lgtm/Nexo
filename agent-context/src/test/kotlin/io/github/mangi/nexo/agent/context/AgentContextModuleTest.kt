package io.github.mangi.nexo.agent.context

import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentContextModuleTest {
    @Test
    fun personalContextQueryServiceListsDeclaredSources() {
        val service = PersonalContextQueryService(DmpQueryTransport { DmpQueryResult.Failure("UNUSED") })
        val result = service.execute(JSONObject().put("action", "sources"))
        assertTrue(result.optBoolean("ok"))
        assertTrue(result.getJSONArray("sources").length() > 0)
    }
}
