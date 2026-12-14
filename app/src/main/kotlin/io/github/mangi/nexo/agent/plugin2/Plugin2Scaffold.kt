package io.github.mangi.nexo.agent.plugin2

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Generates clean starter Plugin 2.0 projects in `dev/<dirName>/` so Nexo Agent or developers can
 * bootstrap working UI apps, inline tool cards, style mods, or gateways in a single turn.
 */
internal object Plugin2Scaffold {
    val TEMPLATES = setOf(
        "mini-app", "live-space", "tool-only", "python-tool", "node-tool",
        "ui-app", "tool-card", "style-mod", "provider-gateway", "hybrid",
    )

    fun create(
        targetDir: File,
        pluginId: String,
        title: String,
        template: String = "ui-app",
    ): File {
        for ((path, body) in render(pluginId, title, template)) {
            File(targetDir, path).apply { parentFile?.mkdirs() }.writeText(body, Charsets.UTF_8)
        }
        return targetDir
    }

    private const val TITLE_SLOT = "__nexo_starter_title__"
    private const val PUBLISHER_SLOT = "__nexo_starter_publisher__"
    private const val PLUGIN_SLOT = "nexo_plugin"
    private val sampleMetadata = setOf("id", "name", "version", "publisher", "repository", "description", "license", "icon")
    private val dynamicSlots = listOf(TITLE_SLOT, PUBLISHER_SLOT, PLUGIN_SLOT)
    private val references by lazy {
        TEMPLATES.map { render("$PUBLISHER_SLOT.$PLUGIN_SLOT", TITLE_SLOT, it) }
    }

    /** Recognizes generated sample behavior even when identity or display metadata is edited. */
    fun isStarterOnly(directory: File): Boolean = starterMismatchPaths(directory).isEmpty()

    internal fun starterMismatchPaths(directory: File): List<String> {
        val root = directory.canonicalFile
        val actualManifest = projectText(root, "plugin.json", 128 * 1024)
            ?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            ?: return listOf("plugin.json")
        val behavior = JsonObject(actualManifest.filterKeys { it !in sampleMetadata })
        val attempts = references.map { reference ->
            val mismatches = mutableListOf<String>()
            val expected = runCatching { Json.parseToJsonElement(reference.getValue("plugin.json")) as? JsonObject }.getOrNull()
            if (expected == null) {
                mismatches += "plugin.json"
            } else {
                val expectedBehavior = JsonObject(expected.filterKeys { it !in sampleMetadata })
                firstTemplateJsonMismatch(expectedBehavior, behavior)?.let { mismatches += "plugin.json:$it" }
            }
            reference.filterKeys { it != "plugin.json" }.forEach { (path, expectedBody) ->
                val actual = projectText(root, path, (expectedBody.length + 1024) * 4)
                val matches = actual?.let {
                    if (path.endsWith(".json")) {
                        val expectedJson = runCatching { Json.parseToJsonElement(expectedBody) }.getOrNull()
                        val actualJson = runCatching { Json.parseToJsonElement(it) }.getOrNull()
                        expectedJson != null && actualJson != null && matchesTemplateJson(expectedJson, actualJson)
                    } else matchesTemplateText(expectedBody, it)
                } ?: false
                if (!matches) mismatches += path
            }
            mismatches
        }
        return attempts.minByOrNull { it.size }.orEmpty()
    }

    private fun firstTemplateJsonMismatch(expected: JsonElement, actual: JsonElement, path: String = "$"): String? {
        if (expected is JsonObject && actual is JsonObject) {
            if (expected.keys != actual.keys) return "$path.keys"
            for (key in expected.keys) firstTemplateJsonMismatch(expected.getValue(key), actual.getValue(key), "$path.$key")
                ?.let { return it }
            return null
        }
        if (expected is JsonArray && actual is JsonArray) {
            if (expected.size != actual.size) return "$path.length"
            for (index in expected.indices) firstTemplateJsonMismatch(expected[index], actual[index], "$path[$index]")
                ?.let { return it }
            return null
        }
        val matches = if (expected is JsonPrimitive && expected.isString && actual is JsonPrimitive && actual.isString) {
            matchesTemplateText(expected.content, actual.content)
        } else expected == actual
        return if (matches) null else path
    }

    private fun matchesTemplateJson(expected: JsonElement, actual: JsonElement): Boolean = when {
        expected is JsonObject && actual is JsonObject -> expected.keys == actual.keys &&
            expected.keys.all { matchesTemplateJson(expected.getValue(it), actual.getValue(it)) }
        expected is JsonArray && actual is JsonArray -> expected.size == actual.size &&
            expected.indices.all { matchesTemplateJson(expected[it], actual[it]) }
        expected is JsonPrimitive && expected.isString && actual is JsonPrimitive && actual.isString ->
            matchesTemplateText(expected.content, actual.content)
        else -> expected == actual
    }

    private fun matchesTemplateText(expected: String, actual: String): Boolean {
        val parts = Regex(dynamicSlots.joinToString("|") { Regex.escape(it) }).split(expected)
        val text = actual.replace("\r\n", "\n").trim()
        if (parts.size == 1) return expected.trim() == text
        val pattern = parts.joinToString(separator = "[^\\r\\n]{0,256}") { Regex.escape(it) }
        return Regex(pattern).matches(text)
    }

    private fun projectText(root: File, path: String, maxBytes: Int): String? {
        val file = File(root, path).canonicalFile
        return file.takeIf { it.toPath().startsWith(root.toPath()) && it.isFile && it.length() <= maxBytes }
            ?.readText(Charsets.UTF_8)
    }

    private fun render(id: String, title: String, template: String): Map<String, String> =
        buildMap {
            require(template in TEMPLATES) { "不支持的脚手架模板：$template（可选：${TEMPLATES.joinToString()}）" }
            val publisher = id.substringBefore('.').ifBlank { "nexo" }
            when (template) {
                "mini-app" -> writeMiniApp(id, publisher, title)
                "live-space" -> writeLiveSpace(id, publisher, title)
                "tool-only" -> writeToolOnly(id, publisher, title)
                "python-tool" -> writePythonTool(id, publisher, title)
                "node-tool" -> writeNodeTool(id, publisher, title)
                "style-mod" -> writeStyleMod(id, publisher, title)
                "provider-gateway" -> writeProviderGateway(id, publisher, title)
                else -> writeUiAppOrHybrid(id, publisher, title, includeAll = template == "hybrid")
            }
        }

    private fun MutableMap<String, String>.writeMiniApp(id: String, publisher: String, title: String) {
        put(
            "plugin.json",
            """
            {
              "manifestVersion": 1,
              "id": "$id",
              "appType": "mini_app",
              "name": { "zh-CN": "$title", "default": "$title" },
              "version": "1.0.0",
              "publisher": "$publisher",
              "repository": "https://github.com/$publisher/${id.substringAfter('.')}",
              "description": { "zh-CN": "$title —— 独立运行的全屏自定义 Mini App" },
              "license": "MIT",
              "icon": "apps",
              "engines": { "pluginApi": "^1.0.0" },
              "miniApp": {
                "entry": "pages/index.html",
                "displayMode": "immersive",
                "accentColor": "#2563EB",
                "category": "效率工具",
                "spaFallback": true,
                "schemaVersion": 1,
                "permissions": ["storage", "files.private", "notify"]
              },
              "contributes": {}
            }
            """.trimIndent(),
        )
        put(
            "pages/index.html",
            """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover" />
              <title>$title</title>
              <link rel="stylesheet" href="/__nexo/theme.css" />
              <link rel="stylesheet" href="app.css" />
              <script src="/__nexo/nexo.js"></script>
            </head>
            <body>
              <main id="app" class="app-shell"></main>
              <script src="app.js"></script>
            </body>
            </html>
            """.trimIndent(),
        )
        put(
            "pages/app.css",
            """
            .app-shell {
              max-width: 720px;
              margin: 0 auto;
              min-height: 100vh;
              padding: calc(16px + var(--nexo-safe-top, 48px)) 16px calc(24px + var(--nexo-safe-bottom, 16px));
              display: flex;
              flex-direction: column;
              gap: 14px;
            }
            .hero-panel {
              padding: 20px;
              border-radius: var(--nexo-radius, 18px);
              background: var(--nexo-surface);
              border: var(--nexo-hairline, 0.5px) solid var(--nexo-border);
              box-shadow: var(--nexo-shadow);
            }
            .hero-badge {
              display: inline-block;
              padding: 3px 10px;
              border-radius: 999px;
              font-size: 11px;
              font-weight: 600;
              background: color-mix(in srgb, var(--nexo-accent, #2563eb) 14%, transparent);
              color: var(--nexo-accent, var(--nexo-primary));
              margin-bottom: 10px;
            }
            h1 { margin: 0 0 8px; font-size: 21px; font-weight: 700; letter-spacing: -0.015em; }
            p { margin: 0; color: var(--nexo-muted); font-size: 14px; line-height: 1.55; }
            """.trimIndent(),
        )
        put(
            "pages/app.js",
            """
            (function () {
              var root = document.getElementById('app');
              async function boot() {
                var info = await nexo.app.info();
                root.innerHTML = '<section class="hero-panel nexo-glass">' +
                  '<span class="hero-badge">Schema v' + info.schemaVersion + '</span>' +
                  '<h1>' + info.name + '</h1>' +
                  '<p>空白独立 Mini App 已就绪，自动跟随宿主亮暗与玻璃主题。请按业务需求构建界面并接入 nexo.db / nexo.storage / nexo.media / nexo.models。</p>' +
                  '</section>';
              }
              boot();
            })();
            """.trimIndent(),
        )
    }

    private fun MutableMap<String, String>.writeLiveSpace(id: String, publisher: String, title: String) {
        put(
            "plugin.json",
            """
            {
              "manifestVersion": 1,
              "id": "$id",
              "appType": "mini_app",
              "name": { "zh-CN": "$title", "default": "$title" },
              "version": "1.0.0",
              "publisher": "$publisher",
              "repository": "https://github.com/$publisher/${id.substringAfter('.')}",
              "description": { "zh-CN": "$title —— 常驻后端与定时刷新活体微应用" },
              "license": "MIT",
              "icon": "apps",
              "engines": { "pluginApi": "^1.0.0" },
              "runtime": { "type": "python", "entry": "backend/main.py", "resident": true },
              "requires": { "linuxProfiles": ["python"] },
              "watchers": [
                {
                  "id": "refresh",
                  "handler": "watchers.refresh",
                  "intervalMinutes": 30,
                  "event": "schedule",
                  "emitProposal": true,
                  "title": "$title 刷新"
                }
              ],
              "miniApp": {
                "entry": "pages/index.html",
                "displayMode": "immersive",
                "accentColor": "#2563EB",
                "category": "活体微应用",
                "spaFallback": true,
                "schemaVersion": 1,
                "permissions": ["storage", "files.private", "notify"]
              },
              "contributes": {}
            }
            """.trimIndent(),
        )
        put(
            "backend/main.py",
            """
            import json
            import sys
            import time

            def handle_ping(_args):
                return {"ok": True, "ts": int(time.time() * 1000)}

            def handle_refresh(_args):
                return {
                    "ok": True,
                    "changed": False,
                    "summary": "$title 待实现刷新逻辑",
                    "updatedAt": int(time.time() * 1000),
                }

            HANDLERS = {
                "plugin.ping": handle_ping,
                "watchers.refresh": handle_refresh,
            }

            def main():
                for line in sys.stdin:
                    line = line.strip()
                    if not line:
                        continue
                    req = json.loads(line)
                    rpc_id = req.get("id")
                    method = req.get("method")
                    params = req.get("params") or {}
                    handler_name = "plugin.ping" if method == "plugin.ping" else params.get("handler")
                    fn = HANDLERS.get(handler_name)
                    if fn is None:
                        print(json.dumps({"jsonrpc": "2.0", "id": rpc_id, "error": {"message": "HANDLER_NOT_FOUND"}}), flush=True)
                        continue
                    try:
                        out = fn(params.get("args") or {})
                        print(json.dumps({"jsonrpc": "2.0", "id": rpc_id, "result": out}, ensure_ascii=False), flush=True)
                    except Exception as exc:
                        print(json.dumps({"jsonrpc": "2.0", "id": rpc_id, "error": {"message": str(exc)}}, ensure_ascii=False), flush=True)

            if __name__ == "__main__":
                main()
            """.trimIndent(),
        )
        put(
            "pages/index.html",
            """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover" />
              <title>$title</title>
              <link rel="stylesheet" href="/__nexo/theme.css" />
              <link rel="stylesheet" href="app.css" />
              <script src="/__nexo/nexo.js"></script>
            </head>
            <body>
              <main id="app" class="app-shell"></main>
              <script src="app.js"></script>
            </body>
            </html>
            """.trimIndent(),
        )
        put(
            "pages/app.css",
            """
            .app-shell {
              max-width: 720px;
              margin: 0 auto;
              min-height: 100vh;
              padding: calc(16px + var(--nexo-safe-top, 48px)) 16px calc(24px + var(--nexo-safe-bottom, 16px));
            }
            .live-panel {
              padding: 20px;
              border-radius: var(--nexo-radius, 18px);
              background: var(--nexo-surface);
              border: var(--nexo-hairline, 0.5px) solid var(--nexo-border);
              box-shadow: var(--nexo-shadow);
            }
            h1 { margin: 0 0 8px; font-size: 21px; font-weight: 700; }
            p { margin: 0; color: var(--nexo-muted); font-size: 14px; }
            """.trimIndent(),
        )
        put(
            "pages/app.js",
            """
            (async function () {
              var info = await nexo.app.info();
              document.getElementById('app').innerHTML = '<section class="live-panel nexo-glass"><h1>' + info.name + '</h1><p id="status">常驻 Live Space 已就绪，自动适配宿主亮暗主题</p></section>';
            })();
            """.trimIndent(),
        )
    }

    private fun MutableMap<String, String>.writeToolOnly(id: String, publisher: String, title: String) {
        put(
            "plugin.json",
            """
            {
              "manifestVersion": 1,
              "id": "$id",
              "appType": "tool",
              "name": { "zh-CN": "$title", "default": "$title" },
              "version": "1.0.0",
              "publisher": "$publisher",
              "repository": "https://github.com/$publisher/${id.substringAfter('.')}",
              "description": { "zh-CN": "$title —— 无界面专业工具插件" },
              "license": "MIT",
              "icon": "build",
              "engines": { "pluginApi": "^1.0.0" },
              "runtime": { "type": "quickjs", "entry": "dist/main.js" },
              "contributes": {
                "tools": [
                  {
                    "id": "execute",
                    "title": { "zh-CN": "$title" },
                    "description": { "zh-CN": "执行 $title 的核心数据处理规则并返回结构化结果。" },
                    "inputSchema": "schemas/execute.input.json",
                    "handler": "tools.execute"
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        put(
            "schemas/execute.input.json",
            """
            {
              "type": "object",
              "properties": {
                "input": { "type": "string", "description": "待处理输入参数" }
              },
              "required": ["input"]
            }
            """.trimIndent(),
        )
        put(
            "dist/main.js",
            """
            // Headless Tool Plugin handler for $title
            const handlers = {
              'tools.execute': async (args, host) => {
                const raw = String((args && args.input) || '').trim();
                if (!raw) throw new Error('INPUT_REQUIRED');
                return {
                  text: '待实现真实处理逻辑：' + raw,
                  ok: true
                };
              }
            };
            """.trimIndent(),
        )
    }

    private fun MutableMap<String, String>.writePythonTool(id: String, publisher: String, title: String) {
        put(
            "plugin.json",
            """
            {
              "manifestVersion": 1,
              "id": "$id",
              "appType": "tool",
              "name": { "zh-CN": "$title", "default": "$title" },
              "version": "1.0.0",
              "publisher": "$publisher",
              "repository": "https://github.com/$publisher/${id.substringAfter('.')}",
              "description": { "zh-CN": "$title —— Ubuntu Python 3 JSON-RPC 工具插件" },
              "license": "MIT",
              "icon": "build",
              "engines": { "pluginApi": "^1.0.0" },
              "runtime": { "type": "python", "entry": "backend/main.py" },
              "contributes": {
                "tools": [
                  {
                    "id": "execute",
                    "title": { "zh-CN": "$title" },
                    "description": { "zh-CN": "在受控 Ubuntu Python 环境中执行 $title 并返回 JSON 结果。" },
                    "inputSchema": "schemas/execute.input.json",
                    "handler": "tools.execute"
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        put(
            "schemas/execute.input.json",
            """
            {
              "type": "object",
              "properties": {
                "input": { "type": "string", "description": "待处理输入参数" }
              },
              "required": ["input"]
            }
            """.trimIndent(),
        )
        put(
            "backend/main.py",
            """
            import json
            import sys

            def handle_execute(args):
                raw = str((args or {}).get("input", "")).strip()
                if not raw:
                    raise ValueError("INPUT_REQUIRED")
                return {"ok": True, "text": f"Python 待实现真实处理逻辑：{raw}"}

            HANDLERS = {"tools.execute": handle_execute}

            def main():
                for line in sys.stdin:
                    line = line.strip()
                    if not line:
                        continue
                    req = json.loads(line)
                    rpc_id = req.get("id")
                    params = req.get("params") or {}
                    fn = HANDLERS.get(params.get("handler"))
                    if fn is None:
                        print(json.dumps({"jsonrpc": "2.0", "id": rpc_id, "error": {"message": "HANDLER_NOT_FOUND"}}), flush=True)
                        continue
                    try:
                        out = fn(params.get("args") or {})
                        print(json.dumps({"jsonrpc": "2.0", "id": rpc_id, "result": out}, ensure_ascii=False), flush=True)
                    except Exception as exc:
                        print(json.dumps({"jsonrpc": "2.0", "id": rpc_id, "error": {"message": str(exc)}}, ensure_ascii=False), flush=True)

            if __name__ == "__main__":
                main()
            """.trimIndent(),
        )
    }

    private fun MutableMap<String, String>.writeNodeTool(id: String, publisher: String, title: String) {
        put(
            "plugin.json",
            """
            {
              "manifestVersion": 1,
              "id": "$id",
              "appType": "tool",
              "name": { "zh-CN": "$title", "default": "$title" },
              "version": "1.0.0",
              "publisher": "$publisher",
              "repository": "https://github.com/$publisher/${id.substringAfter('.')}",
              "description": { "zh-CN": "$title —— Ubuntu Node.js JSON-RPC 工具插件" },
              "license": "MIT",
              "icon": "build",
              "engines": { "pluginApi": "^1.0.0" },
              "runtime": { "type": "node", "entry": "backend/main.js" },
              "contributes": {
                "tools": [
                  {
                    "id": "execute",
                    "title": { "zh-CN": "$title" },
                    "description": { "zh-CN": "在受控 Ubuntu Node.js 环境中执行 $title 并返回 JSON 结果。" },
                    "inputSchema": "schemas/execute.input.json",
                    "handler": "tools.execute"
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        put(
            "schemas/execute.input.json",
            """
            {
              "type": "object",
              "properties": {
                "input": { "type": "string", "description": "待处理输入参数" }
              },
              "required": ["input"]
            }
            """.trimIndent(),
        )
        put(
            "backend/main.js",
            """
            'use strict';
            const readline = require('readline');
            const handlers = {
              'tools.execute': async (args) => {
                const raw = String((args && args.input) || '').trim();
                if (!raw) throw new Error('INPUT_REQUIRED');
                return { ok: true, text: 'Node.js 待实现真实处理逻辑：' + raw };
              }
            };
            readline.createInterface({ input: process.stdin }).on('line', async (line) => {
              const trimmed = line.trim();
              if (!trimmed) return;
              const req = JSON.parse(trimmed);
              const params = req.params || {};
              const fn = handlers[params.handler];
              if (!fn) {
                process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: req.id, error: { message: 'HANDLER_NOT_FOUND' } }) + '\n');
                return;
              }
              try {
                const result = await fn(params.args || {});
                process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: req.id, result }) + '\n');
              } catch (err) {
                process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: req.id, error: { message: String(err && err.message || err) } }) + '\n');
              }
            });
            """.trimIndent(),
        )
    }

    private fun MutableMap<String, String>.writeUiAppOrHybrid(id: String, publisher: String, title: String, includeAll: Boolean) {
        val manifest = """
            {
              "manifestVersion": 1,
              "id": "$id",
              "name": { "zh-CN": "$title", "default": "$title" },
              "version": "1.0.0",
              "publisher": "$publisher",
              "repository": "https://github.com/$publisher/${id.substringAfter('.')}",
              "description": { "zh-CN": "$title —— 由 Nexo Plugin Studio 创建的完整原生体验插件。" },
              "license": "MIT",
              "icon": "grid",
              "engines": { "pluginApi": "^1.0.0" },
              "runtime": { "type": "quickjs", "entry": "dist/main.js" },
              "contributes": {
                "tools": [
                  {
                    "id": "quick_action",
                    "title": { "zh-CN": "$title 工具" },
                    "description": { "zh-CN": "读写插件私有记录并返回聊天气泡交互卡片。" },
                    "inputSchema": "schemas/action.input.json",
                    "handler": "tools.quickAction"
                  }
                ],
                "commands": [
                  {
                    "id": "open",
                    "name": "${id.substringAfter('.').take(16)}",
                    "title": { "zh-CN": "运行 $title" },
                    "description": { "zh-CN": "触发 $title 快捷指令" },
                    "prompt": "请调用工具 plugin__${id}__quick_action 并总结当前记录："
                  }
                ],
                "preferences": [
                  {
                    "key": "greetingPrefix",
                    "type": "string",
                    "title": { "zh-CN": "默认标题前缀" },
                    "description": { "zh-CN": "展示在插件页面顶部与卡片中的自定义标题" },
                    "default": "$title"
                  },
                  {
                    "key": "compactMode",
                    "type": "boolean",
                    "title": { "zh-CN": "紧凑排版" },
                    "default": false
                  }
                ],
                "uiEntries": [
                  {
                    "id": "panel",
                    "title": { "zh-CN": "$title" },
                    "slot": "chat.composer.bar",
                    "page": "pages/index.html",
                    "icon": "grid"
                  }
                ]${if (includeAll) """,
                "styleTokens": {
                  "chatInputRadius": 22
                }""" else ""}
              }
            }
        """.trimIndent()
        put("plugin.json", manifest)
        put("schemas/action.input.json",
            """{"type":"object","properties":{"note":{"type":"string","description":"要保存或处理的文本"}},"required":["note"]}""",
        )
        put("dist/main.js",
            """
            const handlers = {
              'tools.quickAction': async (args, host) => {
                const input = String((args && args.note) || '').trim();
                const prev = await host.storage.get('items');
                const items = JSON.parse(prev || '[]');
                items.unshift({ text: input, at: new Date().toLocaleTimeString() });
                await host.storage.set('items', JSON.stringify(items.slice(0, 50)));
                return {
                  text: '已处理：' + input,
                  _nexo_ui: {
                    title: '$title',
                    subtitle: '共 ' + items.length + ' 项',
                    metrics: [{ label: '最新条目', value: input.slice(0, 20) }],
                    actions: [{ label: '查看概览', handler: 'ui.summary', payload: {} }]
                  }
                };
              },
              'ui.summary': async (args, host) => {
                const prev = await host.storage.get('items');
                const items = JSON.parse(prev || '[]');
                return { count: items.length, items: items.slice(0, 10) };
              }
            };
            """.trimIndent(),
        )
        put("pages/index.html",
            """
            <!doctype html>
            <html lang="zh-CN">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover" />
              <title>$title</title>
              <link rel="stylesheet" href="/__nexo/theme.css" />
              <script src="/__nexo/nexo.js"></script>
              <style>
                .shell { max-width: 720px; margin: 0 auto; padding: calc(16px + var(--nexo-safe-top, 0px)) 16px calc(24px + var(--nexo-safe-bottom, 0px)); display: flex; flex-direction: column; gap: 14px; }
                .panel { background: var(--nexo-surface); border: var(--nexo-hairline, 0.5px) solid var(--nexo-border); border-radius: var(--nexo-radius, 18px); box-shadow: var(--nexo-shadow); padding: 18px; }
                .panel h1 { margin: 0 0 6px; font-size: 18px; font-weight: 700; }
                .panel p { margin: 0; font-size: 13px; color: var(--nexo-muted); }
                .bar { display: flex; gap: 8px; margin-top: 14px; }
                .bar input { flex: 1; background: var(--nexo-surface-2); color: var(--nexo-text); border: var(--nexo-hairline, 0.5px) solid var(--nexo-border); border-radius: var(--nexo-radius-sm, 12px); padding: 10px 12px; font-size: 14px; outline: none; }
                .bar button { border: none; border-radius: var(--nexo-radius-sm, 12px); background: var(--nexo-accent, var(--nexo-primary)); color: var(--nexo-primary-fg); padding: 10px 16px; font-size: 14px; font-weight: 600; cursor: pointer; }
                .entry { display: flex; justify-content: space-between; align-items: center; gap: 10px; padding: 11px 0; border-bottom: var(--nexo-hairline, 0.5px) solid var(--nexo-border); font-size: 14px; }
                .entry:last-child { border-bottom: none; padding-bottom: 0; }
                .stamp { font-size: 11px; color: var(--nexo-muted); }
              </style>
            </head>
            <body>
              <main class="shell">
                <section class="panel nexo-glass">
                  <h1 id="heading">$title</h1>
                  <p>已接入独立存储与亮暗自适应主题，请按具体业务替换界面逻辑。</p>
                  <div class="bar">
                    <input id="itemInput" placeholder="输入内容…" />
                    <button id="submitBtn">添加</button>
                  </div>
                </section>
                <section class="panel nexo-glass" id="listBox"><p>加载中…</p></section>
              </main>
              <script>
                async function refresh() {
                  const prefs = await nexo.preferences.all();
                  if (prefs && prefs.greetingPrefix) document.getElementById('heading').textContent = prefs.greetingPrefix;
                  const raw = await nexo.storage.get('items');
                  const items = JSON.parse(raw || '[]');
                  const box = document.getElementById('listBox');
                  box.innerHTML = items.length ? items.map(i => '<div class="entry"><span>' + String(i.text || '') + '</span><span class="stamp">' + String(i.at || '') + '</span></div>').join('') : '<p>暂无数据</p>';
                }
                document.getElementById('submitBtn').onclick = async () => {
                  const el = document.getElementById('itemInput');
                  const value = el.value.trim();
                  if (!value) return;
                  const raw = await nexo.storage.get('items');
                  const items = JSON.parse(raw || '[]');
                  items.unshift({ text: value, at: new Date().toLocaleTimeString() });
                  await nexo.storage.set('items', JSON.stringify(items.slice(0, 50)));
                  el.value = '';
                  await nexo.toast('已保存');
                  refresh();
                };
                refresh();
              </script>
            </body>
            </html>
            """.trimIndent(),
        )
    }

    private fun MutableMap<String, String>.writeStyleMod(id: String, publisher: String, title: String) {
        put("plugin.json",
            """
            {
              "manifestVersion": 1,
              "id": "$id",
              "name": { "zh-CN": "$title", "default": "$title" },
              "version": "1.0.0",
              "publisher": "$publisher",
              "description": { "zh-CN": "自定义 Nexo 聊天界面样式与接管面板" },
              "license": "MIT",
              "icon": "grid",
              "engines": { "pluginApi": "^1.0.0" },
              "contributes": {
                "styleTokens": {
                  "chatInputRadius": 26,
                  "chatInputMinHeight": 56,
                  "bubbleRadius": 18
                },
                "screens": [
                  {
                    "id": "custom_settings",
                    "title": { "zh-CN": "$title 工作台" },
                    "target": "settings",
                    "icon": "grid",
                    "file": "ui/panel.json"
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        put("ui/panel.json",
            """
            {
              "v": 1,
              "state": { "clicks": 0 },
              "root": {
                "type": "column",
                "style": { "gap": 12, "padding": 16 },
                "children": [
                  {
                    "type": "card",
                    "style": { "padding": 16, "radius": 18, "background": "cardSurface" },
                    "children": [
                      { "type": "text", "text": "$title 已接管当前界面", "style": { "fontSize": 18, "weight": 600 } },
                      { "type": "text", "text": "你可在 plugin-dev 中自由编辑 ui/panel.json 与 styleTokens，顶部可随时一键恢复默认。", "style": { "fontSize": 13, "foreground": "subtleText" } }
                    ]
                  }
                ]
              }
            }
            """.trimIndent(),
        )
    }

    private fun MutableMap<String, String>.writeProviderGateway(id: String, publisher: String, title: String) {
        put("plugin.json",
            """
            {
              "manifestVersion": 1,
              "id": "$id",
              "name": { "zh-CN": "$title", "default": "$title" },
              "version": "1.0.0",
              "publisher": "$publisher",
              "description": { "zh-CN": "常驻本地网关，将自定义渠道以 OpenAI 协议接入 Nexo 模型选择器" },
              "license": "MIT",
              "icon": "box",
              "engines": { "pluginApi": "^1.0.0" },
              "runtime": { "type": "javascript", "entry": "dist/main.js", "resident": true },
              "contributes": {
                "providers": [
                  {
                    "id": "gateway",
                    "name": { "zh-CN": "$title" },
                    "description": { "zh-CN": "本地 OpenAI 协议兼容网关（127.0.0.1:17864）" },
                    "format": "openai",
                    "baseUrl": "http://127.0.0.1:17864/v1"
                  }
                ],
                "uiEntries": [
                  {
                    "id": "status",
                    "title": { "zh-CN": "$title 状态" },
                    "slot": "settings.ai",
                    "page": "pages/status.html",
                    "icon": "box"
                  }
                ]
              }
            }
            """.trimIndent(),
        )
        put("dist/main.js",
            """
            'use strict';
            const http = require('http');
            const readline = require('readline');
            const server = http.createServer((req, res) => {
              if (req.url === '/v1/models') {
                res.writeHead(200, { 'Content-Type': 'application/json' });
                return res.end(JSON.stringify({ object: 'list', data: [{ id: 'plugin-echo', object: 'model' }] }));
              }
              if (req.url === '/v1/chat/completions' && req.method === 'POST') {
                let body = '';
                req.on('data', c => body += c);
                req.on('end', () => {
                  res.writeHead(200, { 'Content-Type': 'application/json' });
                  res.end(JSON.stringify({
                    id: 'chatcmpl-plugin',
                    object: 'chat.completion',
                    model: 'plugin-echo',
                    choices: [{ index: 0, message: { role: 'assistant', content: '来自插件网关的响应' }, finish_reason: 'stop' }]
                  }));
                });
                return;
              }
              res.writeHead(404).end();
            });
            server.listen(17864, '127.0.0.1');
            const send = (m) => process.stdout.write(JSON.stringify(m) + '\n');
            const handlers = { 'ui.status': async () => ({ listening: true, port: 17864 }) };
            readline.createInterface({ input: process.stdin }).on('line', line => {
              try {
                const msg = JSON.parse(line);
                if (msg.method && msg.id !== undefined) {
                  const fn = handlers[(msg.params || {}).handler];
                  if (!fn) return send({ jsonrpc: '2.0', id: msg.id, error: { code: 'HANDLER_NOT_FOUND', message: 'not found' } });
                  Promise.resolve(fn((msg.params || {}).args || {})).then(r => send({ jsonrpc: '2.0', id: msg.id, result: r }));
                }
              } catch (_) {}
            });
            """.trimIndent(),
        )
        put("pages/status.html",
            """
            <!doctype html>
            <meta charset="utf-8" />
            <link rel="stylesheet" href="/__nexo/theme.css" />
            <link rel="stylesheet" href="/__nexo/ui.css" />
            <script src="/__nexo/nexo.js"></script>
            <body>
              <div class="nexo-page"><div class="nexo-card"><div class="nexo-title">$title 网关运行中</div><pre id="out" class="nexo-muted">检测中…</pre></div></div>
              <script>nexo.invoke('ui.status', {}).then(r => { document.getElementById('out').textContent = JSON.stringify(r, null, 2); });</script>
            </body>
            """.trimIndent(),
        )
    }
}
