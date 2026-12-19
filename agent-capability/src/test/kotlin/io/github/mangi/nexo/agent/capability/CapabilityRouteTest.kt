package io.github.mangi.nexo.agent.capability

import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CapabilityRouteTest {
    private val first = UnifiedCapabilityRegistration(
        "mcp:a", CapabilityBusKind.MCP_HTTP, "A", "mcp", CapabilityAuthMode.NONE,
        enabled = true, credentialConfigured = true, toolIds = listOf("shared", "mcp:b"),
    )

    @Test fun unqualifiedToolRequiresOneOwnerAndRegistrationTakesPrecedence() {
        val second = first.copy(registrationId = "mcp:b")
        val entries = listOf(first, second)
        assertNull(CapabilityRoute.resolve(entries, "shared"))
        assertEquals(second, CapabilityRoute.resolve(entries, "mcp:b"))
        assertNull(CapabilityRoute.resolve(listOf(first, first), "mcp:a"))
        assertEquals(first, CapabilityRoute.resolve(listOf(first), "shared"))
    }

    @Test fun callCannotRedirectViaServerAliasesAndPreservesNestedToolArgs() {
        val args = JSONObject().put("args", JSONObject().put("id", "tool-input"))
        val bound = requireNotNull(CapabilityRoute.arguments(first, "call", args))
        assertEquals("a", bound.getString("server_id"))
        assertEquals("tool-input", bound.getJSONObject("args").getString("id"))
        assertFalse(args.has("server_id"))
        for (alias in listOf("server_id", "server", "id")) {
            val bad = JSONObject().put("server_id", "a").put(alias, "b")
            assertNull(CapabilityRoute.arguments(first, "call", bad))
        }
        assertEquals("b", CapabilityRoute.arguments(first, "tool", JSONObject().put("id", "b"))?.getString("id"))
    }

    @Test fun accountAndSavedConnectionAreBoundBeforeEitherTransport() {
        for ((kind, key, prefix) in listOf(
            Triple(CapabilityBusKind.GENERIC_CONNECTOR, "connection_id", "connector"),
            Triple(CapabilityBusKind.CLOUD_DRIVE, "provider", "cloud_drive"),
            Triple(CapabilityBusKind.MAIL, "account_id", "mail"),
        )) {
            val target = first.copy(kind = kind, registrationId = "$prefix:a")
            assertEquals("a", CapabilityRoute.arguments(target, "read", JSONObject())?.getString(key))
            assertNull(CapabilityRoute.arguments(target, "read", JSONObject().put(key, "b")))
            assertNull(CapabilityRoute.arguments(target, "read", JSONObject().put(key, JSONObject.NULL)))
        }
    }
}
