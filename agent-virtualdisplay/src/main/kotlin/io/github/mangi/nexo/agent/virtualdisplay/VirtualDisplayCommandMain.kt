package io.github.mangi.nexo.agent.virtualdisplay

import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.view.Display
import android.view.Surface
import io.github.mangi.nexo.agent.accessibility.AccessibilityProtectionProtocol
import io.github.mangi.nexo.agent.device.privileged.ClipboardWriteOutcome
import io.github.mangi.nexo.agent.device.privileged.executeClipboardPaste
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.system.exitProcess
import org.json.JSONObject

/**
 * 进程内 Surface 临时登记表。
 *
 * 当设备仅具 Root 而未挂载 system_server Hook 时，Nexo 主进程将 ImageReader.surface
 * 以一次性随机 token 放入此表；特权子进程（UID 0 / 1000）通过受保护的 ContentProvider
 * 取出 Parcelable Surface 并在系统权限下创建受信任 VirtualDisplay。
 */
object VirtualDisplaySurfaceRegistry {
    private data class Entry(
        val surface: Surface,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private const val TOKEN_TTL_MS = 15_000L

    fun register(surface: Surface): String {
        pruneExpired()
        val token = UUID.randomUUID().toString()
        entries[token] = Entry(surface)
        return token
    }

    fun consume(token: String): Surface? {
        pruneExpired()
        val entry = entries.remove(token) ?: return null
        if (System.currentTimeMillis() - entry.createdAtMs > TOKEN_TTL_MS) return null
        return entry.surface.takeIf { it.isValid }
    }

    fun unregister(token: String) {
        entries.remove(token)
    }

    private fun pruneExpired() {
        val now = System.currentTimeMillis()
        entries.entries.removeIf { (_, entry) -> now - entry.createdAtMs > TOKEN_TTL_MS }
    }
}

/**
 * Root 特权虚拟屏桥接入口（由 app_process 启动）。
 *
 * 支持两种模式：
 * 1. action="hold_display"：通过 ContentProvider 取得 Nexo 进程的 Surface，以系统身份创建
 *    TRUSTED VirtualDisplay，输出 NEXO_VD_READY:<displayId> 后保持存活；stdin 断开即自动释放。
 * 2. action="move_to_main"：查找指定 displayId 或 packageName 的 RootTask 并调用
 *    IActivityTaskManager.moveRootTaskToDisplay 迁移至物理主屏（DEFAULT_DISPLAY）。
 */
object VirtualDisplayCommandMain {
    const val READY_PREFIX = "NEXO_VD_READY:"
    const val RESULT_PREFIX = "NEXO_VD_RESULT:"
    const val CMD_PREFIX = "NEXO_VD_CMD:"

    data class DisplayReady(val displayId: Int, val flags: Int)
    data class RpcCommand(val id: String, val cmd: String, val raw: JSONObject)

    fun parseRpcCommand(line: String): RpcCommand? {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{")) return null
        val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        val id = json.optString("id").trim()
        val cmd = json.optString("cmd").trim()
        if (id.isEmpty() || cmd.isEmpty()) return null
        return RpcCommand(id, cmd, json)
    }

    fun formatRpcReply(id: String, ok: Boolean, code: String? = null, extra: JSONObject? = null): String {
        val out = extra ?: JSONObject()
        out.put("id", id).put("ok", ok)
        if (!code.isNullOrBlank()) out.put("code", code)
        return "$CMD_PREFIX$out"
    }

    fun parseDisplayReadyLine(line: String): DisplayReady? {
        if (!line.startsWith(READY_PREFIX)) return null
        val parts = line.removePrefix(READY_PREFIX).trim().split(':', limit = 2)
        val displayId = parts.firstOrNull()?.toIntOrNull()?.takeIf { it > Display.INVALID_DISPLAY } ?: return null
        val flags = parts.getOrNull(1)?.toIntOrNull() ?: return null
        return DisplayReady(displayId, flags)
    }

    fun parseMoveResultOutput(output: String): JSONObject? =
        output.lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .mapNotNull { line ->
                val payload = if (line.startsWith(RESULT_PREFIX)) line.removePrefix(RESULT_PREFIX).trim() else line
                runCatching { JSONObject(payload) }.getOrNull()
            }
            .lastOrNull()

    private data class CreatedDisplay(
        val display: android.hardware.display.VirtualDisplay,
        val flags: Int,
    )

    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(args: Array<String>) {
        try {
            val uid = Process.myUid()
            if (uid != Process.ROOT_UID && uid != Process.SYSTEM_UID) {
                println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "ROOT_REQUIRED"))
                exitProcess(1)
            }
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
            val firstLine = reader.readLine()?.trim().orEmpty()
            if (firstLine.isEmpty()) exitProcess(1)
            val request = JSONObject(firstLine)
            when (request.optString("action")) {
                "hold_display" -> holdVirtualDisplay(request, reader)
                "move_to_main" -> {
                    val result = moveTaskToMainDisplay(request)
                    println(RESULT_PREFIX + result.toString())
                    exitProcess(0)
                }
                else -> {
                    println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "UNKNOWN_ACTION"))
                    exitProcess(1)
                }
            }
        } catch (t: Throwable) {
            println(
                RESULT_PREFIX + JSONObject()
                    .put("ok", false)
                    .put("code", "BRIDGE_ERROR")
                    .put("type", t.javaClass.simpleName),
            )
            exitProcess(1)
        }
    }

    private fun holdVirtualDisplay(request: JSONObject, reader: BufferedReader) {
        val userId = request.optInt("user_id", 0)
        val token = request.optString("surface_token")
        val width = request.optInt("width", 1080).coerceIn(320, 4096)
        val height = request.optInt("height", 2400).coerceIn(320, 4096)
        val densityDpi = request.optInt("density_dpi", 420).coerceIn(120, 960)

        val surface = acquireSurfaceFromApp(userId, token)
        if (surface == null || !surface.isValid) {
            println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "SURFACE_UNAVAILABLE"))
            exitProcess(1)
        }

        // 优先切换至 SYSTEM_UID (1000) 以通过 DisplayManagerService 对 ADD_TRUSTED_DISPLAY 与 CAPTURE_VIDEO_OUTPUT 的校验
        runCatching {
            if (Process.myUid() == Process.ROOT_UID) {
                android.system.Os.setuid(Process.SYSTEM_UID)
            }
        }

        val created = createTrustedVirtualDisplay(surface, width, height, densityDpi)
        if (created == null) {
            surface.release()
            println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "CREATE_DISPLAY_FAILED"))
            exitProcess(1)
        }

        val virtualDisplay = created.display
        val displayId = virtualDisplay.display?.displayId ?: Display.INVALID_DISPLAY
        if (displayId <= 0) {
            runCatching { virtualDisplay.release() }
            surface.release()
            println(RESULT_PREFIX + JSONObject().put("ok", false).put("code", "INVALID_DISPLAY_ID"))
            exitProcess(1)
        }

        configureDisplayImePolicyLocal(displayId)
        println("$READY_PREFIX$displayId:${created.flags}")
        System.out.flush()

        try {
            while (true) {
                val line = reader.readLine() ?: break
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed == "release") break
                val rpc = parseRpcCommand(trimmed) ?: continue
                val reply = handleRpcCommand(displayId, rpc)
                println(reply)
                System.out.flush()
            }
        } catch (_: Throwable) {
            // 宿主关闭管道或取消任务
        } finally {
            shutdownClipboardThread()
            runCatching { virtualDisplay.release() }
            runCatching { surface.release() }
        }
        exitProcess(0)
    }

    private fun configureDisplayImePolicyLocal(displayId: Int) {
        runCatching {
            val wmg = Class.forName("android.view.WindowManagerGlobal")
            val iwm = wmg.getMethod("getWindowManagerService").invoke(null) ?: return
            val method = iwm.javaClass.methods.firstOrNull {
                it.name == "setDisplayImePolicy" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            } ?: return
            method.invoke(iwm, displayId, 0) // WindowManager.DISPLAY_IME_POLICY_LOCAL = 0
        }
    }

    private fun handleRpcCommand(displayId: Int, rpc: RpcCommand): String = runCatching {
        val params = rpc.raw
        when (rpc.cmd) {
            "ping" -> formatRpcReply(rpc.id, true)
            "tap" -> {
                val x = params.getDouble("x").toFloat()
                val y = params.getDouble("y").toFloat()
                injectTapDirect(displayId, x, y, 40L)
                formatRpcReply(rpc.id, true)
            }
            "long_press" -> {
                val x = params.getDouble("x").toFloat()
                val y = params.getDouble("y").toFloat()
                val durationMs = params.optLong("duration_ms", 650L).coerceIn(150L, 4_000L)
                injectTapDirect(displayId, x, y, durationMs)
                formatRpcReply(rpc.id, true)
            }
            "swipe" -> {
                val x1 = params.getDouble("x1").toFloat()
                val y1 = params.getDouble("y1").toFloat()
                val x2 = params.getDouble("x2").toFloat()
                val y2 = params.getDouble("y2").toFloat()
                val durationMs = params.optLong("duration_ms", 360L).coerceIn(80L, 3_000L)
                injectSwipeDirect(displayId, x1, y1, x2, y2, durationMs)
                formatRpcReply(rpc.id, true)
            }
            "key" -> {
                val keycode = params.getInt("keycode")
                val meta = params.optInt("meta", 0)
                injectKeyDirect(displayId, keycode, meta)
                formatRpcReply(rpc.id, true)
            }
            "paste_text" -> {
                val text = params.getString("text")
                pasteUtf8ViaClipboard(displayId, text)
                formatRpcReply(rpc.id, true)
            }
            "top_window" -> {
                val pkg = queryTopPackageOnDisplay(displayId)
                formatRpcReply(rpc.id, true, extra = JSONObject().put("package_name", pkg.orEmpty()))
            }
            else -> formatRpcReply(rpc.id, false, "UNKNOWN_CMD")
        }
    }.getOrElse { failure ->
        val code = if (failure is UnsupportedOperationException) "UNSUPPORTED" else "CMD_FAILED"
        formatRpcReply(rpc.id, false, code, JSONObject().put("message", failure.message ?: failure.javaClass.simpleName))
    }

    private fun injectInputEvent(event: android.view.InputEvent, displayId: Int) {
        val setDisplayId = android.view.InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        setDisplayId.invoke(event, displayId)
        val managerClass = runCatching { Class.forName("android.hardware.input.InputManagerGlobal") }.getOrNull()
            ?: android.hardware.input.InputManager::class.java
        val instance = managerClass.getMethod("getInstance").invoke(null)
            ?: throw UnsupportedOperationException("InputManager unavailable")
        val inject = managerClass.methods.firstOrNull {
            it.name == "injectInputEvent" && it.parameterCount == 2 &&
                android.view.InputEvent::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                it.parameterTypes[1] == Int::class.javaPrimitiveType
        } ?: throw UnsupportedOperationException("injectInputEvent unavailable")
        val ok = inject.invoke(instance, event, 2 /* INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH */) as? Boolean ?: false
        if (!ok) error("injectInputEvent rejected")
    }

    private fun injectTapDirect(displayId: Int, x: Float, y: Float, holdMs: Long) {
        val downTime = android.os.SystemClock.uptimeMillis()
        val down = android.view.MotionEvent.obtain(downTime, downTime, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
        try {
            down.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            injectInputEvent(down, displayId)
        } finally { down.recycle() }
        Thread.sleep(holdMs.coerceIn(20L, 4_000L))
        val upTime = android.os.SystemClock.uptimeMillis()
        val up = android.view.MotionEvent.obtain(downTime, upTime, android.view.MotionEvent.ACTION_UP, x, y, 0)
        try {
            up.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            injectInputEvent(up, displayId)
        } finally { up.recycle() }
    }

    private fun injectSwipeDirect(displayId: Int, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val downTime = android.os.SystemClock.uptimeMillis()
        val down = android.view.MotionEvent.obtain(downTime, downTime, android.view.MotionEvent.ACTION_DOWN, x1, y1, 0)
        try {
            down.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            injectInputEvent(down, displayId)
        } finally { down.recycle() }
        val steps = (durationMs / 16L).toInt().coerceIn(5, 40)
        val stepSleep = (durationMs / steps).coerceAtLeast(8L)
        for (i in 1..steps) {
            Thread.sleep(stepSleep)
            val fraction = i.toFloat() / steps
            val cx = x1 + (x2 - x1) * fraction
            val cy = y1 + (y2 - y1) * fraction
            val move = android.view.MotionEvent.obtain(
                downTime, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_MOVE, cx, cy, 0,
            )
            try {
                move.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                injectInputEvent(move, displayId)
            } finally { move.recycle() }
        }
        val up = android.view.MotionEvent.obtain(
            downTime, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_UP, x2, y2, 0,
        )
        try {
            up.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            injectInputEvent(up, displayId)
        } finally { up.recycle() }
    }

    private fun injectKeyDirect(displayId: Int, keyCode: Int, metaState: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        val down = android.view.KeyEvent(
            now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0, metaState,
            android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, android.view.KeyEvent.FLAG_FROM_SYSTEM,
        )
        injectInputEvent(down, displayId)
        val upTime = android.os.SystemClock.uptimeMillis()
        val up = android.view.KeyEvent(
            now, upTime, android.view.KeyEvent.ACTION_UP, keyCode, 0, metaState,
            android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, android.view.KeyEvent.FLAG_FROM_SYSTEM,
        )
        injectInputEvent(up, displayId)
    }

    private val clipboardLock = Any()
    @Volatile private var clipboardThread: HandlerThread? = null
    @Volatile private var clipboardHandler: Handler? = null

    private fun ensureClipboardHandler(): Handler = synchronized(clipboardLock) {
        clipboardHandler?.takeIf { clipboardThread?.isAlive == true }?.let { return it }
        val thread = HandlerThread("NexoVdClipboard").apply {
            isDaemon = true
            start()
        }
        val looper = thread.looper ?: throw UnsupportedOperationException("Clipboard HandlerThread looper unavailable")
        clipboardThread = thread
        Handler(looper).also { clipboardHandler = it }
    }

    private fun shutdownClipboardThread() {
        synchronized(clipboardLock) {
            val thread = clipboardThread
            clipboardThread = null
            clipboardHandler = null
            runCatching { thread?.quitSafely() }
        }
    }

    private fun pasteUtf8ViaClipboard(displayId: Int, text: String) {
        val systemContext = runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val t = at.getMethod("systemMain").invoke(null)
            at.getMethod("getSystemContext").invoke(t) as android.content.Context
        }.getOrNull() ?: throw UnsupportedOperationException("System context unavailable")
        val handler = ensureClipboardHandler()
        var resolvedClipboard: android.content.ClipboardManager? = null
        executeClipboardPaste(
            postOnClipboardThread = { action -> handler.post(action) },
            writeClipboard = {
                val clipboard = resolvedClipboard
                    ?: systemContext.getSystemService(android.content.ClipboardManager::class.java)
                    ?: throw UnsupportedOperationException("Clipboard unavailable")
                resolvedClipboard = clipboard
                val previous = runCatching { clipboard.primaryClip }.getOrNull()
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("nexo_vd", text))
                val verified = runCatching {
                    val current = clipboard.primaryClip
                    current == null || current.itemCount <= 0 || current.getItemAt(0)?.text?.toString() == text
                }.getOrDefault(true)
                ClipboardWriteOutcome(
                    succeeded = verified,
                    previousClip = previous,
                    errorMessage = if (verified) "" else "Clipboard verification mismatch",
                )
            },
            restoreClipboard = { saved ->
                if (saved != null) resolvedClipboard?.setPrimaryClip(saved)
            },
            injectPasteKey = { injectKeyDirect(displayId, android.view.KeyEvent.KEYCODE_PASTE, 0) },
        )
    }

    private fun queryTopPackageOnDisplay(displayId: Int): String? = runCatching {
        val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null) ?: return null
        val infos = atm.javaClass.methods.firstOrNull {
            it.name == "getAllRootTaskInfosOnDisplay" && it.parameterCount == 1
        }?.invoke(atm, displayId) as? List<*> ?: return null
        for (item in infos) {
            if (item == null) continue
            val visible = runCatching { item.javaClass.getField("visible").getBoolean(item) }.getOrDefault(true)
            if (!visible) continue
            val topActivity = runCatching { item.javaClass.getField("topActivity").get(item) as? android.content.ComponentName }.getOrNull()
            if (topActivity != null && topActivity.packageName.isNotBlank()) return@runCatching topActivity.packageName
        }
        null
    }.getOrNull()

    private fun acquireSurfaceFromApp(userId: Int, surfaceToken: String): Surface? {
        val activityManager = Class.forName("android.app.ActivityManager")
            .getMethod("getService")
            .invoke(null) ?: return null
        val iActivityManager = Class.forName("android.app.IActivityManager")
        val iContentProvider = Class.forName("android.content.IContentProvider")
        val binderToken: IBinder = Binder()
        val holder = iActivityManager.getMethod(
            "getContentProviderExternal",
            String::class.java,
            Int::class.javaPrimitiveType,
            IBinder::class.java,
            String::class.java,
        ).invoke(
            activityManager,
            AccessibilityProtectionProtocol.HEALTH_AUTHORITY,
            userId,
            binderToken,
            "NexoVirtualDisplay",
        ) ?: return null

        return try {
            val provider = holder.javaClass.getField("provider").get(holder) ?: return null
            val attribution = android.content.AttributionSource.Builder(Process.myUid())
                .setPackageName("root")
                .build()
            val extras = AccessibilityProtectionProtocol.request().apply {
                putString(AccessibilityProtectionProtocol.EXTRA_SURFACE_TOKEN, surfaceToken)
            }
            val callMethod = iContentProvider.methods.firstOrNull {
                it.name == "call" && it.parameterCount == 5
            } ?: return null
            val reply = callMethod.invoke(
                provider,
                attribution,
                AccessibilityProtectionProtocol.HEALTH_AUTHORITY,
                AccessibilityProtectionProtocol.VIRTUAL_DISPLAY_SURFACE_METHOD,
                null,
                extras,
            ) as? Bundle ?: return null
            reply.classLoader = Surface::class.java.classLoader
            reply.getParcelable(AccessibilityProtectionProtocol.EXTRA_SURFACE, Surface::class.java)
        } finally {
            runCatching {
                iActivityManager.getMethod(
                    "removeContentProviderExternalAsUser",
                    String::class.java,
                    IBinder::class.java,
                    Int::class.javaPrimitiveType,
                ).invoke(
                    activityManager,
                    AccessibilityProtectionProtocol.HEALTH_AUTHORITY,
                    binderToken,
                    userId,
                )
            }
        }
    }

    @android.annotation.SuppressLint("WrongConstant")
    private fun createTrustedVirtualDisplay(
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
    ): CreatedDisplay? {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val thread = activityThreadClass.getMethod("systemMain").invoke(null)
        val systemContext = activityThreadClass.getMethod("getSystemContext").invoke(thread) as android.content.Context
        val dmgClass = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Class.forName("android.hardware.display.DisplayManagerGlobal")
        } else {
            null
        }
        val dmg = dmgClass?.getMethod("getInstance")?.invoke(null)
        val createMethod = dmgClass?.methods?.firstOrNull {
            it.name == "createVirtualDisplay" &&
                it.parameterCount >= 3 &&
                it.parameterTypes[0] == android.content.Context::class.java &&
                it.parameterTypes[2].name == "android.hardware.display.VirtualDisplayConfig"
        }

        for (flags in CanvasRoutingPolicy.FLAG_CANDIDATES) {
            val display = runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val config = android.hardware.display.VirtualDisplayConfig.Builder(
                        CanvasRoutingPolicy.VIRTUAL_DISPLAY_NAME,
                        width,
                        height,
                        densityDpi,
                    )
                        .setSurface(surface)
                        .setFlags(flags)
                        .build()
                    if (createMethod != null && dmg != null) {
                        val args = arrayOfNulls<Any?>(createMethod.parameterCount)
                        args[0] = systemContext
                        args[1] = null // MediaProjection
                        args[2] = config
                        createMethod.invoke(dmg, *args) as? android.hardware.display.VirtualDisplay
                    } else {
                        val dm = systemContext.getSystemService(android.hardware.display.DisplayManager::class.java)
                        dm?.createVirtualDisplay(config)
                    }
                } else {
                    val dm = systemContext.getSystemService(android.hardware.display.DisplayManager::class.java)
                    dm?.createVirtualDisplay(
                        CanvasRoutingPolicy.VIRTUAL_DISPLAY_NAME,
                        width,
                        height,
                        densityDpi,
                        surface,
                        flags,
                    )
                }
            }.getOrNull()
            val displayId = display?.display?.displayId ?: Display.INVALID_DISPLAY
            if (display != null && displayId > 0) return CreatedDisplay(display, flags)
            display?.let { runCatching { it.release() } }
        }
        return null
    }

    private fun moveTaskToMainDisplay(request: JSONObject): JSONObject {
        val move = VirtualDisplayTaskMove.move(request.optInt("display_id", Display.INVALID_DISPLAY),
            request.optString("package_name").trim())
        return JSONObject().put("ok", move.result == VirtualDisplayMoveResult.MOVED)
            .put("code", if (move.result == VirtualDisplayMoveResult.UNAVAILABLE) "MOVE_UNAVAILABLE" else move.result.name)
            .put("task_id", move.taskId).put("target_display_id", Display.DEFAULT_DISPLAY)
    }
}
