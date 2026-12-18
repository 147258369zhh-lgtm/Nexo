package io.github.mangi.nexo.agent.plugin2

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.ai.assistance.operit.core.tools.javascript.QuickJsNativeRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated QuickJS execution process for Plugin 2.0 `quickjs` plugins.
 * Runs in `android:isolatedProcess="true"` so third-party JS never runs inside the UI process.
 */
open class Plugin2SandboxService : Service() {
    private val slots = Semaphore(MAX_CONCURRENT_INVOCATIONS)
    private val scheduler = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "plugin2-qjs-deadline").apply { isDaemon = true }
    }
    private val activeInterrupts = ConcurrentHashMap<IBinder, () -> Unit>()

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(DESCRIPTOR)
                return true
            }
            data.enforceInterface(DESCRIPTOR)
            require(getCallingUid() == applicationInfo.uid) { "PLUGIN2_CALLER_DENIED" }
            when (code) {
                HELLO -> {
                    reply?.writeNoException()
                    reply?.writeInt(Process.myUid())
                    return true
                }
                CANCEL -> {
                    val target = if (data.dataAvail() > 0) data.readStrongBinder() else null
                    if (target != null) {
                        runCatching { activeInterrupts[target]?.invoke() }
                    } else {
                        activeInterrupts.values.toList().forEach { runCatching { it() } }
                    }
                    return true
                }
                INVOKE -> {
                    val descriptor = requireNotNull(data.readTypedObject(ParcelFileDescriptor.CREATOR))
                    val hostBinder = requireNotNull(data.readStrongBinder())
                    val timeoutMs = data.readLong().coerceIn(1_000L, 300_000L)
                    val memoryBytes = data.readLong().coerceIn(8L * 1024L * 1024L, 256L * 1024L * 1024L)
                    if (!slots.tryAcquire()) {
                        descriptor.close()
                        reply?.writeNoException()
                        reply?.writeString(JSONObject().put("ok", false).put("error", "PLUGIN2_SANDBOX_BUSY").toString())
                        return true
                    }
                    val finished = AtomicBoolean(false)
                    val cancelled = AtomicBoolean(false)
                    activeInterrupts[hostBinder] = { cancelled.set(true) }
                    val started = SystemClock.elapsedRealtime()
                    val deadlineTask = scheduler.schedule({
                        runCatching { activeInterrupts[hostBinder]?.invoke() }
                        scheduler.schedule({ if (!finished.get()) Process.killProcess(Process.myPid()) }, 400, TimeUnit.MILLISECONDS)
                    }, timeoutMs, TimeUnit.MILLISECONDS)

                    val result = try {
                        val payloadBytes = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use {
                            it.readNBytes(4 * 1024 * 1024 + 1)
                        }
                        require(payloadBytes.size <= 4 * 1024 * 1024) { "PLUGIN2_SOURCE_LIMIT" }
                        val req = JSONObject(payloadBytes.toString(Charsets.UTF_8))
                        executeQuickJs(
                            sourceCode = req.getString("code"),
                            checkAccess = req.optBoolean("check_access"),
                            handler = req.getString("handler"),
                            argsJson = req.optJSONObject("args")?.toString() ?: "{}",
                            prefsJson = req.optJSONObject("preferences")?.toString() ?: "{}",
                            hostBinder = hostBinder,
                            memoryBytes = memoryBytes,
                            deadlineMs = started + timeoutMs,
                            cancelled = cancelled,
                        )
                    } catch (t: Throwable) {
                        JSONObject().put("ok", false).put("error", t.message ?: t.javaClass.simpleName)
                    } finally {
                        finished.set(true)
                        cancelled.set(true)
                        deadlineTask.cancel(false)
                        activeInterrupts.remove(hostBinder)
                        slots.release()
                        runCatching { descriptor.close() }
                    }
                    reply?.writeNoException()
                    reply?.writeString(result.toString())
                    return true
                }
                else -> return super.onTransact(code, data, reply, flags)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        activeInterrupts.values.toList().forEach { runCatching { it() } }
        activeInterrupts.clear()
        scheduler.shutdownNow()
        super.onDestroy()
        Process.killProcess(Process.myPid())
    }

    private fun executeQuickJs(
        sourceCode: String,
        checkAccess: Boolean,
        handler: String,
        argsJson: String,
        prefsJson: String,
        hostBinder: IBinder,
        memoryBytes: Long,
        deadlineMs: Long,
        cancelled: AtomicBoolean = AtomicBoolean(false),
    ): JSONObject {
        val timers = linkedMapOf<Int, Pair<Long, Long>>() // id -> (fireAt, period)
        var hostCalls = 0
        val runtime = QuickJsNativeRuntime.create(
            object : QuickJsNativeRuntime.HostBridge {
                override fun onCall(method: String, argsJson: String?): String? {
                    check(!cancelled.get()) { "PLUGIN2_CANCELLED" }
                    val arr = JSONArray(argsJson ?: "[]")
                    return when {
                        method.startsWith("console.") -> {
                            val msg = arr.optString(0)
                            if (msg.isNotBlank()) {
                                callHost(hostBinder, "log", JSONObject().put("message", msg))
                            }
                            null
                        }
                        method == "scheduleTimer" -> {
                            val id = arr.getInt(0)
                            val delay = arr.optLong(1).coerceIn(0L, 30_000L)
                            val repeat = arr.optBoolean(2)
                            timers[id] = (SystemClock.elapsedRealtime() + delay) to (if (repeat) maxOf(10L, delay) else 0L)
                            null
                        }
                        method == "cancelTimer" -> {
                            timers.remove(arr.getInt(0))
                            null
                        }
                        method == "nexoPlugin2Host" -> {
                            require(++hostCalls <= 96) { "PLUGIN2_HOST_CALL_LIMIT" }
                            val payload = JSONObject(arr.getString(0))
                            val rpcMethod = payload.getString("method")
                            val rpcParams = payload.optJSONObject("params") ?: JSONObject()
                            callHost(hostBinder, rpcMethod, rpcParams).toString()
                        }
                        else -> error("PLUGIN2_HOST_METHOD_UNSUPPORTED:$method")
                    }
                }
            },
            memoryBytes,
        )
        activeInterrupts[hostBinder] = { cancelled.set(true); runtime.interrupt() }
        if (cancelled.get()) runtime.interrupt()
        return try {
            if (checkAccess) check(callHost(hostBinder, CHECK_ACCESS, JSONObject()).optBoolean("ok")) { "PLUGIN2_ON_DEVICE_ONLY" }
            runtime.installCompatLayerOrThrow()
            val prelude = """
                globalThis.__nexoP2Done = null;
                globalThis.__nexoP2HostCall = function(method, params) {
                  var raw = NativeInterface.nexoPlugin2Host(JSON.stringify({ method: method, params: params || {} }));
                  var parsed = JSON.parse(raw || '{}');
                  if (!parsed.ok) {
                    var failure = new Error(parsed.error || 'HOST_CALL_FAILED');
                    if (typeof parsed.code === 'string') failure.code = parsed.code;
                    throw failure;
                  }
                  return parsed.result;
                };
                globalThis.__nexoP2CreateHost = function() {
                  return {
                    app: {
                      info: async function() { return __nexoP2HostCall('app.info', {}); }
                    },
                    log: async function(level, message) {
                      var msg = arguments.length === 1 ? String(level == null ? '' : level) : String(message == null ? '' : message);
                      var lvl = arguments.length === 1 ? 'INFO' : String(level || 'INFO').toUpperCase();
                      return __nexoP2HostCall('log', { level: lvl, message: msg });
                    },
                    storage: {
                      get: async function(key) { var r = __nexoP2HostCall('storage.get', { key: String(key || '') }); return r && typeof r === 'object' ? r.value : null; },
                      set: async function(key, value) { return __nexoP2HostCall('storage.set', { key: String(key || ''), value: value == null ? '' : String(value) }); },
                      remove: async function(key) { var r = __nexoP2HostCall('storage.remove', { key: String(key || '') }); return !!(r && r.removed); },
                      keys: async function(prefix) { var r = __nexoP2HostCall('storage.keys', { prefix: String(prefix || '') }); return (r && r.keys) || []; },
                      clear: async function() { return __nexoP2HostCall('storage.clear', {}); }
                    },
                    db: {
                      query: async function(sql, args) { var r = __nexoP2HostCall('db.query', { sql: String(sql || ''), args: Array.isArray(args) ? args : [] }); return (r && r.rows) || []; },
                      execute: async function(sql, args) { return __nexoP2HostCall('db.execute', { sql: String(sql || ''), args: Array.isArray(args) ? args : [] }); },
                      transaction: async function(statements) { return __nexoP2HostCall('db.transaction', { statements: Array.isArray(statements) ? statements : [] }); },
                      schemaVersion: async function() { var r = __nexoP2HostCall('db.schemaVersion', {}); return r ? Number(r.version || 0) : 0; },
                      migrate: async function(targetVersion, statements) { return __nexoP2HostCall('db.migrate', { targetVersion: Number(targetVersion || 1), statements: Array.isArray(statements) ? statements : [] }); }
                    },
                    files: {
                      readBase64: async function(path) { return __nexoP2HostCall('files.readBase64', { path: String(path || '') }); },
                      writeBase64: async function(path, base64) { return __nexoP2HostCall('files.writeBase64', { path: String(path || ''), base64: String(base64 || '') }); }
                    },
                    models: {
                      list: async function() { return __nexoP2HostCall('models.list', {}); },
                      generate: async function(opts) { return __nexoP2HostCall('models.generate', typeof opts === 'string' ? { prompt: opts } : (opts || {})); },
                      embed: async function(opts) { return __nexoP2HostCall('models.embed', typeof opts === 'string' ? { text: opts } : (opts || {})); }
                    },
                    speech: {
                      asr: async function(opts) { return __nexoP2HostCall('speech.asr', (opts && typeof opts === 'object') ? opts : {}); },
                      tts: async function(opts) { return __nexoP2HostCall('speech.tts', typeof opts === 'string' ? { text: opts } : (opts || {})); }
                    },
                    workspace: {
                      list: async function(path, opts) { return __nexoP2HostCall('workspace.list', Object.assign({ path: String(path || '') }, (opts && typeof opts === 'object') ? opts : {})); },
                      readText: async function(path, opts) { return __nexoP2HostCall('workspace.readText', Object.assign({ path: String(path || '') }, (opts && typeof opts === 'object') ? opts : {})); },
                      readBinary: async function(path, opts) { return __nexoP2HostCall('workspace.readBinary', Object.assign({ path: String(path || '') }, (opts && typeof opts === 'object') ? opts : {})); },
                      writeText: async function(path, content, opts) { return __nexoP2HostCall('workspace.writeText', Object.assign({ path: String(path || ''), content: String(content == null ? '' : content) }, (opts && typeof opts === 'object') ? opts : {})); }
                    },
                    artifact: {
                      list: async function(opts) { return __nexoP2HostCall('artifact.list', (opts && typeof opts === 'object') ? opts : {}); },
                      resolve: async function(handleId, opts) {
                        var payload = (handleId && typeof handleId === 'object') ? Object.assign({}, handleId) : Object.assign({ handleId: String(handleId || '') }, (opts && typeof opts === 'object') ? opts : {});
                        return __nexoP2HostCall('artifact.resolve', payload);
                      }
                    },
                    location: {
                      get: async function(opts) { return __nexoP2HostCall('location.get', (opts && typeof opts === 'object') ? opts : {}); }
                    },
                    maps: {
                      open: async function(opts) { return __nexoP2HostCall('maps.open', (opts && typeof opts === 'object') ? opts : {}); }
                    },
                    media: {
                      readLatestScreenshot: async function(opts) { return __nexoP2HostCall('media.readLatestScreenshot', (opts && typeof opts === 'object') ? opts : {}); }
                    },
                    clipboard: {
                      read: async function() { return __nexoP2HostCall('clipboard.read', {}); },
                      write: async function(text) { return __nexoP2HostCall('clipboard.write', typeof text === 'object' && text ? text : { text: String(text == null ? '' : text) }); }
                    },
                    notifications: {
                      notify: async function(opts) { return __nexoP2HostCall('notifications.notify', typeof opts === 'string' ? { body: opts } : (opts || {})); }
                    },
                    tools: {
                      list: async function() { var r = __nexoP2HostCall('tools.list', {}); return (r && r.tools) || []; },
                      invoke: async function(name, args, contract) {
                        var payload = { name: String(name || ''), args: args || {} };
                        if (contract && typeof contract === 'object') {
                          if (contract.providerId) payload.providerId = contract.providerId;
                          if (contract.providerVersion) payload.providerVersion = contract.providerVersion;
                          if (contract.contractVersion) payload.contractVersion = contract.contractVersion;
                        }
                        return __nexoP2HostCall('tools.invoke', payload);
                      }
                    },
                    permissions: {
                      list: async function() { var r = __nexoP2HostCall('permissions.list', {}); return (r && r.permissions) || []; },
                      check: async function(capability, opts) { return __nexoP2HostCall('permissions.check', Object.assign({ capability: String(capability || '') }, (opts && typeof opts === 'object') ? opts : {})); }
                    },
                    fs: {
                      read: async function(uri) { var r = __nexoP2HostCall('fs.read', { uri: String(uri || '') }); return r && typeof r === 'object' ? (r.content || '') : String(r || ''); },
                      write: async function(uri, content) { return __nexoP2HostCall('fs.write', { uri: String(uri || ''), content: String(content == null ? '' : content) }); },
                      list: async function(uri) { return __nexoP2HostCall('fs.list', { uri: String(uri || 'data://') }); },
                      exists: async function(uri) { return __nexoP2HostCall('fs.exists', { uri: String(uri || '') }); },
                      remove: async function(uri) { return __nexoP2HostCall('fs.delete', { uri: String(uri || '') }); },
                      delete: async function(uri) { return __nexoP2HostCall('fs.delete', { uri: String(uri || '') }); }
                    },
                    secrets: {
                      get: async function(k) { return __nexoP2HostCall('secrets.get', { key: String(k || '') }); },
                      set: async function(k, v) { return __nexoP2HostCall('secrets.set', { key: String(k || ''), value: String(v == null ? '' : v) }); }
                    },
                    preferences: {
                      get: async function(k) { return __nexoP2HostCall('preferences.get', { key: String(k || '') }); },
                      all: async function() { return $prefsJson; }
                    },
                    toast: async function(msg) { return __nexoP2HostCall('ui.toast', { message: String(msg || '') }); },
                    network: {
                      fetch: async function(url, opts) {
                        var payload = Object.assign({ url: String(url || '') }, (opts && typeof opts === 'object') ? opts : {});
                        return __nexoP2HostCall('network.fetch', payload);
                      }
                    },
                    bus: {
                      call: async function(target, args, contract) {
                        var payload = { target: String(target || ''), args: args || {} };
                        if (contract && typeof contract === 'object') {
                          if (contract.providerId) payload.providerId = contract.providerId;
                          if (contract.providerVersion) payload.providerVersion = contract.providerVersion;
                          if (contract.contractVersion) payload.contractVersion = contract.contractVersion;
                        }
                        return __nexoP2HostCall('bus.call', payload);
                      }
                    },
                    agent: {
                      tools: async function() { return __nexoP2HostCall('agent.tools', {}); },
                      chat: async function(opts) { return __nexoP2HostCall('agent.chat', typeof opts === 'string' ? { message: opts } : (opts || {})); }
                    }
                  };
                };
            """.trimIndent()
            check(runtime.eval(prelude, "nexo-plugin2-prelude.js").success) { "PRELUDE_FAILED" }

            // Evaluate plugin code + dispatcher in the same lexical scope so `const handlers = {...}` is captured directly!
            val combined = buildString {
                append("var module = { exports: {} }; var exports = module.exports;\n")
                append(sourceCode)
                append("\n;\n")
                append(
                    """
                    (async function() {
                      try {
                        var map = (typeof handlers !== 'undefined' && handlers) ? handlers
                          : (module && module.exports && (module.exports.handlers || module.exports))
                          || globalThis.handlers || globalThis.__nexoHandlers || {};
                        var fn = map[${JSONObject.quote(handler)}] || globalThis[${JSONObject.quote(handler)}];
                        if (typeof fn !== 'function') throw new Error('HANDLER_NOT_FOUND:' + ${JSONObject.quote(handler)});
                        var res = await fn($argsJson, globalThis.__nexoP2CreateHost());
                        globalThis.__nexoP2Done = { done: true, ok: true, result: res === undefined ? null : res };
                      } catch (e) {
                        globalThis.__nexoP2Done = { done: true, ok: false, error: (e && e.message) ? String(e.message) : String(e) };
                      }
                    })();
                    """.trimIndent(),
                )
            }
            check(!cancelled.get()) { "PLUGIN2_CANCELLED" }
            val evalRes = runtime.eval(combined, "plugin2-entry.js")
            check(evalRes.success) { evalRes.errorMessage ?: "PLUGIN2_JS_SYNTAX_OR_EVAL_ERROR" }

            while (true) {
                check(!cancelled.get()) { "PLUGIN2_CANCELLED" }
                check(SystemClock.elapsedRealtime() < deadlineMs) { "PLUGIN2_TIMEOUT" }
                runtime.executePendingJobs(128)
                val now = SystemClock.elapsedRealtime()
                timers.entries.toList().filter { it.value.first <= now }.forEach { (id, info) ->
                    if (info.second == 0L) timers.remove(id) else timers[id] = (now + info.second) to info.second
                    runtime.dispatchTimer(id)
                }
                val poll = runtime.eval("globalThis.__nexoP2Done", "plugin2-poll")
                check(poll.success) { poll.errorMessage ?: "PLUGIN2_POLL_ERROR" }
                val raw = poll.valueJson
                if (!raw.isNullOrBlank() && raw != "null") {
                    val obj = JSONObject(raw)
                    if (obj.optBoolean("done")) return obj
                }
                Thread.sleep(5)
            }
            @Suppress("UNREACHABLE_CODE")
            JSONObject().put("ok", false).put("error", "UNREACHABLE")
        } finally {
            cancelled.set(true)
            runCatching { runtime.close() }
        }
    }

    private fun callHost(host: IBinder, method: String, params: JSONObject): JSONObject {
        val input = Parcel.obtain()
        val output = Parcel.obtain()
        return try {
            input.writeInterfaceToken(HOST_DESCRIPTOR)
            input.writeString(method)
            input.writeString(params.toString())
            check(host.transact(HOST_INVOKE, input, output, 0)) { "HOST_DISCONNECTED" }
            output.readException()
            JSONObject(requireNotNull(output.readString()))
        } finally {
            input.recycle()
            output.recycle()
        }
    }

    companion object {
        const val DESCRIPTOR = "io.github.mangi.nexo.agent.plugin2.Plugin2SandboxService"
        const val HOST_DESCRIPTOR = "io.github.mangi.nexo.agent.plugin2.Plugin2SandboxHost"
        const val HELLO = Binder.FIRST_CALL_TRANSACTION
        const val INVOKE = Binder.FIRST_CALL_TRANSACTION + 1
        const val CANCEL = Binder.FIRST_CALL_TRANSACTION + 2
        const val HOST_INVOKE = Binder.FIRST_CALL_TRANSACTION
        const val CHECK_ACCESS = "__nexo_check_invocation"
        const val MAX_CONCURRENT_INVOCATIONS = 8
    }
}
