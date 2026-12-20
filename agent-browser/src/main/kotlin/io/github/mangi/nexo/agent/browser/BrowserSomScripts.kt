package io.github.mangi.nexo.agent.browser

import org.json.JSONObject

/**
 * Set-of-Marks (SoM) numeric element refs (`e1..e80`), open Shadow DOM piercing,
 * same-origin `<iframe>` switching, visual overlay annotation, and `blob:` read script.
 *
 * IMPORTANT: [SOM_PREAMBLE] is injected into [BrowserDomScripts.wrap], so it MUST NEVER
 * reference `innerText` or `textContent` (enforced by [BrowserDomScriptsTest]).
 */
internal object BrowserSomScripts {
    const val MAX_SOM_REFS = 80

    val SOM_PREAMBLE: String = """
        function shadowHostOf(node) {
          if (!node) return null;
          if (node.parentElement) return node.parentElement;
          try {
            var root = node.getRootNode && node.getRootNode();
            if (root && root.host) return root.host;
          } catch (_) {}
          return null;
        }
        function activeDoc() {
          var frameEl = window.__nexoActiveFrameElement;
          if (frameEl) {
            if (!frameEl.isConnected) {
              window.__nexoActiveFrameElement = null;
              window.__nexoActiveFrame = null;
              throw new Error('FRAME_UNAVAILABLE');
            }
            try {
              var fdoc = frameEl.contentDocument;
              if (fdoc) return fdoc;
            } catch (_) {
              throw new Error('FRAME_CROSS_ORIGIN');
            }
            throw new Error('FRAME_UNAVAILABLE');
          }
          return document;
        }
        function activeWin() {
          var doc = activeDoc();
          return (doc && doc.defaultView) || window;
        }
        function collectOpenShadowRoots(root, maxRoots, deadline) {
          var roots = [];
          if (!root) return roots;
          var queue = [root];
          var visited = 0;
          var limit = maxRoots || 120;
          while (queue.length && roots.length < limit && visited < 4000) {
            if (visited % 64 === 0 && deadline && Date.now() > deadline) break;
            var cur = queue.shift();
            if (!cur || !cur.querySelectorAll) continue;
            var all = cur.querySelectorAll('*');
            for (var i = 0; i < all.length && visited < 4000; i++) {
              visited++;
              var el = all[i];
              if (el.shadowRoot && roots.length < limit) {
                roots.push(el.shadowRoot);
                queue.push(el.shadowRoot);
              }
            }
          }
          return roots;
        }
        function pierceQuerySelector(root, selector) {
          if (!root || !selector) return null;
          try {
            var direct = root.querySelector(selector);
            if (direct) return direct;
          } catch (err) { throw err; }
          var deadline = Date.now() + 250;
          var shadows = collectOpenShadowRoots(root, 120, deadline);
          for (var i = 0; i < shadows.length; i++) {
            try {
              var hit = shadows[i].querySelector(selector);
              if (hit) return hit;
            } catch (_) {}
          }
          return null;
        }
        function pierceQuerySelectorAll(root, selector, maxResults) {
          var cap = maxResults || 3000;
          var out = [];
          var seen = new Set();
          if (!root || !selector) return out;
          function addMatches(container) {
            var list;
            try { list = container.querySelectorAll(selector); } catch (err) {
              if (container === root) throw err;
              return;
            }
            for (var i = 0; i < list.length && out.length < cap; i++) {
              var item = list[i];
              if (!seen.has(item)) {
                seen.add(item);
                out.push(item);
              }
            }
          }
          addMatches(root);
          if (out.length < cap) {
            var shadows = collectOpenShadowRoots(root, 120, Date.now() + 300);
            for (var s = 0; s < shadows.length && out.length < cap; s++) {
              addMatches(shadows[s]);
            }
          }
          return out;
        }
        function elementFromPointDeep(doc, x, y) {
          var curDoc = doc || document;
          var el = curDoc.elementFromPoint ? curDoc.elementFromPoint(x, y) : null;
          var depth = 0;
          while (el && el.shadowRoot && el.shadowRoot.elementFromPoint && depth < 12) {
            var inner = el.shadowRoot.elementFromPoint(x, y);
            if (!inner || inner === el) break;
            el = inner;
            depth++;
          }
          return el;
        }
        function normalizeRef(raw) {
          if (!raw) return null;
          var cleaned = String(raw).trim().replace(/^\[|\]$/g, '').toLowerCase();
          return /^e[1-9][0-9]*$/.test(cleaned) ? cleaned : null;
        }
        function resetSomRefs() {
          window.__nexoRefs = {};
          window.__nexoRefReverse = typeof WeakMap === 'function' ? new WeakMap() : null;
          window.__nexoRefSeq = 0;
        }
        function ensureSomRefs() {
          if (!window.__nexoRefs) resetSomRefs();
        }
        function getSomRef(element) {
          if (!element) return null;
          ensureSomRefs();
          if (window.__nexoRefReverse && window.__nexoRefReverse.has(element)) {
            return window.__nexoRefReverse.get(element);
          }
          return null;
        }
        function assignSomRef(element) {
          if (!element) return null;
          ensureSomRefs();
          var existing = getSomRef(element);
          if (existing && window.__nexoRefs[existing] === element) return existing;
          var next = (window.__nexoRefSeq || 0) + 1;
          if (next > $MAX_SOM_REFS) return null;
          window.__nexoRefSeq = next;
          var key = 'e' + next;
          window.__nexoRefs[key] = element;
          if (window.__nexoRefReverse) {
            try { window.__nexoRefReverse.set(element, key); } catch (_) {}
          }
          return key;
        }
        function lookupSomRef(ref) {
          var key = normalizeRef(ref);
          if (!key || !window.__nexoRefs) return null;
          var el = window.__nexoRefs[key];
          if (!el || !el.isConnected) return null;
          return el;
        }
        function isInteractiveEl(el) {
          if (!el || el.nodeType !== Node.ELEMENT_NODE) return false;
          var tag = String(el.tagName || '').toLowerCase();
          if (tag === 'a' && el.hasAttribute('href')) return true;
          if (['button','input','textarea','select','summary'].includes(tag)) return true;
          var role = String(el.getAttribute('role') || '').toLowerCase();
          if (['button','link','tab','menuitem','checkbox','radio','switch','textbox','combobox','option'].includes(role)) return true;
          if (el.isContentEditable) return true;
          var tabIdx = el.getAttribute('tabindex');
          if (tabIdx !== null && tabIdx !== '-1') return true;
          return el.hasAttribute('onclick');
        }
    """.trimIndent()

    fun showSomOverlays(): String = """
        var doc = activeDoc();
        var win = activeWin();
        var existingOverlay = doc.getElementById('__nexo_som_overlay');
        if (existingOverlay && existingOverlay.parentNode) existingOverlay.parentNode.removeChild(existingOverlay);
        ensureSomRefs();
        var refs = window.__nexoRefs || {};
        var keys = Object.keys(refs).filter(function(k) { return refs[k] && refs[k].isConnected && visible(refs[k]); });
        if (!keys.length) {
          resetSomRefs();
          var query = 'a[href],button,input,textarea,select,summary,[role="button"],[role="link"],[role="tab"],[role="menuitem"],[role="checkbox"],[role="radio"],[role="switch"],[contenteditable="true"],[tabindex]:not([tabindex="-1"])';
          var found = pierceQuerySelectorAll(doc, query, 1200);
          for (var i = 0; i < found.length; i++) {
            if (!visible(found[i])) continue;
            var assigned = assignSomRef(found[i]);
            if (!assigned) break;
          }
          refs = window.__nexoRefs || {};
          keys = Object.keys(refs);
        }
        var vw = win.innerWidth || 0;
        var vh = win.innerHeight || 0;
        var host = doc.createElement('div');
        host.id = '__nexo_som_overlay';
        host.setAttribute('data-nexo-overlay', 'true');
        host.style.cssText = 'position:fixed;left:0;top:0;width:100%;height:100%;pointer-events:none;z-index:2147483647;overflow:hidden;';
        var annotated = [];
        for (var k = 0; k < keys.length && annotated.length < $MAX_SOM_REFS; k++) {
          var refKey = keys[k];
          var el = refs[refKey];
          if (!el || !el.isConnected || !visible(el)) continue;
          var r = el.getBoundingClientRect();
          if (r.width <= 0 || r.height <= 0 || r.bottom <= 0 || r.right <= 0 || r.top >= vh || r.left >= vw) continue;
          var box = doc.createElement('div');
          box.style.cssText = 'position:fixed;box-sizing:border-box;pointer-events:none;border:2px solid #FF3B30;border-radius:3px;left:' + Math.round(r.left) + 'px;top:' + Math.round(r.top) + 'px;width:' + Math.round(r.width) + 'px;height:' + Math.round(r.height) + 'px;';
          var badge = doc.createElement('span');
          badge.style.cssText = 'position:absolute;left:0;top:0;transform:translateY(-2px);background:#FFD60A;color:#000000;font:700 11px/1.2 monospace;padding:1px 3px;border:1px solid #000000;border-radius:2px;white-space:nowrap;';
          badge.appendChild(doc.createTextNode('[' + refKey + ']'));
          box.appendChild(badge);
          host.appendChild(box);
          annotated.push(refKey);
        }
        (doc.body || doc.documentElement).appendChild(host);
        return { annotated_count: annotated.length, refs: annotated };
    """.trimIndent()

    fun hideSomOverlays(): String = """
        var removed = 0;
        var mainOv = document.getElementById('__nexo_som_overlay');
        if (mainOv && mainOv.parentNode) { mainOv.parentNode.removeChild(mainOv); removed++; }
        try {
          var fdoc = window.__nexoActiveFrameElement && window.__nexoActiveFrameElement.contentDocument;
          var fOv = fdoc && fdoc.getElementById('__nexo_som_overlay');
          if (fOv && fOv.parentNode) { fOv.parentNode.removeChild(fOv); removed++; }
        } catch (_) {}
        return { removed: removed };
    """.trimIndent()

    fun listFrames(): String = """
        var frames = pierceQuerySelectorAll(document, 'iframe,frame', 60);
        var activeEl = window.__nexoActiveFrameElement || null;
        var out = [];
        for (var i = 0; i < frames.length && i < 40; i++) {
          var f = frames[i];
          var rect = f.getBoundingClientRect();
          var sameOrigin = false;
          var frameUrl = null;
          var frameTitle = null;
          try {
            var fdoc = f.contentDocument;
            if (fdoc) {
              sameOrigin = true;
              frameUrl = boundedString(fdoc.location ? fdoc.location.href : '', MAX_URL_CHARS) || null;
              frameTitle = cleanInline(fdoc.title, 120) || null;
            }
          } catch (_) {
            sameOrigin = false;
          }
          out.push({
            index: i,
            name: cleanInline(f.getAttribute('name'), 80) || null,
            id: cleanInline(f.id, 80) || null,
            src: absoluteUrl(f.getAttribute('src')) || cleanInline(f.getAttribute('src'), MAX_URL_CHARS) || null,
            url: frameUrl,
            title: frameTitle,
            same_origin: sameOrigin,
            accessible: sameOrigin,
            active: f === activeEl,
            visible: visible(f),
            bounds: { x: Math.round(rect.left), y: Math.round(rect.top), width: Math.round(rect.width), height: Math.round(rect.height) }
          });
        }
        return {
          active_frame: window.__nexoActiveFrame ? window.__nexoActiveFrame.label : 'top',
          frame_count: out.length,
          frames: out
        };
    """.trimIndent()

    fun switchFrame(frameTarget: String): String {
        val targetLit = JSONObject.quote(frameTarget.trim())
        return """
            var raw = $targetLit;
            var lower = raw.toLowerCase();
            if (!raw || lower === 'top' || lower === 'main' || lower === 'root') {
              window.__nexoActiveFrameElement = null;
              window.__nexoActiveFrame = null;
              resetSomRefs();
              return { active_frame: 'top', same_origin: true, url: boundedString(location.href, MAX_URL_CHARS), title: cleanInline(document.title, 160) };
            }
            var frames = pierceQuerySelectorAll(document, 'iframe,frame', 60);
            var matched = null;
            var matchedIndex = -1;
            if (/^[0-9]+$/.test(raw)) {
              var idx = Number(raw);
              if (idx >= 0 && idx < frames.length) { matched = frames[idx]; matchedIndex = idx; }
            }
            if (!matched) {
              for (var i = 0; i < frames.length; i++) {
                var f = frames[i];
                var fname = String(f.getAttribute('name') || '');
                var fid = String(f.id || '');
                var fsrc = String(f.getAttribute('src') || '');
                if (fname === raw || fid === raw || (fsrc && fsrc.toLowerCase().indexOf(lower) >= 0)) {
                  matched = f; matchedIndex = i; break;
                }
              }
            }
            if (!matched) throw new Error('FRAME_NOT_FOUND');
            var fdoc = null;
            try { fdoc = matched.contentDocument; } catch (_) { throw new Error('FRAME_CROSS_ORIGIN'); }
            if (!fdoc) throw new Error('FRAME_CROSS_ORIGIN');
            var label = 'frame[' + matchedIndex + ']' + (matched.name ? ':' + matched.name : '');
            window.__nexoActiveFrameElement = matched;
            window.__nexoActiveFrame = { index: matchedIndex, name: matched.name || null, id: matched.id || null, src: matched.getAttribute('src') || null, label: label };
            resetSomRefs();
            return {
              active_frame: label,
              frame_index: matchedIndex,
              name: cleanInline(matched.getAttribute('name'), 80) || null,
              src: absoluteUrl(matched.getAttribute('src')) || null,
              url: boundedString(fdoc.location ? fdoc.location.href : '', MAX_URL_CHARS),
              title: cleanInline(fdoc.title, 160),
              same_origin: true
            };
        """.trimIndent()
    }

    /** Standalone IIFE that reads a page-origin `blob:` URL via fetch+FileReader and delivers base64 to Kotlin's one-shot bridge. */
    fun readBlobToBridgeScript(
        reqId: String,
        blobUrl: String,
        maxBytes: Long,
    ): String = """
        (function() {
          var reqId = ${JSONObject.quote(reqId)};
          var blobUrl = ${JSONObject.quote(blobUrl)};
          var maxBytes = $maxBytes;
          function fail(reason) {
            try { if (window.__nexoBlobBridge) window.__nexoBlobBridge.fail(reqId, String(reason || 'BLOB_READ_FAILED')); } catch (_) {}
          }
          if (!window.__nexoBlobBridge) return;
          fetch(blobUrl).then(function(resp) {
            if (!resp.ok) throw new Error('HTTP_' + resp.status);
            return resp.blob();
          }).then(function(blob) {
            if (!blob || blob.size <= 0) throw new Error('BLOB_EMPTY');
            if (blob.size > maxBytes) throw new Error('DOWNLOAD_TOO_LARGE');
            var chunkBytes = 768 * 1024;
            var offset = 0;
            function sendNext() {
              var reader = new FileReader();
              reader.onload = function() {
                try {
                  var dataUrl = String(reader.result || '');
                  var comma = dataUrl.indexOf(',');
                  var b64 = comma >= 0 ? dataUrl.slice(comma + 1) : dataUrl;
                  offset += chunkBytes;
                  if (!window.__nexoBlobBridge.deliverChunk(reqId, b64, offset >= blob.size)) return;
                  if (offset < blob.size) sendNext();
                } catch (err) { fail(err && err.message ? err.message : 'BLOB_DELIVER_ERROR'); }
              };
              reader.onerror = function() { fail('BLOB_READ_ERROR'); };
              reader.readAsDataURL(blob.slice(offset, Math.min(offset + chunkBytes, blob.size)));
            }
            sendNext();
          }).catch(function(err) { fail(err && err.message ? err.message : 'BLOB_FETCH_ERROR'); });
        })();
    """.trimIndent()
}
