package io.github.mangi.nexo.agent.browser

import android.app.Application
import android.content.Context
import android.net.Uri
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BrowserAddressTargetTest {
    @Test
    fun blankInputDoesNothing() {
        assertNull(resolveBrowserAddress(" \n\t "))
    }

    @Test
    fun explicitUrlsKeepTheirSchemeAndParameters() {
        for (url in listOf(
            "https://example.com/search?q=a+b#result",
            "http://localhost:8080",
            "https://localhost:8443/secure",
            "http://www.baidu.com/link?url=abc",
            "file:///sdcard/page.html",
        )) {
            assertEquals(url, resolveBrowserAddress(" $url "))
        }
    }

    @Test
    fun loopbackAndLanIpv4AddressesResolveToHttp() {
        for (address in listOf(
            "127.0.0.1",
            "127.0.0.1:8080",
            "127.0.0.1:8080/test",
            "localhost",
            "localhost:3000",
            "localhost:3000/api?v=1",
            "[::1]",
            "[::1]:5173",
            "[::1]:5173/app",
            "192.168.1.1",
            "192.168.1.100:8080/status",
            "10.0.0.2",
            "172.16.0.5:3000",
        )) {
            assertEquals("http://$address", resolveBrowserAddress(address))
        }
    }

    @Test
    fun externalDomainsResolveToHttps() {
        for (address in listOf("github.com", "example.com/中文?q=a+b#section", "localhost.example.com")) {
            assertEquals("https://$address", resolveBrowserAddress(address))
        }
    }

    @Test
    fun localeAwareDefaultsChooseBaiduForChineseAndBingCnOtherwise() {
        assertEquals(BrowserSearchEngine.BAIDU, BrowserSearchEngine.defaultForLocale(Locale.SIMPLIFIED_CHINESE))
        assertEquals(BrowserSearchEngine.BAIDU, BrowserSearchEngine.defaultForLocale(Locale.TRADITIONAL_CHINESE))
        assertEquals(BrowserSearchEngine.BING_CN, BrowserSearchEngine.defaultForLocale(Locale.US))
        assertEquals(BrowserSearchEngine.BING_CN, BrowserSearchEngine.defaultForLocale(Locale.JAPAN))
    }

    @Test
    fun searchTermsUseSelectedSearchEngineAndPreserveQueryEncoding() {
        val cases = listOf(
            Triple(BrowserSearchEngine.BAIDU, "www.baidu.com", "/s" to "wd"),
            Triple(BrowserSearchEngine.BING_CN, "cn.bing.com", "/search" to "q"),
            Triple(BrowserSearchEngine.GOOGLE, "www.google.com", "/search" to "q"),
            Triple(BrowserSearchEngine.SOGOU, "www.sogou.com", "/web" to "query"),
            Triple(BrowserSearchEngine.DUCKDUCKGO, "duckduckgo.com", "/" to "q"),
        )
        for ((engine, expectedHost, pathAndParam) in cases) {
            val (expectedPath, expectedParam) = pathAndParam
            for (query in listOf("百度", "天气", "Kotlin 协程", "C++ & Compose #1", "site:github.com Nexo")) {
                val target = Uri.parse(resolveBrowserAddress(" $query ", engine))
                assertEquals("https", target.scheme)
                assertEquals(expectedHost, target.host)
                assertEquals(expectedPath, target.path)
                assertEquals(setOf(expectedParam), target.queryParameterNames)
                assertEquals(query, target.getQueryParameter(expectedParam))
            }
        }
    }

    @Test
    fun searchEnginePreferencePersistsAndFallsBackToLocaleDefault() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(BrowserSearchEnginePrefs.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        assertEquals(BrowserSearchEngine.BAIDU, BrowserSearchEnginePrefs.load(context, Locale.SIMPLIFIED_CHINESE))
        assertEquals(BrowserSearchEngine.BING_CN, BrowserSearchEnginePrefs.load(context, Locale.US))

        BrowserSearchEnginePrefs.save(context, BrowserSearchEngine.SOGOU)
        assertEquals(BrowserSearchEngine.SOGOU, BrowserSearchEnginePrefs.load(context, Locale.US))

        BrowserSearchEnginePrefs.save(context, BrowserSearchEngine.GOOGLE)
        assertEquals(BrowserSearchEngine.GOOGLE, BrowserSearchEnginePrefs.load(context, Locale.SIMPLIFIED_CHINESE))
    }
}
