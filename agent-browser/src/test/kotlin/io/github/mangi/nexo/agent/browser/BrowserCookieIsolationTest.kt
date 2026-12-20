package io.github.mangi.nexo.agent.browser

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BrowserCookieIsolationTest {
    @After
    fun tearDown() {
        BrowserCookieIsolation.processNameOverrideForTests = null
    }

    @Test
    fun accountProfilesAreStableDistinctAndFailClosedWhenUnsupported() {
        val names = mutableListOf<String>()
        BrowserCookieIsolation.assignAccountProfile("account-a", { true }, { names.add(it) })
        BrowserCookieIsolation.assignAccountProfile("account-a", { true }, { names.add(it) })
        BrowserCookieIsolation.assignAccountProfile("account-b", { true }, { names.add(it) })
        assertEquals(names[0], names[1])
        assertFalse(names[0] == names[2])
        assertFalse(names[0].contains("account-a"))
        try {
            BrowserCookieIsolation.assignAccountProfile("account-c", { false }, { names.add(it) })
            fail("Unsupported WebView must reject account isolation")
        } catch (expected: IllegalStateException) {
            assertEquals(3, names.size)
        }
    }

    @Test
    fun pluginLoginSuffixAndProcessGuardEnforceProcessBoundary() {
        assertEquals("nexo_plugin_login", BrowserCookieIsolation.PLUGIN_LOGIN_DATA_SUFFIX)
        assertEquals(":plugin_login", BrowserCookieIsolation.PLUGIN_LOGIN_PROCESS_SUFFIX)

        assertFalse(BrowserCookieIsolation.isPluginLoginProcess("io.github.zhh_lgtm.nexo"))
        assertFalse(BrowserCookieIsolation.isPluginLoginProcess("io.github.zhh_lgtm.nexo:a2a"))
        assertTrue(BrowserCookieIsolation.isPluginLoginProcess("io.github.zhh_lgtm.nexo:plugin_login"))
        assertTrue(BrowserCookieIsolation.isPluginLoginProcess(":plugin_login"))

        BrowserCookieIsolation.processNameOverrideForTests = "io.github.zhh_lgtm.nexo"
        BrowserCookieIsolation.requireMainBrowserProcess()

        BrowserCookieIsolation.processNameOverrideForTests = "io.github.zhh_lgtm.nexo:plugin_login"
        try {
            BrowserCookieIsolation.requireMainBrowserProcess()
            fail("Main browser must refuse to run in :plugin_login process")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains(":plugin_login"))
        }
    }

    @Test
    fun forbiddenPluginLocalHostsAreBlockedWhileWorkspacePreviewAndLoopbackRemainAllowed() {
        assertTrue(BrowserCookieIsolation.isForbiddenMainBrowserHost("plugin.nexo.local"))
        assertTrue(BrowserCookieIsolation.isForbiddenMainBrowserHost("oauth.plugin.nexo.local"))
        assertTrue(BrowserCookieIsolation.isForbiddenMainBrowserHost("SUB.PLUGIN.NEXO.LOCAL."))
        assertTrue(BrowserCookieIsolation.isForbiddenMainBrowserUrl("https://myplugin.plugin.nexo.local/index.html"))

        assertFalse(BrowserCookieIsolation.isForbiddenMainBrowserHost("workspace.preview.nexo.local"))
        assertFalse(BrowserCookieIsolation.isForbiddenMainBrowserUrl("https://workspace.preview.nexo.local/token/index.html"))
        assertFalse(BrowserCookieIsolation.isForbiddenMainBrowserUrl("http://127.0.0.1:8080"))
        assertFalse(BrowserCookieIsolation.isForbiddenMainBrowserUrl("http://localhost:3000"))
        assertFalse(BrowserCookieIsolation.isForbiddenMainBrowserUrl("https://example.com"))
    }

    @Test
    fun cookieSummaryReturnsOnlyHostNamesAndCountAndNeverExposesValues() {
        val rawHeader = "session_id=SUPER_SECRET_SESSION_999; csrf_token=TOP_SECRET_CSRF_ABC; theme=dark; session_id=DUPLICATE"
        val summary = BrowserCookieIsolation.summarizeCookieHeader("https://app.example.com/dashboard", rawHeader)

        assertEquals("app.example.com", summary.host)
        assertEquals(listOf("session_id", "csrf_token", "theme"), summary.cookieNames)
        assertEquals(3, summary.count)

        val serialized = summary.toJson().toString()
        assertFalse(serialized.contains("SUPER_SECRET_SESSION_999"))
        assertFalse(serialized.contains("TOP_SECRET_CSRF_ABC"))
        assertFalse(serialized.contains("dark"))
        assertTrue(serialized.contains("session_id"))
    }

    @Test
    fun extractCookieSummaryNeverQueriesForbiddenPluginHost() {
        var queried = false
        val summary = BrowserCookieIsolation.extractCookieSummary(
            url = "https://secret.plugin.nexo.local/login",
            cookieLookup = { queried = true; "token=leaked" },
        )
        assertFalse(queried)
        assertEquals(0, summary.count)
        assertTrue(summary.cookieNames.isEmpty())
    }

    @Test
    fun normalizeBareAddressUsesHttpForLoopbackAndHttpsForExternalDomains() {
        assertEquals("http://localhost", BrowserCookieIsolation.normalizeBareAddress("localhost"))
        assertEquals("http://localhost:3000/app", BrowserCookieIsolation.normalizeBareAddress("localhost:3000/app"))
        assertEquals("http://127.0.0.1:8080", BrowserCookieIsolation.normalizeBareAddress("127.0.0.1:8080"))
        assertEquals("http://[::1]:5173", BrowserCookieIsolation.normalizeBareAddress("[::1]:5173"))
        assertEquals("https://github.com", BrowserCookieIsolation.normalizeBareAddress("github.com"))
        assertEquals("https://localhost:8443", BrowserCookieIsolation.normalizeBareAddress("https://localhost:8443"))
    }
}
