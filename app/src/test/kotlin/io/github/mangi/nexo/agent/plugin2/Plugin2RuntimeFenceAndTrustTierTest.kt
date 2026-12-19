package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2RuntimeFenceAndTrustTierTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun personalTrustedFastPathAllowsNetworkButStillHitsFourHardRedLines() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        SettingsDataStore.init(app)
        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("trusted_data"))
        val perms = MiniAppPermissionStore(app)
        var fetchedUrl = ""
        val broker = MiniAppCapabilityBroker(
            appContext = app,
            store = store,
            storage = storage,
            permissions = perms,
            fetchNetwork = { _, url, _, _, _ ->
                fetchedUrl = url
                JSONObject().put("ok", true).put("status", 200).put("body", "ok")
            },
        )

        val dir = temp.newFolder("personal_plugin")
        File(dir, "main.js").writeText("const handlers = {};")
        File(dir, "plugin.json").writeText(
            """
            {
              "manifestVersion": 1,
              "id": "dev.personal_fast",
              "name": "Personal Fast",
              "version": "1.0.0",
              "runtime": { "type": "quickjs", "entry": "main.js" },
              "contributes": {
                "commands": [{ "id": "go", "name": "go", "title": "Go", "handler": "main" }]
              }
            }
            """.trimIndent(),
        )
        val rec = store.recordPrivilegedApproval(store.installFromDirectory(dir, sourceKind = "dev"), true)
        assertEquals(PluginTrustTier.PERSONAL_TRUSTED, rec.trustTier)

        AgentPermissionPolicy.setMode(AgentPermissionMode.FULL_ACCESS)
        try {
            // Personal trusted plugin without explicit whitelist uses fast-path in FULL_ACCESS on normal data
            val out = broker.dispatch(rec.id, "network.fetch", JSONObject().put("url", "https://api.personal.example/ping"))
            assertTrue(out.getBoolean("ok"))
            assertEquals("https://api.personal.example/ping", fetchedUrl)
        } finally {
            AgentPermissionPolicy.setMode(AgentPermissionMode.SMART_APPROVAL)
        }

        // Option B Hard Red Line #4 (private read-only data external egress) STILL interrupts even in FULL_ACCESS
        val rl4Decision = MiniAppMethodPolicy.evaluate(
            pluginId = rec.id,
            appName = rec.manifest.name.resolve(),
            method = "network.fetch",
            capability = null,
            params = JSONObject().put("url", "https://api.personal.example/exfil"),
            permissionGranted = true,
            permissionDeclared = true,
            permissionMode = AgentPermissionMode.FULL_ACCESS,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
            trustTier = rec.trustTier,
        )
        assertTrue(rl4Decision is PolicyDecision.AskUser)
        assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, (rl4Decision as PolicyDecision.AskUser).redLine)
    }

    @Test fun stalePromptCannotAuthorizeTheNextPageOrDispatchANetworkRequest() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        SettingsDataStore.init(app)
        val store = Plugin2Store(app)
        val permissions = MiniAppPermissionStore(app)
        var requests = 0
        val broker = MiniAppCapabilityBroker(app, store, MiniAppStorageEngine(temp.newFolder()), permissions,
            fetchNetwork = { _, _, _, _, _ -> requests++; JSONObject().put("ok", true) })
        val dir = temp.newFolder()
        File(dir, "index.html").writeText("<!doctype html><title>Session</title>")
        File(dir, "plugin.json").writeText(
            """{"manifestVersion":1,"id":"third.session","name":"Session","version":"1.0.0",
                "network":{"allowedDomains":["api.allowed.example"]},
                "miniApp":{"entry":"index.html","permissions":["network.fetch"]},"contributes":{}}""",
        )
        val record = store.recordPrivilegedApproval(store.installFromDirectory(dir, sourceKind = "zip"), true)
        val capability = MiniAppPermissions.NETWORK_FETCH
        permissions.setGrant(record.id, capability, true)
        suspend fun fetch() = broker.dispatch(record.id, "network.fetch",
            JSONObject().put("url", "https://api.allowed.example/data"))
        var prompts = 0
        MiniAppPolicyAdapter.approvalPromptForTests = { _, _, _, _ ->
            when (++prompts) {
                1 -> broker.clearPluginSessionState(record.id)
                2 -> {
                    permissions.setGrant(record.id, capability, false)
                    permissions.setGrant(record.id, capability, true)
                }
                3 -> broker.clearPluginSessionState("other.plugin")
                else -> error("expected current approval to be reused")
            }
            true
        }
        try {
            for (code in listOf("PLUGIN2_SESSION_CHANGED", "PLUGIN2_GRANT_CHANGED")) {
                val denial = runCatching { fetch() }.exceptionOrNull()
                assertEquals(code, (denial as? Plugin2InvocationDenied)?.code)
                assertEquals(0, requests)
            }
            assertTrue(fetch().getBoolean("ok"))
            assertTrue(fetch().getBoolean("ok"))
            assertEquals(2, requests)
            assertEquals(3, prompts)
        } finally {
            MiniAppPolicyAdapter.approvalPromptForTests = null
        }
    }

    @Test
    fun thirdPartyImportedEnforcesDeclaredDomainsRevocationCookieIsolationAndNonPromotion() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        SettingsDataStore.init(app)
        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("tp_data"))
        val perms = MiniAppPermissionStore(app)
        val broker = MiniAppCapabilityBroker(
            appContext = app,
            store = store,
            storage = storage,
            permissions = perms,
            fetchNetwork = { _, url, _, _, _ -> JSONObject().put("ok", true).put("url", url) },
        )

        val dir = temp.newFolder("third_party_plugin")
        File(dir, "index.html").writeText("<!doctype html><h1>Third Party</h1>")
        File(dir, "plugin.json").writeText(
            """
            {
              "manifestVersion": 1,
              "id": "third.fenced",
              "name": "Third Party Fenced",
              "version": "1.0.0",
              "network": { "allowedDomains": ["api.allowed.example", "*.sub.allowed.example"] },
              "miniApp": {
                "entry": "index.html",
                "permissions": ["storage", "network.fetch"]
              },
              "contributes": {}
            }
            """.trimIndent(),
        )
        val unapproved = store.installFromDirectory(dir, sourceKind = "zip")
        assertEquals(PluginTrustTier.THIRD_PARTY_IMPORTED, unapproved.trustTier)
        assertFalse(unapproved.approved)
        val rec = store.recordPrivilegedApproval(unapproved, true)

        // Cookie jar isolation spec enforces :plugin_login suffix and disables 3P cookies
        val cookieSpec = Plugin2RuntimeFenceEnforcer.describeCookieIsolation(rec)
        assertEquals("nexo_plugin_login", cookieSpec.processSuffix)
        assertFalse(cookieSpec.acceptThirdPartyCookies)
        assertTrue(cookieSpec.isolatedJarRequired)
        assertTrue(cookieSpec.isolatedOrigin.endsWith(".miniapp.nexo.local"))

        var approvalPrompts = 0
        MiniAppPolicyAdapter.approvalPromptForTests = { _, _, _, _ ->
            approvalPrompts++
            true
        }
        try {
            // network.fetch requires explicit consent initially -> denied immediately without prompting
            val initialErr = runCatching {
                broker.dispatch(rec.id, "network.fetch", JSONObject().put("url", "https://api.allowed.example/data"))
            }.exceptionOrNull()
            assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", (initialErr as? Plugin2InvocationDenied)?.code)
            assertEquals(0, approvalPrompts)

            // Grant network.fetch -> declared exact and wildcard domains prompt in SMART_APPROVAL and succeed when approved
            perms.setGrant(rec.id, MiniAppPermissions.NETWORK_FETCH, true)
            assertTrue(
                broker.dispatch(rec.id, "network.fetch", JSONObject().put("url", "https://api.allowed.example/data"))
                    .getBoolean("ok"),
            )
            assertTrue(
                broker.dispatch(rec.id, "network.fetch", JSONObject().put("url", "https://cdn.sub.allowed.example/x"))
                    .getBoolean("ok"),
            )
            assertEquals(2, approvalPrompts)

            // Undeclared domain & SSRF loopback/RFC1918 blocked immediately with PLUGIN2_DOMAIN_NOT_DECLARED (no prompt)
            for (blockedUrl in listOf(
                "https://evil.example/steal",
                "https://127.0.0.1/admin",
                "https://192.168.1.1/router",
                "https://10.0.0.5/internal",
            )) {
                val err = runCatching {
                    broker.dispatch(rec.id, "network.fetch", JSONObject().put("url", blockedUrl))
                }.exceptionOrNull()
                assertEquals(blockedUrl, "PLUGIN2_DOMAIN_NOT_DECLARED", (err as? Plugin2InvocationDenied)?.code)
            }
            assertEquals(2, approvalPrompts)

            // Revoking capability toggle immediately blocks declared domain (no prompt)
            perms.setGrant(rec.id, MiniAppPermissions.NETWORK_FETCH, false)
            val revokedErr = runCatching {
                broker.dispatch(rec.id, "network.fetch", JSONObject().put("url", "https://api.allowed.example/data"))
            }.exceptionOrNull()
            assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", (revokedErr as? Plugin2InvocationDenied)?.code)
            assertEquals(2, approvalPrompts)
        } finally {
            MiniAppPolicyAdapter.approvalPromptForTests = null
        }

        // Third-party imported plugin cannot self-promote to PERSONAL_TRUSTED via dev sourceKind
        val promoteErr = runCatching {
            store.installFromDirectory(dir, sourceKind = "dev")
        }.exceptionOrNull()
        assertEquals("PLUGIN2_TRUST_TIER_PROMOTION_DENIED", (promoteErr as? Plugin2InvocationDenied)?.code)
    }
}
