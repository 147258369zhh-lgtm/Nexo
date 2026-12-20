package io.github.mangi.nexo.agent.browser

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class McpAuthorizationBrowserTest {
    private val url = "https://issuer.example/authorize?state=fixture%2Bstate&code_challenge=fixture"
    private val browser = "example.browser"
    private val session = "android.support.customtabs.extra.SESSION"
    private val intents = mutableListOf<Intent>()
    private var failFirst = false
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun startActivity(intent: Intent) {
            intents += intent
            if (failFirst && intents.size == 1) throw ActivityNotFoundException()
        }
    }

    private fun installTabHandler() {
        val pm = shadowOf(context.packageManager)
        val app = ApplicationInfo().apply { packageName = browser }
        pm.addResolveInfoForIntent(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/"))
            .addCategory(Intent.CATEGORY_BROWSABLE), ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = browser
                name = "example.browser.Tab"
                applicationInfo = app
                exported = true
            }
            isDefault = true
        })
        pm.addResolveInfoForIntent(Intent("android.support.customtabs.action.CustomTabsService").setPackage(browser),
            ResolveInfo().apply { serviceInfo = ServiceInfo().apply {
                packageName = browser
                name = "example.browser.TabService"
                applicationInfo = app
                exported = true
            } })
    }

    @Test fun authorizationGoesToBrowserOwnedTabWithOriginalUrl() {
        installTabHandler()
        AuthorizationCoordinator.openOAuth(context, url)
        val intent = intents.single()
        assertEquals(browser, intent.`package`)
        assertEquals(url, intent.dataString)
        assertTrue(intent.hasExtra(session))
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test fun missingTabActivityRetriesPlainHttpsView() {
        installTabHandler()
        failFirst = true
        AuthorizationCoordinator.openOAuth(context, url)
        assertEquals(2, intents.size)
        assertTrue(intents.first().hasExtra(session))
        val fallback = intents.last()
        assertNull(fallback.`package`)
        assertFalse(fallback.hasExtra(session))
        assertEquals(Intent.ACTION_VIEW, fallback.action)
        assertEquals(url, fallback.dataString)
    }

    @Test fun officialPageTriesDefaultAppLinkThenBrowser() {
        AuthorizationCoordinator.openOAuth(context, url, preferAppLink = true)
        val first = intents.single()
        assertTrue(first.flags and Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER != 0)
        assertTrue(first.flags and Intent.FLAG_ACTIVITY_REQUIRE_DEFAULT != 0)
        assertFalse(first.hasExtra(session))
        intents.clear()
        failFirst = true
        AuthorizationCoordinator.openOAuth(context, url, preferAppLink = true)
        assertEquals(2, intents.size)
        assertEquals(0, intents.last().flags and Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER)
        assertEquals(url, intents.last().dataString)
    }

    @Test fun nonHttpsOrCredentialBearingUrlNeverLaunches() {
        for (invalid in listOf("intent://issuer.example", "http://issuer.example", "https://name@issuer.example")) {
            assertThrows(IllegalArgumentException::class.java) { AuthorizationCoordinator.openOAuth(context, invalid) }
        }
        assertTrue(intents.isEmpty())
    }
}
