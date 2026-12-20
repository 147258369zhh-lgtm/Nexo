package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.device.LauncherAppInfo
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LauncherSearchTest {
    @Test fun blankQueryDoesNotAccessInstalledApps() {
        val raw = searchLauncherApps(JSONObject().put("query", "  ")) { _, _ -> error("unexpected search") }
        assertEquals("INVALID_ARGUMENT", JSONObject(raw).getString("code"))
    }

    @Test fun trimsQueryAndBoundsCandidateCountWithoutChangingOrder() {
        val args = JSONObject().put("query", " demo ").put("limit", 100).put("include_system", true)
        val raw = searchLauncherApps(args) { query, system ->
            assertEquals("demo", query)
            assertTrue(system)
            List(25) { LauncherAppInfo("test.$it", "app-$it", it == 0) }
        }
        val apps = JSONObject(raw).getJSONArray("apps")
        assertEquals(20, apps.length())
        assertTrue(apps.getJSONObject(0).getBoolean("is_system_app"))
        assertEquals("test.19", apps.getJSONObject(19).getString("package_name"))
        assertEquals("app-0", apps.getJSONObject(0).getString("app_name"))
    }
}
