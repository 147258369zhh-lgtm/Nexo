package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.tool.ToolPreconditionException
import io.github.zhh_lgtm.nexo.kernel.api.PluginThemeTokens
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

interface Plugin2InspectionSources {
    val store: Plugin2Store
    val storageEngine: MiniAppStorageEngine
    val permissionStore: MiniAppPermissionStore
}

data class Plugin2InspectTarget(
    val pluginId: String,
    val rootDir: File,
    val pagePath: String,
    val spaFallback: Boolean,
    val fallbackEntry: String,
    val previewMode: String,
    val record: Plugin2Record?,
    val safeMode: Boolean,
    val manifest: Plugin2Manifest? = record?.manifest,
)

object Plugin2InspectPolicy {
    fun resolveTarget(
        store: Plugin2Store,
        pluginId: String,
        rawPath: String,
        requestedPage: String,
    ): Plugin2InspectTarget {
        val safeMode = store.isSafeMode()
        val record = pluginId.takeIf(String::isNotBlank)?.let(store::findRecord)
        val rootDir: File
        val manifest: Plugin2Manifest?
        val previewMode: String
        if (rawPath.isNotBlank()) {
            val direct = File(rawPath)
            val underDev = File(store.devRoot, rawPath)
            val resolvedDir = when {
                direct.isDirectory -> direct
                underDev.isDirectory -> underDev
                else -> throw ToolPreconditionException("PLUGIN2_DIR_NOT_FOUND", "找不到插件目录：$rawPath")
            }
            val report = Plugin2Validator.validateDirectory(resolvedDir, store.devRoot)
            manifest = report.manifest
            rootDir = resolvedDir.canonicalFile
            previewMode = "draft_readonly"
        } else if (record != null) {
            rootDir = File(record.installDir).canonicalFile
            manifest = record.manifest
            previewMode = if (record.isOperational(safeMode)) "installed_readonly" else "installed_unapproved_readonly"
        } else if (pluginId.isNotBlank()) {
            val draftDir = File(store.devRoot, pluginId.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            if (!draftDir.isDirectory) {
                throw ToolPreconditionException("PLUGIN2_NOT_FOUND", "未安装且未找到开发目录：$pluginId")
            }
            val report = Plugin2Validator.validateDirectory(draftDir, store.devRoot)
            manifest = report.manifest
            rootDir = draftDir.canonicalFile
            previewMode = "draft_readonly"
        } else {
            throw IllegalArgumentException("inspect 需要提供 plugin_id 或 path")
        }

        val entryPage = requestedPage.trim().trimStart('/').ifBlank {
            manifest?.primaryEntryPage() ?: "pages/index.html"
        }
        if (entryPage.contains("..") || entryPage.contains('\\') || entryPage.any(Char::isISOControl)) {
            throw ToolPreconditionException("INVALID_ARGUMENT", "page_path 非法：$entryPage")
        }
        val targetFile = File(rootDir, entryPage).canonicalFile
        if (targetFile == rootDir || !targetFile.toPath().startsWith(rootDir.toPath()) || !targetFile.isFile) {
            throw ToolPreconditionException("PLUGIN2_PAGE_NOT_FOUND", "找不到插件页面：$entryPage")
        }
        return Plugin2InspectTarget(
            pluginId = manifest?.id ?: pluginId.ifBlank { rootDir.name },
            rootDir = rootDir,
            pagePath = entryPage,
            spaFallback = manifest?.miniApp?.spaFallback == true,
            fallbackEntry = manifest?.miniApp?.entry ?: entryPage,
            previewMode = previewMode,
            record = record,
            safeMode = safeMode,
            manifest = manifest,
        )
    }

    /**
     * Strictly read-only inspect-mode bridge handler so Mini Apps calling `nexo.app.info()`,
     * `nexo.storage.get()`, `nexo.db.query()`, `nexo.preferences.get()` on boot can render their
     * UI cleanly during `plugin inspect` without any state mutations or external side effects.
     */
    fun handleReadOnlyBridgeRequest(
        target: Plugin2InspectTarget,
        manager: Plugin2InspectionSources,
        themeTokens: PluginThemeTokens,
        origin: String,
        request: Plugin2PageRequest,
    ): JSONObject {
        val manifest = target.manifest
        val params = request.params
        val result: Any? = when (request.method) {
            "app.info" -> JSONObject()
                .put("id", target.pluginId)
                .put("name", manifest?.name?.resolve() ?: target.pluginId)
                .put("version", manifest?.version ?: "1.0.0")
                .put("appType", manifest?.appType ?: "mini_app")
                .put("displayMode", manifest?.miniApp?.displayMode ?: "immersive")
                .put("category", manifest?.miniApp?.category.orEmpty())
                .put("schemaVersion", manifest?.miniApp?.schemaVersion ?: 1)
                .put("dbBytes", 0)
                .put("kvCount", 0)
                .put("inspectMode", true)
                .put("allowedDomains", JSONArray(manifest?.network?.allowedDomains.orEmpty()))
                .put("permissions", JSONArray(manifest?.declaredPermissions().orEmpty()))
            "ui.getContext" -> JSONObject()
                .put("pluginId", target.pluginId)
                .put("version", manifest?.version ?: "1.0.0")
                .put("name", manifest?.name?.resolve() ?: target.pluginId)
                .put("dark", themeTokens.isDark)
                .put("skin", themeTokens.skin.wireValue)
                .put("displayMode", manifest?.miniApp?.displayMode ?: "immersive")
                .put("safeTop", if (manifest?.miniApp?.displayMode == "immersive") 48 else 0)
                .put("safeBottom", 0)
                .put("origin", origin)
                .put("inspectMode", true)
            "storage.get" -> {
                val key = params.optString("key")
                val value = target.record?.let { runCatching { manager.storageEngine.kvGet(it.id, key) }.getOrNull() }
                JSONObject().put("value", value ?: JSONObject.NULL)
            }
            "storage.keys" -> {
                val prefix = params.optString("prefix", "")
                val keys = target.record?.let { runCatching { manager.storageEngine.kvKeys(it.id, prefix) }.getOrNull() }
                    .orEmpty()
                JSONObject().put("keys", JSONArray(keys))
            }
            "db.query" -> {
                val sql = params.optString("sql").trim()
                val argsArr = params.optJSONArray("args") ?: JSONArray()
                val args = (0 until argsArr.length()).map { i -> if (argsArr.isNull(i)) "" else argsArr.opt(i).toString() }
                val rows = if (target.record != null && isReadOnlySql(sql)) {
                    runCatching { manager.storageEngine.dbQuery(target.record.id, sql, args) }.getOrNull() ?: JSONArray()
                } else JSONArray()
                JSONObject().put("rows", rows)
            }
            "db.schemaVersion" -> {
                val ver = target.record?.let { runCatching { manager.storageEngine.dbSchemaVersion(it.id) }.getOrNull() }
                    ?: (manifest?.miniApp?.schemaVersion ?: 1)
                JSONObject().put("version", ver)
            }
            "db.migrate" -> JSONObject()
                .put("migrated", false)
                .put("version", manifest?.miniApp?.schemaVersion ?: 1)
                .put("inspectReadOnly", true)
            "preferences.all" -> buildInspectPreferences(target, manager)
            "preferences.get" -> buildInspectPreferences(target, manager).opt(params.optString("key")) ?: JSONObject.NULL
            "permissions.list" -> {
                val arr = JSONArray()
                target.record?.let { rec ->
                    manager.permissionStore.listStates(rec).forEach { st ->
                        arr.put(
                            JSONObject()
                                .put("capability", st.capability)
                                .put("label", st.label)
                                .put("granted", st.granted),
                        )
                    }
                }
                JSONObject().put("permissions", arr)
            }
            "permissions.check" -> {
                val cap = params.optString("capability").trim()
                val declared = manifest?.declaredPermissions()?.contains(cap) == true
                val granted = target.record?.let { manager.permissionStore.isGranted(it, cap) } ?: false
                JSONObject().put("capability", cap).put("declared", declared).put("granted", granted)
                    .put("available", false).put("reason", "PLUGIN2_INSPECT_READONLY")
            }
            "fs.read" -> JSONObject().put("content", "").put("exists", false)
            "fs.exists" -> false
            "fs.list" -> JSONArray()
            "models.list" -> JSONObject().put("available", false).put("models", JSONArray())
            "tools.list" -> JSONObject().put("tools", JSONArray())
            "log", "ui.toast", "ui.setResult" -> JSONObject().put("ok", true)
            else -> return JSONObject()
                .put("id", request.id)
                .put("ok", false)
                .put("code", "PLUGIN2_INSPECT_READONLY")
                .put("error", "PLUGIN2_INSPECT_READONLY:${request.method}")
        }
        val payloadJson = when (result) {
            is JSONObject -> result.toString()
            is JSONArray -> result.toString()
            null, JSONObject.NULL -> "null"
            is Boolean, is Number -> result.toString()
            else -> JSONObject.quote(result.toString())
        }
        return JSONObject()
            .put("id", request.id)
            .put("ok", true)
            .put("payloadJson", payloadJson)
    }

    private fun isReadOnlySql(sql: String): Boolean {
        val head = sql.trimStart().lowercase()
        return head.startsWith("select ") || head.startsWith("with ") || head.startsWith("pragma ") || head.startsWith("explain ")
    }

    private fun buildInspectPreferences(target: Plugin2InspectTarget, manager: Plugin2InspectionSources): JSONObject {
        val manifest = target.manifest ?: return JSONObject()
        if (target.record != null) {
            return runCatching { manager.store.preferences().getAll(target.record.id, manifest) }
                .getOrElse { JSONObject() }
        }
        val defaults = JSONObject()
        manifest.contributes.preferences.forEach { pref ->
            if (pref.type != "password" && pref.defaultValue != null) {
                defaults.put(pref.key, pref.defaultValue)
            }
        }
        return defaults
    }

    internal fun errorCollectorBootstrapScript(): String = """
        (function() {
          if (window.__nexoInspectErrorsInstalled) return;
          window.__nexoInspectErrorsInstalled = true;
          window.__nexoInspectErrors = window.__nexoInspectErrors || [];
          window.addEventListener('error', function(ev) {
            try {
              if (window.__nexoInspectErrors.length < 24) {
                window.__nexoInspectErrors.push({
                  level: 'ERROR',
                  source: String((ev && ev.filename) || 'window.onerror').slice(0, 160),
                  line: Number((ev && ev.lineno) || 0),
                  message: String((ev && ev.message) || 'Uncaught error').slice(0, 400)
                });
              }
            } catch (_) {}
          });
          window.addEventListener('unhandledrejection', function(ev) {
            try {
              if (window.__nexoInspectErrors.length < 24) {
                var r = ev && ev.reason;
                window.__nexoInspectErrors.push({
                  level: 'ERROR',
                  source: 'unhandledrejection',
                  line: 0,
                  message: String((r && r.message) || r || 'Unhandled promise rejection').slice(0, 400)
                });
              }
            } catch (_) {}
          });
        })();
    """.trimIndent()

    internal fun domSummaryScript(): String = """
        (function() {
          try {
            var docEl = document.documentElement;
            var body = document.body;
            var text = (body ? (body.innerText || body.textContent || '') : '')
              .replace(/\s+/g, ' ').trim();
            var interactive = document.querySelectorAll('button,a[href],input,select,textarea,[role="button"]');
            var samples = [];
            for (var i = 0; i < interactive.length && samples.length < 15; i++) {
              var el = interactive[i];
              var label = (el.innerText || el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.tagName).replace(/\s+/g, ' ').trim().slice(0, 60);
              if (label) samples.push(el.tagName.toLowerCase() + ':' + label);
            }
            var scrollW = Math.max(body ? body.scrollWidth : 0, docEl ? docEl.scrollWidth : 0);
            var clientW = docEl ? docEl.clientWidth : window.innerWidth;
            var scrollH = Math.max(body ? body.scrollHeight : 0, docEl ? docEl.scrollHeight : 0);
            return JSON.stringify({
              title: String(document.title || '').slice(0, 120),
              ready_state: String(document.readyState || ''),
              text_length: text.length,
              text_preview: text.slice(0, 1200),
              interactive_count: interactive.length,
              interactive_samples: samples,
              viewport_width: clientW,
              viewport_height: docEl ? docEl.clientHeight : window.innerHeight,
              content_width: scrollW,
              content_height: scrollH,
              horizontal_overflow: scrollW > clientW + 2,
              empty_body: text.length === 0 && (!body || body.children.length === 0),
              runtime_errors: Array.isArray(window.__nexoInspectErrors) ? window.__nexoInspectErrors : []
            });
          } catch (e) {
            return JSON.stringify({ dom_error: String(e && e.message || e) });
          }
        })()
    """.trimIndent()
}
