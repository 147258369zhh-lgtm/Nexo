package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginThemeTokens
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Plugin2InspectPolicyTest {
    private val draft = Plugin2InspectTarget(
        "draft.local", File("."), "index.html", false, "index.html", "draft_readonly", null, true,
    )
    private val unused = object : Plugin2InspectionSources {
        override val store: Plugin2Store get() = error("Unexpected installed plugin access")
        override val storageEngine: MiniAppStorageEngine get() = error("Unexpected storage access")
        override val permissionStore: MiniAppPermissionStore get() = error("Unexpected permission lookup")
    }

    private fun inspect(method: String) = Plugin2InspectPolicy.handleReadOnlyBridgeRequest(
        draft, unused, PluginThemeTokens.defaultClassic(isDark = false), "https://draft.local",
        Plugin2PageRequest("req_1_1", 1L, method, JSONObject()),
    )

    @Test fun draftInspectionRejectsWritesWithoutOpeningInstalledStorage() {
        for (method in listOf("storage.set", "fs.write", "secrets.get", "db.execute", "tools.invoke")) {
            val reply = inspect(method)
            assertFalse(reply.getBoolean("ok"))
            assertEquals("PLUGIN2_INSPECT_READONLY", reply.getString("code"))
        }
        val migration = JSONObject(inspect("db.migrate").getString("payloadJson"))
        assertFalse(migration.getBoolean("migrated"))
        assertTrue(migration.getBoolean("inspectReadOnly"))
        assertTrue(JSONObject(inspect("app.info").getString("payloadJson")).getBoolean("inspectMode"))
    }
}
