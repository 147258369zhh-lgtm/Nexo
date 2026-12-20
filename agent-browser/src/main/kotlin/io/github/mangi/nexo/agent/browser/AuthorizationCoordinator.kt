package io.github.mangi.nexo.agent.browser

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.WebViewCompat

/** Entry points for authorization surfaces. Each flow retains its own callback and credential policy. */
object AuthorizationCoordinator {
    fun openOAuth(context: Context, url: String, preferAppLink: Boolean = false) {
        AuthorizationBrowser.open(context, url, preferAppLink)
    }

    /** Assign before accessing storage or loading a URL, then use the returned profile's cookie manager. */
    fun assignCookieAccount(webView: WebView, accountId: String): CookieManager {
        return assignCookieAccount(
            accountId = accountId,
            requireMainProcess = BrowserCookieIsolation::requireMainBrowserProcess,
            assignProfile = { BrowserCookieIsolation.assignAccountProfile(webView, it) },
            cookieManager = { WebViewCompat.getProfile(webView).cookieManager },
        )
    }

    internal fun <T> assignCookieAccount(
        accountId: String,
        requireMainProcess: () -> Unit,
        assignProfile: (String) -> Unit,
        cookieManager: () -> T,
    ): T {
        requireMainProcess()
        assignProfile(accountId)
        return cookieManager()
    }

    fun requirePluginLoginProcess(processName: String?) {
        check(BrowserCookieIsolation.isPluginLoginProcess(processName)) {
            "Plugin login requires the isolated :plugin_login process"
        }
    }
}
