package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MiniAppBusDispatchTest {
    private val registration = UnifiedCapabilityRegistration(
        "connector:id", CapabilityBusKind.GENERIC_CONNECTOR, "test", "fixture", CapabilityAuthMode.NONE,
        enabled = true, credentialConfigured = true,
    )

    @Test fun bindingsPreserveExplicitSelectionAndDoNotMutateCallerArguments() = runBlocking {
        val dispatch = MiniAppBusDispatch(
            mcp = { _, _, _ -> error("MCP") },
            connector = { it },
            executeBound = { _, _, args -> args.toString() },
        )
        val args = JSONObject()
        val mail = registration.copy(kind = CapabilityBusKind.MAIL, metadata = mapOf("preset_id" to "selected"))
        assertEquals("selected", dispatch.execute(mail, "read", args).getString("account_id"))
        assertFalse(args.has("account_id"))
        val drive = registration.copy(kind = CapabilityBusKind.CLOUD_DRIVE, metadata = mapOf("provider" to "other"))
        args.put("provider", "explicit")
        assertEquals("explicit", dispatch.execute(drive, "list", args).getString("provider"))
        val call = dispatch.execute(registration, "lookup", args)
        assertEquals("id", call.getString("connection_id"))
        assertEquals("lookup", call.getString("capability"))
        assertSame(args, call.getJSONObject("arguments"))
    }

    @Test fun unsupportedKindsDoNotReachAnyHostAndMcpPrefersExplicitBinding() = runBlocking {
        val dispatch = MiniAppBusDispatch(
            mcp = { server, _, _ -> JSONObject().put("server", server) },
            connector = { error("unexpected connector") },
            executeBound = { _, _, _ -> "plain text" },
        )
        val args = JSONObject()
        val mcp = registration.copy(kind = CapabilityBusKind.MCP_HTTP, metadata = mapOf("server_id" to "explicit"))
        assertEquals("explicit", dispatch.execute(mcp, "list", args).getString("server"))
        val api = registration.copy(kind = CapabilityBusKind.OPENAPI)
        assertEquals("plain text", dispatch.execute(api, "get", args).getString("text"))
        val error = runCatching {
            dispatch.execute(registration.copy(kind = CapabilityBusKind.PLUGIN2), "get", args)
        }.exceptionOrNull()
        assertEquals("PLUGIN2_BUS_KIND_UNSUPPORTED", (error as? Plugin2InvocationDenied)?.code)
    }
}
