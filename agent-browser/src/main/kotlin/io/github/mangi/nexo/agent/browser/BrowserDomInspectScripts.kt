package io.github.mangi.nexo.agent.browser

import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal data class BrowserActionTarget(
    val ref: String? = null,
    val selector: String? = null,
    val x: Int? = null,
    val y: Int? = null,
) {
    constructor(selector: String?, x: Int?, y: Int?) : this(ref = null, selector = selector, x = x, y = y)
}

/**
 * Structured DevTools/Playwright-style DOM, Set-of-Marks interactive geometry, Shadow DOM
 * inspection, storage redaction, runtime telemetry/body capture bootstrap, HTML5 file injection,
 * and argument/envelope decoding helpers.
 */
object BrowserDomInspectScripts {
    internal const val NATIVE_SELECTION_SCRIPT =
        "(()=>{if(!document.head||document.getElementById('nexo-native-selection'))return;const s=document.createElement('style');s.id='nexo-native-selection';s.textContent='body,main,div:not([role=button]):not([contenteditable]),p,article,section,blockquote,pre,code,td,th,h1,h2,h3,h4,h5,h6,li,span:not([role=button]){-webkit-user-select:text!important;user-select:text!important;-webkit-touch-callout:default!important;}';document.head.appendChild(s);})()"

    private val SENSITIVE_KEY_TOKENS = listOf(
        "token", "secret", "password", "passwd", "pwd", "auth",
        "session", "key", "jwt", "bearer", "credential", "cookie",
    )

    fun isSensitiveStorageKey(key: String): Boolean {
        val lower = key.lowercase(Locale.ROOT)
        return SENSITIVE_KEY_TOKENS.any(lower::contains)
    }

    fun redactStoragePreview(key: String, value: String, maxChars: Int = 80): Pair<Boolean, String> {
        val looksLikeJwt = value.count { it == '.' } == 2 && value.startsWith("eyJ")
        if (isSensitiveStorageKey(key) || looksLikeJwt) return true to "[REDACTED]"
        val clean = value.filterNot(Char::isISOControl).replace(Regex("\\s+"), " ").trim().take(maxChars)
        return false to clean
    }

    internal fun parseRef(args: JSONObject, key: String = "ref"): String? {
        val raw = args.optString(key).trim().removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
        if (raw.isEmpty()) return null
        if (!raw.matches(Regex("^e[1-9][0-9]*$"))) {
            throw BrowserSessionFailure("INVALID_ARGUMENT", "$key 格式无效，应为 e1..e80")
        }
        return raw
    }

    internal fun parseSelector(args: JSONObject, required: Boolean, key: String = "selector"): String? =
        args.optString(key).trim().takeIf(String::isNotBlank)
            ?: if (required) throw BrowserSessionFailure("INVALID_ARGUMENT", "缺少 CSS selector") else null

    internal fun parseTarget(
        args: JSONObject,
        refKey: String = "ref",
        selectorKey: String = "selector",
        xKey: String = "coordinate_x",
        yKey: String = "coordinate_y",
        required: Boolean = true,
    ): BrowserActionTarget {
        val ref = parseRef(args, refKey)
        val selector = parseSelector(args, false, selectorKey)
        val hasX = args.has(xKey) && !args.isNull(xKey)
        val hasY = args.has(yKey) && !args.isNull(yKey)
        if (hasX != hasY) throw BrowserSessionFailure("INVALID_ARGUMENT", "$xKey 与 $yKey 必须同时提供")
        if (required && ref == null && selector == null && !hasX) {
            throw BrowserSessionFailure("INVALID_ARGUMENT", "需要 $refKey、$selectorKey 或 $xKey/$yKey")
        }
        fun coord(name: String): Int {
            val v = (args.opt(name) as? Number)?.toDouble()
            if (v == null || v != v.toInt().toDouble()) throw JSONException("$name 必须是整数坐标")
            return v.toInt()
        }
        return BrowserActionTarget(
            ref = ref,
            selector = selector,
            x = if (hasX) coord(xKey) else null,
            y = if (hasY) coord(yKey) else null,
        )
    }

    internal fun buildInspectEnvelope(
        base: JSONObject,
        args: JSONObject,
        tab: BrowserTabState,
        tabsJson: JSONArray,
        evaluate: (String) -> JSONObject,
    ): JSONObject {
        runCatching { tab.devTools.drainJsEvents(evaluate(drainDevTools())) }
        val selector = parseSelector(args, false)
        val errorsOnly = args.optBoolean("errors_only", false)
        val offset = args.optInt("offset", 0).coerceAtLeast(0)
        val maxItems = args.optInt("max_items", args.optInt("limit", 35)).coerceIn(1, BrowserSomScripts.MAX_SOM_REFS)
        val interactive = evaluate(interactiveElements(selector, maxItems, offset))
        val tree = evaluate(domTree(selector, args.optInt("max_depth", 5), args.optInt("max_nodes", 80), offset = 0))
        val includeBodies = args.optBoolean("include_bodies", false)
        base.put("dom_tree", tree)
            .put("interactive_elements", interactive)
            .put("console", tab.devTools.consoleSummaryJson(errorsOnly, 20))
            .put("network", tab.devTools.networkSummaryJson(errorsOnly, 20, includeBodies = includeBodies))
            .put("storage", runCatching { evaluate(storageSnapshot(25)) }.getOrElse { JSONObject() })
            .put("cookies", BrowserCookieIsolation.extractCookieSummary(tab.url).toJson())
            .put("tabs", tabsJson)
            .put("active_frame", tab.activeFrameDescriptor)
        runCatching { evaluate(BrowserSomScripts.listFrames()) }.getOrNull()?.let { frames ->
            base.put("frame_count", frames.optInt("frame_count", 0))
        }
        if (tab.dialogs.hasPending()) {
            base.put("pending_dialogs", tab.dialogs.pendingToJson())
        }
        runCatching { evaluate(BrowserDomScripts.pageInfo()) }.getOrNull()?.let { base.put("page_info", it) }
        BrowserDevToolsCollector.trimInspectEnvelope(base)
        return base
    }

    /** Decodes the wrapped JSON result from `WebView.evaluateJavascript`, returning Result<JSONObject>. */
    internal fun decodeScriptEnvelope(raw: String): Result<JSONObject> {
        val outer = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
        val decoded = when (outer) {
            is String -> outer
            null, JSONObject.NULL -> return Result.failure(IllegalStateException("网页没有返回可读结果"))
            else -> outer.toString()
        }
        val envelope = runCatching { JSONObject(decoded) }.getOrNull()
            ?: return Result.failure(IllegalStateException("网页结果格式无效"))
        if (!envelope.optBoolean("ok", false)) {
            val code = envelope.optString("error")
            val message = when {
                code.contains("TARGET_NOT_FOUND") || code.contains("TARGET_NOT_VISIBLE") ||
                    code.contains("TARGET_OCCLUDED") -> "目标网页元素不可见或未找到（若使用 ref，请先 inspect 刷新编号）"
                code.contains("TARGET_DISABLED") -> "目标网页元素当前不可操作"
                code.contains("TARGET_NOT_EDITABLE") -> "目标网页元素不可输入"
                code.contains("TARGET_NOT_SELECTABLE") -> "目标元素不支持选项选择或勾选"
                code.contains("OPTION_NOT_FOUND") -> "下拉框中找不到匹配的选项"
                code.contains("TARGET_NOT_FILE_INPUT") -> "目标元素不是文件上传输入框"
                code.contains("FRAME_CROSS_ORIGIN") -> "目标 iframe 为跨域隔离框架，浏览器同源策略禁止直接读取其内部 DOM"
                code.contains("FRAME_NOT_FOUND") || code.contains("FRAME_UNAVAILABLE") -> "找不到目标 iframe 或框架已卸载，请先调用 list_frames"
                code.contains("not a valid selector", ignoreCase = true) -> "CSS selector 无效"
                else -> "网页元素操作失败：${code.take(120)}"
            }
            return Result.failure(IllegalStateException(message))
        }
        val value = envelope.opt("value")
        return Result.success(
            when {
                value == null || value === JSONObject.NULL -> JSONObject()
                value is JSONObject -> value
                value is JSONArray -> JSONObject().put("items", value)
                else -> JSONObject().put("value", value)
            },
        )
    }

    /**
     * Standalone idempotent bootstrap hooking `error`, `unhandledrejection`, `fetch`, `XMLHttpRequest`,
     * in-flight network counter (for `wait_for_network_idle`), opt-in response body capture,
     * and programmatic `<a download href="blob:...">` capture.
     */
    fun devToolsBootstrap(
        maxEntries: Int = BrowserDevToolsCollector.MAX_ENTRIES,
        captureBodies: Boolean = false,
        capturePattern: String? = null,
        maxBodyChars: Int = BrowserDevToolsCollector.MAX_BODY_CHARS,
    ): String {
        val cap = maxEntries.coerceIn(16, 400)
        val bodyCap = maxBodyChars.coerceIn(512, BrowserDevToolsCollector.MAX_BODY_CHARS)
        val patLit = capturePattern?.trim()?.takeIf(String::isNotBlank)?.let(JSONObject::quote) ?: "null"
        return """
            (function() {
              if (window.__nexoDevTools && window.__nexoDevTools.installed) {
                if (typeof window.__nexoDevTools.configureCapture === 'function') {
                  window.__nexoDevTools.configureCapture($captureBodies, $patLit, $bodyCap);
                }
                return { installed: true, alreadyInstalled: true };
              }
              var MAX = $cap;
              var state = {
                installed: true, maxEntries: MAX, seq: 0, console: [], network: [], pendingBlobs: [],
                inFlight: 0, lastActivityTs: Date.now(),
                captureBodies: $captureBodies, capturePattern: $patLit, maxBodyChars: $bodyCap,
                configureCapture: function(enabled, pattern, maxChars) {
                  state.captureBodies = !!enabled;
                  state.capturePattern = pattern ? String(pattern).slice(0, 240) : null;
                  if (maxChars) state.maxBodyChars = Math.max(512, Math.min(Number(maxChars) || $bodyCap, ${BrowserDevToolsCollector.MAX_BODY_CHARS}));
                  return { configured: true, enabled: state.captureBodies, url_pattern: state.capturePattern, max_body_chars: state.maxBodyChars };
                },
                matchesCapture: function(url) {
                  if (!state.captureBodies) return false;
                  if (!state.capturePattern) return true;
                  var u = String(url || '');
                  try { return new RegExp(state.capturePattern, 'i').test(u); } catch (_) {
                    return u.toLowerCase().indexOf(state.capturePattern.toLowerCase()) >= 0;
                  }
                },
                isCapturableMime: function(ct) {
                  if (!ct) return true;
                  var low = String(ct).toLowerCase();
                  return low.indexOf('json') >= 0 || low.indexOf('text/') >= 0 || low.indexOf('xml') >= 0 ||
                    low.indexOf('javascript') >= 0 || low.indexOf('graphql') >= 0 || low.indexOf('form-urlencoded') >= 0;
                },
                pushConsole: function(item) {
                  item.seq = ++state.seq; item.ts = Date.now();
                  if (state.console.length >= MAX) state.console.shift();
                  state.console.push(item);
                },
                pushNetwork: function(item) {
                  item.seq = ++state.seq; item.ts = Date.now();
                  state.lastActivityTs = item.ts;
                  if (state.network.length >= MAX) state.network.shift();
                  state.network.push(item);
                },
                drain: function() {
                  var out = {
                    console: state.console.slice(),
                    network: state.network.slice(),
                    pendingBlobs: state.pendingBlobs.slice(),
                    inFlight: state.inFlight,
                    lastActivityTs: state.lastActivityTs
                  };
                  state.console.length = 0; state.network.length = 0; state.pendingBlobs.length = 0; return out;
                }
              };
              window.__nexoDevTools = state;
              function safeStr(v, max) { try { return String(v == null ? '' : v).slice(0, max || 320); } catch (_) { return ''; } }
              document.addEventListener('click', function(ev) {
                try {
                  var a = ev.target && ev.target.closest ? ev.target.closest('a[href]') : null;
                  if (!a) return;
                  var href = String(a.getAttribute('href') || '');
                  if ((href.indexOf('blob:') === 0 || href.indexOf('data:') === 0) && a.hasAttribute('download')) {
                    if (state.pendingBlobs.length < 10) {
                      state.pendingBlobs.push({ url: href.slice(0, 2048), fileName: safeStr(a.getAttribute('download') || 'download', 120) });
                    }
                  }
                } catch (_) {}
              }, true);
              window.addEventListener('error', function(ev) {
                try {
                  state.pushConsole({
                    kind: 'onerror', level: 'ERROR',
                    message: safeStr((ev && (ev.message || (ev.error && ev.error.message))) || 'Script error', 400),
                    source: safeStr(ev && ev.filename, 240), line: Number(ev && ev.lineno) || 0
                  });
                } catch (_) {}
              }, true);
              window.addEventListener('unhandledrejection', function(ev) {
                try {
                  var r = ev && ev.reason; var msg = r && r.message ? r.message : r;
                  state.pushConsole({
                    kind: 'unhandledrejection', level: 'ERROR',
                    message: safeStr('Unhandled rejection: ' + (msg == null ? 'unknown' : msg), 400),
                    source: safeStr(location && location.href, 240), line: 0
                  });
                } catch (_) {}
              });
              if (typeof window.fetch === 'function') {
                var origFetch = window.fetch;
                window.fetch = function(input, init) {
                  var started = Date.now();
                  var method = (init && init.method) || (input && input.method) || 'GET';
                  var url = typeof input === 'string' ? input : (input && input.url ? input.url : '');
                  state.inFlight++; state.lastActivityTs = started;
                  return origFetch.apply(this, arguments).then(function(resp) {
                    state.inFlight = Math.max(0, state.inFlight - 1); state.lastActivityTs = Date.now();
                    var ct = '';
                    try { ct = (resp && resp.headers && resp.headers.get('content-type')) || ''; } catch (_) {}
                    var baseEntry = {
                      method: safeStr(method, 16).toUpperCase(), url: safeStr(url, 320), resourceType: 'fetch',
                      status: resp ? Number(resp.status) : null, ok: !!(resp && resp.ok),
                      errorCode: resp && !resp.ok ? ('HTTP_' + resp.status) : null,
                      contentType: safeStr(ct, 100) || null,
                      durationMs: Math.max(0, Date.now() - started), initiator: 'fetch'
                    };
                    if (resp && typeof resp.clone === 'function' && state.matchesCapture(url) && state.isCapturableMime(ct)) {
                      try {
                        resp.clone().text().then(function(bodyText) {
                          var capLen = state.maxBodyChars;
                          baseEntry.responseBody = String(bodyText || '').slice(0, capLen);
                          baseEntry.bodyTruncated = String(bodyText || '').length > capLen;
                          state.pushNetwork(baseEntry);
                        }, function() { state.pushNetwork(baseEntry); });
                      } catch (_) { state.pushNetwork(baseEntry); }
                    } else {
                      state.pushNetwork(baseEntry);
                    }
                    return resp;
                  }, function(err) {
                    state.inFlight = Math.max(0, state.inFlight - 1); state.lastActivityTs = Date.now();
                    state.pushNetwork({
                      method: safeStr(method, 16).toUpperCase(), url: safeStr(url, 320), resourceType: 'fetch',
                      status: null, ok: false, errorCode: safeStr(err && err.name ? err.name : 'FETCH_ERROR', 64),
                      durationMs: Math.max(0, Date.now() - started), initiator: 'fetch'
                    });
                    throw err;
                  });
                };
              }
              if (window.XMLHttpRequest && XMLHttpRequest.prototype) {
                var origOpen = XMLHttpRequest.prototype.open;
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method, url) {
                  this.__nexoMethod = safeStr(method || 'GET', 16).toUpperCase();
                  this.__nexoUrl = safeStr(url, 320);
                  return origOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function() {
                  var xhr = this; var started = Date.now(); var recorded = false;
                  state.inFlight++; state.lastActivityTs = started;
                  function record(errCode) {
                    if (recorded) return; recorded = true;
                    state.inFlight = Math.max(0, state.inFlight - 1); state.lastActivityTs = Date.now();
                    var st = Number(xhr.status) || null;
                    var ok = !errCode && st !== null && st >= 200 && st < 400;
                    var ct = '';
                    try { ct = xhr.getResponseHeader('content-type') || ''; } catch (_) {}
                    var entry = {
                      method: xhr.__nexoMethod || 'GET', url: xhr.__nexoUrl || '', resourceType: 'xhr',
                      status: st, ok: ok, errorCode: errCode || (!ok && st ? ('HTTP_' + st) : null),
                      contentType: safeStr(ct, 100) || null,
                      durationMs: Math.max(0, Date.now() - started), initiator: 'xhr'
                    };
                    if (!errCode && state.matchesCapture(xhr.__nexoUrl) && state.isCapturableMime(ct)) {
                      try {
                        if (!xhr.responseType || xhr.responseType === 'text') {
                          var bodyText = String(xhr.responseText || '');
                          entry.responseBody = bodyText.slice(0, state.maxBodyChars);
                          entry.bodyTruncated = bodyText.length > state.maxBodyChars;
                        }
                      } catch (_) {}
                    }
                    state.pushNetwork(entry);
                  }
                  xhr.addEventListener('error', function() { record('XHR_ERROR'); });
                  xhr.addEventListener('timeout', function() { record('XHR_TIMEOUT'); });
                  xhr.addEventListener('abort', function() { record('XHR_ABORT'); });
                  xhr.addEventListener('loadend', function() { record(null); });
                  return origSend.apply(this, arguments);
                };
              }
              return { installed: true, alreadyInstalled: false };
            })();
        """.trimIndent()
    }

    /** Body snippet for [BrowserDomScripts.wrap] draining page-side DevTools buffers. */
    fun drainDevTools(): String =
        "if (!window.__nexoDevTools || typeof window.__nexoDevTools.drain !== 'function') return { console: [], network: [], pendingBlobs: [] }; return window.__nexoDevTools.drain();"

    /** Body snippet for [BrowserDomScripts.wrap] returning a bounded structured DOM/accessibility tree with Shadow DOM piercing and SoM refs. */
    fun domTree(selector: String? = null, maxDepth: Int = 5, maxNodes: Int = 120, offset: Int = 0): String {
        val clampedDepth = maxDepth.coerceIn(1, 10)
        val clampedNodes = maxNodes.coerceIn(1, 300)
        val clampedOffset = offset.coerceAtLeast(0)
        val selectorLiteral = selector?.let(JSONObject::quote) ?: "null"
        return """
            var doc = activeDoc();
            var selector = $selectorLiteral; var maxDepth = $clampedDepth; var maxNodes = $clampedNodes; var skipOffset = $clampedOffset;
            var root = selector ? pierceQuerySelector(doc, selector) : (doc.body || doc.documentElement);
            if (!root) throw new Error('TARGET_NOT_FOUND');
            var skipTags = { script: 1, style: 1, noscript: 1, template: 1, meta: 1, link: 1, head: 1 };
            var interactiveTags = { a: 1, button: 1, input: 1, textarea: 1, select: 1, summary: 1 };
            var interactiveRoles = { button: 1, link: 1, tab: 1, menuitem: 1, checkbox: 1, radio: 1, switch: 1, textbox: 1, combobox: 1 };
            var count = 0; var seenNodes = 0; var truncated = false; var deadline = Date.now() + 500;
            function implicitRole(el, tag) {
              var explicit = cleanInline(el.getAttribute('role'), 40);
              if (explicit) return explicit;
              if (tag === 'a' && el.hasAttribute('href')) return 'link';
              if (tag === 'button') return 'button';
              if (tag === 'textarea') return 'textbox';
              if (tag === 'select') return 'combobox';
              if (tag === 'img') return 'img';
              if (tag === 'nav') return 'navigation';
              if (tag === 'main') return 'main';
              if (tag === 'form') return 'form';
              if (/^h[1-6]$/.test(tag)) return 'heading';
              if (tag === 'input') {
                var t = String(el.getAttribute('type') || 'text').toLowerCase();
                return (t === 'checkbox' || t === 'radio' || t === 'button' || t === 'submit') ? t : 'textbox';
              }
              return null;
            }
            function directText(el, tag) {
              if (tag === 'input') {
                var t = String(el.getAttribute('type') || 'text').toLowerCase();
                if (t === 'password') return el.value ? '[REDACTED]' : '';
                return cleanInline(el.value || el.getAttribute('placeholder'), 100);
              }
              var parts = [];
              for (var i = 0; i < el.childNodes.length && parts.length < 8; i++) {
                var c = el.childNodes[i];
                if (c.nodeType === Node.TEXT_NODE) { var s = cleanInline(c.nodeValue, 120); if (s) parts.push(s); }
              }
              return cleanInline(parts.join(' '), 120);
            }
            function childElementsOf(el) {
              var out = [];
              if (el.shadowRoot && el.shadowRoot.children) {
                for (var s = 0; s < el.shadowRoot.children.length; s++) out.push(el.shadowRoot.children[s]);
              }
              for (var i = 0; i < el.children.length; i++) out.push(el.children[i]);
              return out;
            }
            function walk(el, depth) {
              if (!el || el.nodeType !== Node.ELEMENT_NODE) return null;
              if (el.id === '__nexo_som_overlay') return null;
              var tag = String(el.tagName || '').toLowerCase();
              if (skipTags[tag]) return null;
              if (count >= maxNodes || Date.now() > deadline) { truncated = true; return null; }
              seenNodes++;
              if (depth > 0 && seenNodes <= skipOffset) {
                var skippedKids = childElementsOf(el);
                for (var sk = 0; sk < skippedKids.length; sk++) {
                  var hit = walk(skippedKids[sk], depth + 1);
                  if (hit) return hit;
                }
                return null;
              }
              count++;
              var role = implicitRole(el, tag); var rect = el.getBoundingClientRect();
              var isVis = visible(el);
              var isInter = !!(interactiveTags[tag] || (role && interactiveRoles[role]) || el.isContentEditable || (el.hasAttribute('tabindex') && el.getAttribute('tabindex') !== '-1'));
              var ref = isInter && isVis ? (getSomRef(el) || assignSomRef(el)) : getSomRef(el);
              var node = {
                ref: ref, tag: tag, id: cleanInline(el.id, 64) || null, role: role,
                ariaLabel: cleanInline(el.getAttribute('aria-label'), 100) || null,
                text: directText(el, tag), selector: selectorFor(el),
                interactive: isInter, visible: isVis,
                shadowHost: !!el.shadowRoot,
                bounds: { x: Math.round(rect.left), y: Math.round(rect.top), width: Math.round(rect.width), height: Math.round(rect.height) },
                children: []
              };
              var kids = childElementsOf(el);
              if (depth < maxDepth) {
                for (var idx = 0; idx < kids.length; idx++) {
                  if (count >= maxNodes || Date.now() > deadline) { truncated = true; break; }
                  var childNode = walk(kids[idx], depth + 1);
                  if (childNode) node.children.push(childNode);
                }
              } else if (kids.length > 0) { truncated = true; }
              return node;
            }
            return { root: walk(root, 0), node_count: count, offset: skipOffset, max_depth: maxDepth, max_nodes: maxNodes, truncated: truncated };
        """.trimIndent()
    }

    /** Body snippet collecting interactive elements across open Shadow DOM with SoM refs (`e1..e80`), geometry, pagination, and password masking. */
    fun interactiveElements(selector: String? = null, limit: Int = 40, offset: Int = 0): String {
        val clampedLimit = limit.coerceIn(1, BrowserSomScripts.MAX_SOM_REFS)
        val clampedOffset = offset.coerceAtLeast(0)
        val query = selector ?: "a[href],button,input,textarea,select,summary,[role=\"button\"],[role=\"link\"],[role=\"tab\"],[role=\"menuitem\"],[role=\"checkbox\"],[role=\"radio\"],[role=\"switch\"],[contenteditable=\"true\"],[tabindex]:not([tabindex=\"-1\"])"
        return """
            var doc = activeDoc();
            var win = activeWin();
            var selector = ${JSONObject.quote(query)}; var limit = $clampedLimit; var offset = $clampedOffset;
            if (offset === 0) resetSomRefs();
            var matches = pierceQuerySelectorAll(doc, selector, 3000);
            var vw = win.innerWidth || 0; var vh = win.innerHeight || 0;
            var elements = []; var scanned = 0; var visibleCount = 0; var deadline = Date.now() + 500;
            for (var i = 0; i < matches.length && i < 3000 && Date.now() <= deadline; i++) {
              scanned++; var el = matches[i];
              if (!visible(el)) continue;
              var ref = assignSomRef(el);
              if (visibleCount >= offset && elements.length < limit) {
                var tag = String(el.tagName || '').toLowerCase();
                var inputType = tag === 'input' ? String(el.getAttribute('type') || 'text').toLowerCase() : null;
                var rect = el.getBoundingClientRect();
                var valuePreview = null;
                if (tag === 'input' || tag === 'textarea' || tag === 'select') {
                  valuePreview = inputType === 'password' ? (el.value ? '[REDACTED]' : '') : cleanInline(el.value, 100);
                }
                elements.push({
                  ref: ref, selector: selectorFor(el), tag: tag, id: cleanInline(el.id, 64) || null,
                  role: cleanInline(el.getAttribute('role'), 40) || null, type: inputType,
                  ariaLabel: cleanInline(el.getAttribute('aria-label'), 100) || null,
                  placeholder: cleanInline(el.getAttribute('placeholder'), 100) || null,
                  text: visibleText(el, 120, 200, deadline), value: valuePreview,
                  href: absoluteUrl(el.getAttribute('href')),
                  disabled: !!(el.disabled || el.getAttribute('aria-disabled') === 'true'),
                  in_shadow_dom: !!(el.getRootNode && el.getRootNode().host),
                  bounds: {
                    x: Math.round(rect.left), y: Math.round(rect.top),
                    width: Math.round(rect.width), height: Math.round(rect.height),
                    centerX: Math.round(rect.left + rect.width / 2),
                    centerY: Math.round(rect.top + rect.height / 2),
                    inViewport: rect.width > 0 && rect.height > 0 && rect.bottom > 0 && rect.right > 0 && rect.top < vh && rect.left < vw
                  }
                });
              }
              visibleCount++;
            }
            var nextOff = (offset + elements.length) < visibleCount ? (offset + elements.length) : null;
            return {
              selector_used: selector, count: elements.length, total_matched: visibleCount,
              offset: offset, next_offset: nextOff, has_more: nextOff !== null,
              scanned: scanned, truncated: scanned < matches.length || nextOff !== null,
              viewport: { width: vw, height: vh }, elements: elements
            };
        """.trimIndent()
    }

    /** Body snippet inspecting `localStorage` and `sessionStorage` with secret-key redaction. */
    fun storageSnapshot(maxKeys: Int = 50): String {
        val clampedKeys = maxKeys.coerceIn(1, 200)
        return """
            var maxKeys = $clampedKeys;
            var sensitiveRe = /(token|secret|password|passwd|pwd|auth|session|key|jwt|bearer|credential|cookie)/i;
            function inspectStore(getter) {
              var store = null;
              try { store = getter(); } catch (err) {
                return { available: false, error: cleanInline(err && err.message ? err.message : 'UNAVAILABLE', 120), key_count: 0, total_bytes: 0, entries: [], truncated: false };
              }
              if (!store) return { available: false, key_count: 0, total_bytes: 0, entries: [], truncated: false };
              var totalKeys = 0; try { totalKeys = Number(store.length) || 0; } catch (_) { totalKeys = 0; }
              var totalBytes = 0; var entries = [];
              for (var i = 0; i < totalKeys && i < 500; i++) {
                var k = ''; var v = '';
                try { k = String(store.key(i) || ''); v = String(store.getItem(k) || ''); } catch (_) { continue; }
                var byteLen = k.length + v.length; totalBytes += byteLen;
                if (entries.length < maxKeys) {
                  var looksJwt = v.indexOf('eyJ') === 0 && v.split('.').length === 3;
                  var redacted = sensitiveRe.test(k) || looksJwt;
                  entries.push({ key: cleanInline(k, 100), bytes: byteLen, redacted: redacted, preview: redacted ? '[REDACTED]' : cleanInline(v, 80) });
                }
              }
              return { available: true, key_count: totalKeys, total_bytes: totalBytes, entries: entries, truncated: totalKeys > entries.length };
            }
            return { local_storage: inspectStore(function() { return window.localStorage; }), session_storage: inspectStore(function() { return window.sessionStorage; }) };
        """.trimIndent()
    }

    /** Body snippet injecting a verified file into an HTML5 `input[type=file]` via `DataTransfer` (supports `ref` or `selector` with Shadow DOM piercing). */
    fun injectFileIntoInput(
        selector: String?,
        fileName: String,
        mimeType: String,
        base64Content: String,
        ref: String? = null,
    ): String = """
        var target = resolveTarget(${ref?.let(JSONObject::quote) ?: "null"}, ${selector?.let(JSONObject::quote) ?: "null"}, null, null);
        var tag = String(target.tagName || '').toLowerCase();
        var type = String(target.getAttribute('type') || '').toLowerCase();
        if (tag !== 'input' || type !== 'file') throw new Error('TARGET_NOT_FILE_INPUT');
        var bin = atob(${JSONObject.quote(base64Content)});
        var bytes = new Uint8Array(bin.length);
        for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
        var file = new File([bytes], ${JSONObject.quote(fileName)}, { type: ${JSONObject.quote(mimeType)} });
        var dt = new DataTransfer(); dt.items.add(file); target.files = dt.files;
        target.dispatchEvent(new Event('input', { bubbles: true }));
        target.dispatchEvent(new Event('change', { bubbles: true }));
        return { ref: getSomRef(target), selector: selectorFor(target), file_name: file.name, mime_type: file.type, size_bytes: file.size, file_count: target.files ? target.files.length : 0 };
    """.trimIndent()

    /** Initializes a bounded chunked upload buffer for 4MB-16MB files on an `<input type="file">`. */
    fun beginChunkedUpload(uploadId: String, selector: String?, ref: String? = null): String = """
        var target = resolveTarget(${ref?.let(JSONObject::quote) ?: "null"}, ${selector?.let(JSONObject::quote) ?: "null"}, null, null);
        var tag = String(target.tagName || '').toLowerCase();
        var type = String(target.getAttribute('type') || '').toLowerCase();
        if (tag !== 'input' || type !== 'file') throw new Error('TARGET_NOT_FILE_INPUT');
        window.__nexoUploadChunks = window.__nexoUploadChunks || {};
        window.__nexoUploadChunks[${JSONObject.quote(uploadId)}] = [];
        return { upload_id: ${JSONObject.quote(uploadId)}, ready: true };
    """.trimIndent()

    /** Appends one base64-encoded binary chunk into the staged upload buffer. */
    fun appendUploadChunk(uploadId: String, base64Chunk: String): String = """
        var store = window.__nexoUploadChunks;
        var chunks = store && store[${JSONObject.quote(uploadId)}];
        if (!chunks) throw new Error('UPLOAD_BUFFER_MISSING');
        var bin = atob(${JSONObject.quote(base64Chunk)});
        var bytes = new Uint8Array(bin.length);
        for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
        // Blob parts let Chromium spool large uploads outside the JS heap.
        bytes = new Blob([bytes]);
        chunks.push(bytes);
        return { upload_id: ${JSONObject.quote(uploadId)}, chunk_bytes: bytes.size, chunk_count: chunks.length };
    """.trimIndent()

    /** Assembles staged chunks into a `File` via `DataTransfer` and clears the temporary JS buffer. */
    fun commitChunkedUpload(
        uploadId: String,
        selector: String?,
        fileName: String,
        mimeType: String,
        ref: String? = null,
    ): String = """
        var id = ${JSONObject.quote(uploadId)};
        var store = window.__nexoUploadChunks;
        var chunks = store && store[id];
        try {
          if (!chunks || !chunks.length) throw new Error('UPLOAD_BUFFER_MISSING');
          var target = resolveTarget(${ref?.let(JSONObject::quote) ?: "null"}, ${selector?.let(JSONObject::quote) ?: "null"}, null, null);
          var tag = String(target.tagName || '').toLowerCase();
          var type = String(target.getAttribute('type') || '').toLowerCase();
          if (tag !== 'input' || type !== 'file') throw new Error('TARGET_NOT_FILE_INPUT');
          var file = new File(chunks, ${JSONObject.quote(fileName)}, { type: ${JSONObject.quote(mimeType)} });
          var dt = new DataTransfer(); dt.items.add(file); target.files = dt.files;
          target.dispatchEvent(new Event('input', { bubbles: true }));
          target.dispatchEvent(new Event('change', { bubbles: true }));
          return { ref: getSomRef(target), selector: selectorFor(target), file_name: file.name, mime_type: file.type, size_bytes: file.size, file_count: target.files ? target.files.length : 0 };
        } finally {
          if (store) delete store[id];
        }
    """.trimIndent()

    /** Clears an aborted chunked upload buffer from `window`. */
    fun abortChunkedUpload(uploadId: String): String = """
        if (window.__nexoUploadChunks) delete window.__nexoUploadChunks[${JSONObject.quote(uploadId)}];
        return { aborted: true };
    """.trimIndent()
}
