package io.github.mangi.nexo.agent.browser

import android.os.Build
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import java.io.ByteArrayInputStream
import java.util.Locale
import org.json.JSONObject

/**
 * Lightweight, toggleable host-based ad & tracker subresource blocker.
 * Never blocks main-frame document navigations so user links always open normally.
 */
object BrowserAdBlockPolicy {
    @Volatile
    var enabled: Boolean = true

    private val blockedHostSuffixes: Set<String> = setOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "googletagmanager.com",
        "google-analytics.com",
        "adservice.google.com",
        "pos.baidu.com",
        "cpro.baidu.com",
        "hm.baidu.com",
        "eclick.baidu.com",
        "als.baidu.com",
        "umeng.com",
        "cnzz.com",
        "taboola.com",
        "outbrain.com",
        "adnxs.com",
        "criteo.com",
        "criteo.net",
        "scorecardresearch.com",
        "quantserve.com",
        "ads.pubmatic.com",
        "rubiconproject.com",
        "openx.net",
        "amazon-adsystem.com",
        "ads-twitter.com",
        "analytics.tiktok.com",
        "pangle-global.com",
        "admob.com",
    )

    fun isBlockedHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase(Locale.ROOT).trimEnd('.')
        if (host.isEmpty()) return false
        if (host in blockedHostSuffixes) return true
        var dot = host.indexOf('.')
        while (dot > 0 && dot < host.length - 1) {
            val suffix = host.substring(dot + 1)
            if (suffix in blockedHostSuffixes) return true
            dot = host.indexOf('.', dot + 1)
        }
        return false
    }

    fun interceptIfBlocked(request: WebResourceRequest?): WebResourceResponse? {
        if (!enabled || request == null || request.isForMainFrame) return null
        val host = request.url?.host.orEmpty()
        if (!isBlockedHost(host)) return null
        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
    }
}

data class BrowserHitTarget(
    val isImage: Boolean,
    val url: String,
)

/**
 * User-facing browser enhancements decoupled from [AgentBrowserSession] so the core session class
 * stays concise and under architecture size gates.
 */
object BrowserUserEnhancements {
    private val READER_EXTRACT_JS = """
        (function() {
          try {
            var root = document.querySelector('article, main, [role="main"], .article, .post-content, .markdown-body') || document.body;
            var clone = root ? root.cloneNode(true) : null;
            if (!clone) return JSON.stringify({title: document.title || '', markdown: ''});
            clone.querySelectorAll('script,style,noscript,iframe,svg,nav,footer,aside,.ad,.ads,.advertisement,[aria-hidden="true"]').forEach(function(n){ n.remove(); });
            var lines = [];
            var blocks = clone.querySelectorAll('h1,h2,h3,h4,p,li,pre,blockquote,tr');
            if (blocks.length >= 2) {
              blocks.forEach(function(el) {
                var tag = el.tagName.toLowerCase();
                var text = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
                if (!text || text.length < 2) return;
                if (tag === 'h1') lines.push('# ' + text);
                else if (tag === 'h2') lines.push('## ' + text);
                else if (tag === 'h3') lines.push('### ' + text);
                else if (tag === 'h4') lines.push('#### ' + text);
                else if (tag === 'li') lines.push('- ' + text);
                else if (tag === 'blockquote') lines.push('> ' + text);
                else if (tag === 'pre') lines.push('```\n' + (el.innerText || '').trim().slice(0, 4000) + '\n```');
                else lines.push(text);
              });
            }
            var body = lines.length >= 2 ? lines.join('\n\n') : ((clone.innerText || document.body.innerText || '').trim());
            return JSON.stringify({
              title: (document.title || '').trim(),
              markdown: body.slice(0, 36000)
            });
          } catch (e) {
            return JSON.stringify({title: document.title || '', markdown: ((document.body && document.body.innerText) || '').slice(0, 24000)});
          }
        })();
    """.trimIndent()

    private const val FALLBACK_DARK_CSS_JS = """
        (function(enable) {
          var id = 'nexo-dark-web-style';
          var existing = document.getElementById(id);
          if (!enable) { if (existing) existing.remove(); return; }
          if (existing) return;
          var style = document.createElement('style');
          style.id = id;
          style.textContent = 'html { filter: invert(0.9) hue-rotate(180deg) !important; background: #111 !important; } img, video, picture, canvas, iframe { filter: invert(1) hue-rotate(180deg) !important; }';
          (document.head || document.documentElement).appendChild(style);
        })
    """

    fun applyDarkWebMode(session: AgentBrowserSession, enabled: Boolean) {
        session.withActiveWebViewOnMain { view ->
            if (view == null) return@withActiveWebViewOnMain
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching { view.settings.isAlgorithmicDarkeningAllowed = enabled }
            } else {
                runCatching { view.evaluateJavascript("$FALLBACK_DARK_CSS_JS($enabled);", null) }
            }
        }
    }

    fun findInPage(
        session: AgentBrowserSession,
        query: String,
        onMatchCount: (activeOrdinal: Int, total: Int) -> Unit,
    ) {
        session.withActiveWebViewOnMain { view ->
            if (view == null) {
                onMatchCount(0, 0)
                return@withActiveWebViewOnMain
            }
            val needle = query.trim()
            if (needle.isEmpty()) {
                view.setFindListener(null)
                runCatching { view.clearMatches() }
                onMatchCount(0, 0)
                return@withActiveWebViewOnMain
            }
            view.setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
                val displayActive = if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0
                onMatchCount(displayActive, numberOfMatches)
            }
            runCatching { view.findAllAsync(needle) }
        }
    }

    fun findNext(session: AgentBrowserSession, forward: Boolean) {
        session.withActiveWebViewOnMain { view ->
            runCatching { view?.findNext(forward) }
        }
    }

    fun clearFindInPage(session: AgentBrowserSession) {
        session.withActiveWebViewOnMain { view ->
            runCatching {
                view?.clearMatches()
                view?.setFindListener(null)
            }
        }
    }

    fun extractReadableMarkdown(
        session: AgentBrowserSession,
        onResult: (title: String, markdown: String) -> Unit,
    ) {
        session.withActiveWebViewOnMain { view ->
            if (view == null) {
                onResult("", "")
                return@withActiveWebViewOnMain
            }
            runCatching {
                view.evaluateJavascript(READER_EXTRACT_JS) { raw ->
                    val decoded = decodeJsJsonString(raw)
                    val obj = runCatching { JSONObject(decoded) }.getOrNull()
                    val title = obj?.optString("title").orEmpty().trim()
                    val markdown = obj?.optString("markdown").orEmpty().trim()
                    onResult(title, markdown)
                }
            }.onFailure {
                onResult("", "")
            }
        }
    }

    fun attachLongPressListener(
        session: AgentBrowserSession,
        onHit: (BrowserHitTarget) -> Unit,
    ) {
        session.withActiveWebViewOnMain { view ->
            if (view == null) return@withActiveWebViewOnMain
            view.setOnLongClickListener { v ->
                val wv = v as? WebView ?: return@setOnLongClickListener false
                val hit = wv.hitTestResult
                val extra = hit.extra?.trim().orEmpty()
                if (!extra.startsWith("http://", ignoreCase = true) && !extra.startsWith("https://", ignoreCase = true)) {
                    return@setOnLongClickListener false
                }
                when (hit.type) {
                    WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                        onHit(BrowserHitTarget(isImage = false, url = extra))
                        true
                    }
                    WebView.HitTestResult.IMAGE_TYPE,
                    WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                        onHit(BrowserHitTarget(isImage = true, url = extra))
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun decodeJsJsonString(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == "null") return "{}"
        return if (text.startsWith("\"") && text.endsWith("\"")) {
            runCatching { JSONObject("{\"v\":$text}").optString("v", "{}") }.getOrDefault("{}")
        } else {
            text
        }
    }
}
