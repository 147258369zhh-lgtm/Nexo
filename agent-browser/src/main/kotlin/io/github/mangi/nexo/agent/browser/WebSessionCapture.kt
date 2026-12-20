package io.github.mangi.nexo.agent.browser

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebView
import org.json.JSONObject

/** Only a user-confirmed connector login may read the selected host. */
internal object WebSessionCapture {
    fun isTargetCaptureUrl(url: String, targetHost: String): Boolean =
        targetHost.isNotBlank() && CookieLoginBrowser.isAllowedUrl(url) &&
            Uri.parse(url).host.equals(targetHost, ignoreCase = true)

    fun read(
        view: WebView,
        cookies: CookieManager,
        initialUrl: String,
        targetHost: String,
        active: () -> Boolean,
        onFailure: (String) -> Unit,
        onReady: (String, Array<String?>, Map<String, String>) -> Unit,
    ) {
        val currentUrl = view.url.orEmpty()
        if (!isTargetCaptureUrl(currentUrl, targetHost)) {
            onFailure("请返回目标网站后再保存凭证")
            return
        }
        val headers = try {
            cookies.flush()
            arrayOf(
                initialUrl.takeIf { isTargetCaptureUrl(it, targetHost) }?.let(cookies::getCookie),
                cookies.getCookie("https://$targetHost/"),
                cookies.getCookie(currentUrl),
            )
        } catch (_: RuntimeException) {
            onFailure("未能读取网站会话，请重试")
            return
        }
        val script = EXTRACT_STORAGE_TOKENS_JS.replace("EXPECTED_HOST", JSONObject.quote(targetHost.lowercase()))
        view.evaluateJavascript(script) { raw ->
            if (!active()) return@evaluateJavascript
            if (!isTargetCaptureUrl(view.url.orEmpty(), targetHost) || raw == null || raw == "null") {
                onFailure("页面已离开目标网站或尚未就绪，请返回后重试")
                return@evaluateJavascript
            }
            onReady(currentUrl, headers, parseJsTokensResult(raw))
        }
    }

    internal fun parseJsTokensResult(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank() || raw == "null") return emptyMap()
        val unwrapped = runCatching {
            val trimmed = raw.trim()
            if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                JSONObject("{\"v\":$trimmed}").getString("v")
            } else {
                trimmed
            }
        }.getOrNull() ?: return emptyMap()
        val obj = runCatching { JSONObject(unwrapped) }.getOrNull() ?: return emptyMap()
        return buildMap {
            obj.keys().forEach { key ->
                val value = obj.optString(key).trim()
                if (key.isNotBlank() && value.isNotBlank() && size < 24) {
                    put(key.take(128), value.take(8_192))
                }
            }
        }
    }

    private const val EXTRACT_STORAGE_TOKENS_JS = """
        (function() {
          if (location.hostname.toLowerCase() !== EXPECTED_HOST ||
            !/^https?:$/.test(location.protocol)) return null;
          var out = {};
          var matchKey = function(k) {
            var low = String(k || '').toLowerCase();
            return low === 'token' || low === 'access_token' || low === 'accesstoken' ||
              low === 'auth_token' || low === 'authtoken' || low === 'jwt' ||
              low === 'id_token' || low === 'authorization' || low === 'x-auth-token' ||
              low === 'session_token' || low === 'csrf_token';
          };
          var scan = function(store) {
            if (!store) return;
            for (var i = 0; i < store.length && Object.keys(out).length < 16; i++) {
              var k = store.key(i);
              if (k && matchKey(k)) {
                var v = store.getItem(k);
                if (v && v.length > 0 && v.length <= 8192) out[k] = v;
              }
            }
          };
          var scanIfAvailable = function(name) {
            try { scan(window[name]); } catch (e) { return false; }
            return true;
          };
          scanIfAvailable('localStorage');
          scanIfAvailable('sessionStorage');
          return JSON.stringify(out);
        })();
    """
}
