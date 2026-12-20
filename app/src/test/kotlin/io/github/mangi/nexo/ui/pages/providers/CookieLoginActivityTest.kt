package io.github.mangi.nexo.ui.pages.providers

import android.app.Activity
import io.github.mangi.nexo.agent.browser.CookieLoginBrowser
import android.content.ComponentName
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CookieLoginActivityTest {
    @Test
    fun connectorIntentRetainsAllCaptureParameters() {
        val context = RuntimeEnvironment.getApplication()
        val intent = CookieLoginActivity.createIntent(context, "https://example.com", "Example", "example.com", "entry", true)
        assertEquals(ComponentName(context, CookieLoginActivity::class.java), intent.component)
        assertEquals("https://example.com", intent.getStringExtra(CookieLoginActivity.EXTRA_INITIAL_URL))
        assertEquals("Example", intent.getStringExtra(CookieLoginActivity.EXTRA_LABEL))
        assertEquals("example.com", intent.getStringExtra(CookieLoginActivity.EXTRA_TARGET_HOST))
        assertEquals("entry", intent.getStringExtra(CookieLoginActivity.EXTRA_VAULT_ENTRY_ID))
        assertTrue(intent.getBooleanExtra(CookieLoginActivity.EXTRA_USE_DESKTOP_UA, false))
        assertFalse(intent.hasExtra(CookieLoginActivity.EXTRA_SESSION_ID))
    }

    @Test
    fun magpieLaunchUsesSessionPollingAndNeverEntersCredentialCapture() {
        val context = RuntimeEnvironment.getApplication()
        val intent = CookieLoginActivity.magpieIntent(context, "session", "https://example.com", "登录", true)
        assertEquals(ComponentName(context, CookieLoginActivity::class.java), intent.component)
        assertFalse(intent.hasExtra(CookieLoginActivity.EXTRA_INITIAL_URL))
        assertEquals("session", intent.getStringExtra(CookieLoginActivity.EXTRA_SESSION_ID))
        assertEquals("https://example.com", intent.getStringExtra(CookieLoginActivity.EXTRA_URL))
        assertTrue(intent.getBooleanExtra(CookieLoginActivity.EXTRA_CLEAR_COOKIES, false))
        assertTrue(intent.getBooleanExtra(CookieLoginActivity.EXTRA_USE_DESKTOP_UA, false))
    }

    @Test
    fun captureRequiresTheExactTargetHost() {
        assertTrue(CookieLoginBrowser.isTargetCaptureUrl("https://example.com/path", "example.com"))
        assertFalse(CookieLoginBrowser.isTargetCaptureUrl("https://identity.example.net/", "example.com"))
        assertFalse(CookieLoginBrowser.isTargetCaptureUrl("https://example.com.evil.test/", "example.com"))
        assertFalse(CookieLoginBrowser.isTargetCaptureUrl("https://sub.example.com/", "example.com"))
        assertFalse(CookieLoginBrowser.isTargetCaptureUrl("javascript:alert(1)", "example.com"))
    }

    @Test
    fun errorResultRemainsCompatibleWithBothFlows() {
        assertEquals(Activity.RESULT_FIRST_USER, CookieLoginActivity.RESULT_ERROR)
        assertEquals(CookieLoginActivity.EXTRA_RESULT_ERROR, CookieLoginActivity.RESULT_ERROR_MESSAGE)
    }
}
