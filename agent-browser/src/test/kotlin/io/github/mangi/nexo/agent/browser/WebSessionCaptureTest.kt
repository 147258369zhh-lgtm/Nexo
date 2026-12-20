package io.github.mangi.nexo.agent.browser

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WebSessionCaptureTest {
    @Test fun pluginOriginsAreRejectedEvenWhenExplicitlySelectedAsTheTarget() {
        listOf("plugin.nexo.local", "oauth.plugin.nexo.local", "a.PLUGIN.nexo.local.").forEach { host ->
            assertFalse(CookieLoginBrowser.isAllowedUrl("https://$host/login"))
            assertFalse(WebSessionCapture.isTargetCaptureUrl("https://$host/login", host))
        }
        assertFalse(CookieLoginBrowser.isAllowedUrl("file:///login"))
        assertFalse(CookieLoginBrowser.isAllowedUrl("http://"))
        assertTrue(WebSessionCapture.isTargetCaptureUrl("https://EXAMPLE.com/login", "example.com"))
        assertFalse(WebSessionCapture.isTargetCaptureUrl("https://example.com@identity.test/", "example.com"))
    }

    @Test fun storageResultDecodesTheJavascriptStringWithoutKeepingBlankOrMalformedValues() {
        val json = JSONObject().put("authorization", "Bearer fixture").put("jwt", " ").toString()
        val expected = mapOf("authorization" to "Bearer fixture")
        assertEquals(expected, WebSessionCapture.parseJsTokensResult(JSONObject.quote(json)))
        assertEquals(expected, WebSessionCapture.parseJsTokensResult(json))
        assertTrue(WebSessionCapture.parseJsTokensResult("null").isEmpty())
        assertTrue(WebSessionCapture.parseJsTokensResult("{broken").isEmpty())
    }
}
