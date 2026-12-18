package io.github.mangi.nexo.agent.device.privileged

import android.app.TaskInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedOpResult
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTaskInfo
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

interface PrivilegedSystemOperations {
    val uid: Int
    val tier: PrivilegedTier

    fun captureScreenshotPng(displayId: Int): Pair<ByteArray?, String>
    fun injectTap(displayId: Int, x: Int, y: Int): PrivilegedOpResult
    fun injectLongPress(displayId: Int, x: Int, y: Int, durationMs: Int): PrivilegedOpResult
    fun injectSwipe(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): PrivilegedOpResult
    fun injectKey(displayId: Int, keyCode: Int, metaState: Int = 0): PrivilegedOpResult
    fun injectText(displayId: Int, text: String): PrivilegedOpResult
    fun queryTopActivity(displayId: Int): Map<String, String>
    fun queryTasks(displayId: Int?): List<PrivilegedTaskInfo>
    fun moveTaskToDisplay(taskId: Int, targetDisplayId: Int, sourceDisplayId: Int?, packageName: String?): PrivilegedOpResult
    fun grantPermission(packageName: String, permission: String, userId: Int): PrivilegedOpResult
    fun installPackage(apkPath: String, replaceExisting: Boolean, grantPermissions: Boolean): PrivilegedOpResult
    fun queryPackages(packageFilter: String?): List<String>
    fun execShell(command: String, timeoutMs: Long, maxOutputBytes: Int): PrivilegedOpResult
}

data class ClipboardWriteOutcome(
    val succeeded: Boolean,
    val previousClip: ClipData? = null,
    val errorMessage: String = "",
)

class ClipboardPasteException(
    val code: String,
    override val message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * Safely executes clipboard write -> KEYCODE_PASTE -> clipboard restore on a dedicated looped thread.
 * Guarantees [injectPasteKey] is NEVER called if posting failed, [latch.await] timed out, or the
 * clipboard write threw / failed verification.
 */
fun executeClipboardPaste(
    postOnClipboardThread: (() -> Unit) -> Boolean,
    writeClipboard: () -> ClipboardWriteOutcome,
    restoreClipboard: (ClipData?) -> Unit,
    injectPasteKey: () -> Unit,
    timeoutMs: Long = 1_500L,
    prePasteDelayMs: Long = 45L,
    postPasteDelayMs: Long = 60L,
    restoreTimeoutMs: Long = 500L,
) {
    val latch = CountDownLatch(1)
    var outcome: ClipboardWriteOutcome? = null
    var writeError: Throwable? = null
    val posted = postOnClipboardThread {
        try {
            outcome = writeClipboard()
        } catch (t: Throwable) {
            writeError = t
        } finally {
            latch.countDown()
        }
    }
    if (!posted) {
        throw ClipboardPasteException("CLIPBOARD_POST_FAILED", "Clipboard worker thread rejected write task")
    }
    val completed = latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
    if (!completed) {
        throw ClipboardPasteException("CLIPBOARD_WRITE_TIMEOUT", "Clipboard write timed out after ${timeoutMs}ms")
    }
    writeError?.let { failure ->
        if (failure is ClipboardPasteException) throw failure
        throw ClipboardPasteException(
            "CLIPBOARD_WRITE_FAILED",
            failure.message ?: failure.javaClass.simpleName,
            failure,
        )
    }
    val confirmed = outcome
    if (confirmed == null || !confirmed.succeeded) {
        throw ClipboardPasteException(
            "CLIPBOARD_WRITE_FAILED",
            confirmed?.errorMessage?.ifBlank { null } ?: "Clipboard write was not confirmed",
        )
    }
    try {
        if (prePasteDelayMs > 0L) Thread.sleep(prePasteDelayMs)
        injectPasteKey()
        if (postPasteDelayMs > 0L) Thread.sleep(postPasteDelayMs)
    } finally {
        confirmed.previousClip?.let { saved ->
            val restoreLatch = CountDownLatch(1)
            val restorePosted = postOnClipboardThread {
                try {
                    runCatching { restoreClipboard(saved) }
                } finally {
                    restoreLatch.countDown()
                }
            }
            if (restorePosted) {
                runCatching { restoreLatch.await(restoreTimeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS) }
            }
        }
    }
}

/**
 * Hidden-API system executors running inside `NexoPrivilegedServerMain` (`uid=0` or `uid=2000`).
 */
class AndroidPrivilegedSystemOps(
    override val uid: Int,
    override val tier: PrivilegedTier,
) : PrivilegedSystemOperations, AutoCloseable {

    private val executorTag: String = "privileged_server_${tier.wireName}"
    private val clipboardLock = Any()
    @Volatile private var clipboardThread: HandlerThread? = null
    @Volatile private var clipboardHandler: Handler? = null

    private fun ensureClipboardHandler(): Handler = synchronized(clipboardLock) {
        clipboardHandler?.takeIf { clipboardThread?.isAlive == true }?.let { return it }
        val thread = HandlerThread("NexoPrivClipboard").apply {
            isDaemon = true
            start()
        }
        val looper = thread.looper ?: throw UnsupportedOperationException("Clipboard HandlerThread looper unavailable")
        clipboardThread = thread
        Handler(looper).also { clipboardHandler = it }
    }

    override fun close() {
        synchronized(clipboardLock) {
            val thread = clipboardThread
            clipboardThread = null
            clipboardHandler = null
            runCatching { thread?.quitSafely() }
        }
    }

    override fun captureScreenshotPng(displayId: Int): Pair<ByteArray?, String> {
        if (displayId == Display.DEFAULT_DISPLAY) {
            runCatching { captureViaSurfaceControlMemory() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it to "" }
        }
        return captureViaStreamingScreencap(displayId)
    }

    private fun captureViaSurfaceControlMemory(): ByteArray? {
        val token = resolvePhysicalDisplayToken() ?: return null
        val bufferObj = captureScreenCaptureApi34(token) ?: captureSurfaceControlApi33(token) ?: return null
        val bitmap = extractBitmapFromScreenshotBuffer(bufferObj) ?: return null
        return try {
            val soft = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
                ?: return null
            try {
                ByteArrayOutputStream(256 * 1024).use { out ->
                    if (soft.compress(Bitmap.CompressFormat.PNG, 100, out)) out.toByteArray() else null
                }
            } finally { if (soft !== bitmap) soft.recycle() }
        } finally {
            bitmap.recycle()
            runCatching {
                val hb = bufferObj.javaClass.methods.firstOrNull { it.name == "getHardwareBuffer" && it.parameterCount == 0 }?.invoke(bufferObj)
                (hb as? HardwareBuffer)?.close()
            }
        }
    }

    private fun resolvePhysicalDisplayToken(): IBinder? {
        runCatching {
            val dc = Class.forName("com.android.server.display.DisplayControl")
            val ids = dc.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                (dc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType).invoke(null, ids[0]) as? IBinder)?.let { return it }
            }
        }
        runCatching {
            val sc = Class.forName("android.view.SurfaceControl")
            sc.methods.firstOrNull { it.name == "getInternalDisplayToken" && it.parameterCount == 0 }
                ?.let { (it.invoke(null) as? IBinder)?.let { token -> return token } }
            val ids = sc.methods.firstOrNull { it.name == "getPhysicalDisplayIds" && it.parameterCount == 0 }?.invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                (sc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType).invoke(null, ids[0]) as? IBinder)?.let { return it }
            }
        }
        return null
    }

    private fun captureScreenCaptureApi34(token: IBinder): Any? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        return runCatching {
            val sc = Class.forName("android.window.ScreenCapture")
            val builderClass = Class.forName("android.window.ScreenCapture\$DisplayCaptureArgs\$Builder")
            val args = builderClass.getMethod("build").invoke(builderClass.getConstructor(IBinder::class.java).newInstance(token))
            sc.getMethod("captureDisplay", Class.forName("android.window.ScreenCapture\$DisplayCaptureArgs")).invoke(null, args)
        }.getOrNull()
    }

    private fun captureSurfaceControlApi33(token: IBinder): Any? = runCatching {
        val sc = Class.forName("android.view.SurfaceControl")
        val builderClass = Class.forName("android.view.SurfaceControl\$DisplayCaptureArgs\$Builder")
        val args = builderClass.getMethod("build").invoke(builderClass.getConstructor(IBinder::class.java).newInstance(token))
        sc.getMethod("captureDisplay", Class.forName("android.view.SurfaceControl\$DisplayCaptureArgs")).invoke(null, args)
    }.getOrNull()

    private fun extractBitmapFromScreenshotBuffer(bufferObj: Any): Bitmap? {
        runCatching {
            (bufferObj.javaClass.methods.firstOrNull { it.name == "asBitmap" && it.parameterCount == 0 }?.invoke(bufferObj) as? Bitmap)?.let { return it }
        }
        return runCatching {
            val hb = bufferObj.javaClass.getMethod("getHardwareBuffer").invoke(bufferObj) as? HardwareBuffer ?: return null
            val cs = runCatching { bufferObj.javaClass.getMethod("getColorSpace").invoke(bufferObj) as? android.graphics.ColorSpace }.getOrNull()
            Bitmap.wrapHardwareBuffer(hb, cs)
        }.getOrNull()
    }

    private fun captureViaStreamingScreencap(displayId: Int): Pair<ByteArray?, String> {
        val argv = if (displayId > Display.DEFAULT_DISPLAY) listOf("/system/bin/screencap", "-p", "-d", displayId.toString())
        else listOf("/system/bin/screencap", "-p")
        val process = runCatching { ProcessBuilder(argv).redirectErrorStream(false).start() }.getOrElse { return null to "SCREENCAP_START_FAILED" }
        return try {
            val bytes = readStreamBounded(process.inputStream, MAX_SCREENSHOT_BYTES)
            if (!process.waitFor(SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly(); return null to "SCREENCAP_TIMEOUT"
            }
            if (process.exitValue() != 0 || bytes.isEmpty()) null to "SCREENCAP_FAILED" else bytes to ""
        } catch (_: Throwable) {
            null to "SCREENCAP_EXCEPTION"
        } finally { runCatching { process.destroyForcibly() } }
    }

    override fun injectTap(displayId: Int, x: Int, y: Int): PrivilegedOpResult =
        runInputOp { injectTouch(displayId, x.toFloat(), y.toFloat(), holdMs = 35L) }

    override fun injectLongPress(displayId: Int, x: Int, y: Int, durationMs: Int): PrivilegedOpResult =
        runInputOp { injectTouch(displayId, x.toFloat(), y.toFloat(), holdMs = durationMs.toLong().coerceIn(200L, 4_000L)) }

    override fun injectSwipe(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): PrivilegedOpResult =
        runInputOp {
            val duration = durationMs.toLong().coerceIn(80L, 3_000L)
            val fx1 = x1.toFloat(); val fy1 = y1.toFloat(); val fx2 = x2.toFloat(); val fy2 = y2.toFloat()
            val downTime = SystemClock.uptimeMillis()
            obtainAndInjectTouch(displayId, downTime, downTime, MotionEvent.ACTION_DOWN, fx1, fy1)
            val steps = (duration / 16L).toInt().coerceIn(5, 45)
            val stepSleep = (duration / steps).coerceAtLeast(8L)
            for (i in 1..steps) {
                Thread.sleep(stepSleep)
                val f = i.toFloat() / steps
                obtainAndInjectTouch(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, fx1 + (fx2 - fx1) * f, fy1 + (fy2 - fy1) * f)
            }
            obtainAndInjectTouch(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, fx2, fy2)
        }

    override fun injectKey(displayId: Int, keyCode: Int, metaState: Int): PrivilegedOpResult =
        runInputOp { injectKeyDirect(displayId, keyCode, metaState) }

    override fun injectText(displayId: Int, text: String): PrivilegedOpResult = runInputOp {
        require(text.isNotEmpty() && text.length <= 4_000) { "Invalid text length" }
        if (text.all { it.code in 0x20..0x7E }) {
            val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray())
            if (events != null && events.isNotEmpty()) {
                for (event in events) injectInputEvent(event, displayId)
                return@runInputOp
            }
        }
        pasteUtf8ViaClipboard(displayId, text)
    }

    private fun runInputOp(block: () -> Unit): PrivilegedOpResult = runCatching {
        block(); PrivilegedOpResult(ok = true, executor = executorTag)
    }.getOrElse { failure ->
        val code = when (failure) {
            is ClipboardPasteException -> failure.code
            is UnsupportedOperationException -> "INPUT_UNSUPPORTED"
            else -> "INPUT_INJECT_FAILED"
        }
        PrivilegedOpResult(false, code, failure.message ?: failure.javaClass.simpleName, executor = executorTag)
    }

    private fun injectTouch(displayId: Int, x: Float, y: Float, holdMs: Long) {
        val downTime = SystemClock.uptimeMillis()
        obtainAndInjectTouch(displayId, downTime, downTime, MotionEvent.ACTION_DOWN, x, y)
        Thread.sleep(holdMs.coerceIn(20L, 4_000L))
        obtainAndInjectTouch(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y)
    }

    private fun obtainAndInjectTouch(displayId: Int, downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            injectInputEvent(event, displayId)
        } finally { event.recycle() }
    }

    private fun injectKeyDirect(displayId: Int, keyCode: Int, metaState: Int) {
        val now = SystemClock.uptimeMillis()
        injectInputEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM), displayId)
        injectInputEvent(KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM), displayId)
    }

    private fun injectInputEvent(event: InputEvent, displayId: Int) {
        if (displayId != Display.DEFAULT_DISPLAY) {
            InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, displayId)
        }
        val managerClass = runCatching { Class.forName("android.hardware.input.InputManagerGlobal") }.getOrNull()
            ?: android.hardware.input.InputManager::class.java
        val instance = managerClass.getMethod("getInstance").invoke(null) ?: throw UnsupportedOperationException("InputManager unavailable")
        val inject = managerClass.methods.firstOrNull {
            it.name == "injectInputEvent" && it.parameterCount == 2 &&
                InputEvent::class.java.isAssignableFrom(it.parameterTypes[0]) && it.parameterTypes[1] == Int::class.javaPrimitiveType
        } ?: throw UnsupportedOperationException("injectInputEvent unavailable")
        val ok = inject.invoke(instance, event, INJECT_MODE_WAIT_FOR_FINISH) as? Boolean ?: false
        if (!ok) error("injectInputEvent rejected")
    }

    private fun pasteUtf8ViaClipboard(displayId: Int, text: String) {
        val systemContext = runCatching {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("getSystemContext").invoke(at.getMethod("systemMain").invoke(null)) as Context
        }.getOrNull() ?: throw UnsupportedOperationException("System context unavailable")
        val handler = ensureClipboardHandler()
        var resolvedClipboard: ClipboardManager? = null
        executeClipboardPaste(
            postOnClipboardThread = { action -> handler.post(action) },
            writeClipboard = {
                val clipboard = resolvedClipboard
                    ?: systemContext.getSystemService(ClipboardManager::class.java)
                    ?: throw UnsupportedOperationException("Clipboard unavailable")
                resolvedClipboard = clipboard
                val previous = runCatching { clipboard.primaryClip }.getOrNull()
                clipboard.setPrimaryClip(ClipData.newPlainText("nexo_priv", text))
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
            injectPasteKey = { injectKeyDirect(displayId, KeyEvent.KEYCODE_PASTE, 0) },
        )
    }

    override fun queryTopActivity(displayId: Int): Map<String, String> {
        runCatching {
            val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null) ?: return@runCatching
            val infos = atm.javaClass.methods.firstOrNull { it.name == "getAllRootTaskInfosOnDisplay" && it.parameterCount == 1 }
                ?.invoke(atm, displayId) as? List<*>
            infos?.forEach { item ->
                if (item != null && runCatching { item.javaClass.getField("visible").getBoolean(item) }.getOrDefault(true)) {
                    val top = runCatching { item.javaClass.getField("topActivity").get(item) as? ComponentName }.getOrNull()
                    if (top != null && top.packageName.isNotBlank()) {
                        return mapOf("package" to top.packageName, "component" to top.flattenToShortString(), "display_id" to "$displayId")
                    }
                }
            }
        }
        val fallback = queryTasks(displayId).firstOrNull { it.visible && it.packageName.isNotBlank() } ?: return emptyMap()
        return mapOf("package" to fallback.packageName, "component" to fallback.topActivity.ifBlank { fallback.packageName }, "display_id" to "${fallback.displayId}")
    }

    override fun queryTasks(displayId: Int?): List<PrivilegedTaskInfo> = runCatching {
        val atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null) ?: return emptyList()
        val methods = atm.javaClass.methods
        val getTasks = listOf(4, 3, 1).firstNotNullOfOrNull { c -> methods.firstOrNull { it.name == "getTasks" && it.parameterCount == c } } ?: return emptyList()
        val displayField = runCatching { TaskInfo::class.java.getField("displayId") }.getOrNull()
        val visibleField = runCatching { TaskInfo::class.java.getField("isVisible") }.getOrNull()
        val raw = when (getTasks.parameterCount) {
            4 -> getTasks.invoke(atm, 50, false, false, Display.INVALID_DISPLAY)
            3 -> getTasks.invoke(atm, 50, false, false)
            else -> getTasks.invoke(atm, 50)
        } as? List<*> ?: return emptyList()
        raw.filterIsInstance<TaskInfo>().mapNotNull { info ->
            val infoDisplay = runCatching { displayField?.getInt(info) }.getOrNull() ?: Display.DEFAULT_DISPLAY
            if (displayId != null && infoDisplay != displayId) return@mapNotNull null
            val comp = info.topActivity ?: info.baseActivity
            PrivilegedTaskInfo(info.taskId, infoDisplay, comp?.packageName.orEmpty(), comp?.flattenToShortString().orEmpty(), runCatching { visibleField?.getBoolean(info) }.getOrNull() ?: true)
        }
    }.getOrDefault(emptyList())

    override fun moveTaskToDisplay(taskId: Int, targetDisplayId: Int, sourceDisplayId: Int?, packageName: String?): PrivilegedOpResult {
        val resolvedTaskId = if (taskId > 0) taskId else {
            val pkg = packageName?.trim().orEmpty()
            if (pkg.isEmpty()) return PrivilegedOpResult(false, "INVALID_ARGUMENT", "task_id or package_name required", executor = executorTag)
            val candidates = queryTasks(sourceDisplayId).filter { it.taskId > 0 }
            val matchingPkg = candidates.filter { it.packageName == pkg }
            val selected = matchingPkg.firstOrNull { it.visible }
                ?: matchingPkg.firstOrNull()
                ?: if (sourceDisplayId != null && sourceDisplayId > Display.DEFAULT_DISPLAY) {
                    candidates.firstOrNull { it.visible } ?: candidates.firstOrNull()
                } else null
            selected?.taskId
                ?: return PrivilegedOpResult(false, "TASK_NOT_FOUND", "Unable to resolve task for $pkg", executor = executorTag)
        }
        val atm = runCatching { Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null) }.getOrNull()
            ?: return PrivilegedOpResult(false, "ATM_UNAVAILABLE", "ActivityTaskManager unavailable", executor = executorTag)
        val moveMethod = atm.javaClass.methods.firstOrNull { it.name == "moveRootTaskToDisplay" && it.parameterCount == 2 }
            ?: return PrivilegedOpResult(false, "MOVE_UNSUPPORTED", "moveRootTaskToDisplay unavailable", executor = executorTag)
        try {
            moveMethod.invoke(atm, resolvedTaskId, targetDisplayId)
        } catch (e: InvocationTargetException) {
            return PrivilegedOpResult(false, if (e.cause is SecurityException) "SECURITY_DENIED" else "MOVE_FAILED", e.cause?.message.orEmpty(), executor = executorTag)
        } catch (t: Throwable) {
            return PrivilegedOpResult(false, "MOVE_FAILED", t.message ?: t.javaClass.simpleName, executor = executorTag)
        }
        if (queryTasks(targetDisplayId).none { it.taskId == resolvedTaskId }) {
            return PrivilegedOpResult(false, "MOVE_UNCONFIRMED", "Task $resolvedTaskId not confirmed on display $targetDisplayId", outcomeUnknown = true, executor = executorTag, extra = mapOf("task_id" to "$resolvedTaskId"))
        }
        runCatching { atm.javaClass.methods.firstOrNull { it.name == "setFocusedRootTask" && it.parameterCount == 1 }?.invoke(atm, resolvedTaskId) }
        return PrivilegedOpResult(true, "MOVED", executor = executorTag, extra = mapOf("task_id" to "$resolvedTaskId", "target_display_id" to "$targetDisplayId"))
    }

    override fun grantPermission(packageName: String, permission: String, userId: Int): PrivilegedOpResult {
        if (!SAFE_IDENTIFIER_REGEX.matches(packageName) || !SAFE_IDENTIFIER_REGEX.matches(permission)) {
            return PrivilegedOpResult(false, "INVALID_ARGUMENT", "Invalid package or permission name", executor = executorTag)
        }
        val effectiveUser = userId.coerceIn(0, 21_474)
        val binderOk = runCatching {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "package") as? IBinder ?: return@runCatching false
            val ipm = Class.forName("android.content.pm.IPackageManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return@runCatching false
            val grant = ipm.javaClass.methods.firstOrNull { it.name == "grantRuntimePermission" && it.parameterCount == 3 } ?: return@runCatching false
            grant.invoke(ipm, packageName, permission, effectiveUser); true
        }.getOrDefault(false)
        if (binderOk) return PrivilegedOpResult(ok = true, code = "GRANTED", executor = executorTag)
        return runArgvProcess(listOf("/system/bin/cmd", "package", "grant", "--user", "$effectiveUser", packageName, permission), 8_000L, 16 * 1024)
    }

    override fun installPackage(apkPath: String, replaceExisting: Boolean, grantPermissions: Boolean): PrivilegedOpResult {
        val file = File(apkPath)
        if (!file.isFile || !file.canRead()) return PrivilegedOpResult(false, "APK_NOT_FOUND", "APK path not readable", executor = executorTag)
        val argv = buildList {
            add("/system/bin/cmd"); add("package"); add("install")
            if (replaceExisting) add("-r"); if (grantPermissions) add("-g"); add(file.absolutePath)
        }
        return runArgvProcess(argv, 30_000L, 32 * 1024)
    }

    override fun queryPackages(packageFilter: String?): List<String> {
        val res = runArgvProcess(listOf("/system/bin/cmd", "package", "list", "packages"), 8_000L, 512 * 1024)
        if (!res.ok) return emptyList()
        val filter = packageFilter?.trim().orEmpty()
        return res.extra["stdout"].orEmpty().lineSequence().map { it.removePrefix("package:").trim() }
            .filter { it.isNotEmpty() && (filter.isEmpty() || it.contains(filter, ignoreCase = true)) }.toList()
    }

    override fun execShell(command: String, timeoutMs: Long, maxOutputBytes: Int): PrivilegedOpResult {
        if (command.isBlank() || command.length > 8_192) return PrivilegedOpResult(false, "INVALID_COMMAND", "Command empty or too long", executor = executorTag)
        return runArgvProcess(listOf("/system/bin/sh", "-c", command), timeoutMs.coerceIn(500L, 30_000L), maxOutputBytes.coerceIn(1_024, 2 * 1024 * 1024))
    }

    private fun runArgvProcess(argv: List<String>, timeoutMs: Long, maxOutputBytes: Int): PrivilegedOpResult {
        val process = runCatching { ProcessBuilder(argv).redirectErrorStream(false).start() }
            .getOrElse { return PrivilegedOpResult(false, "PROCESS_START_FAILED", it.message.orEmpty(), executor = executorTag) }
        val pool = Executors.newFixedThreadPool(2)
        return try {
            val outFuture = pool.submit<ByteArray> { readStreamBounded(process.inputStream, maxOutputBytes) }
            val errFuture = pool.submit<ByteArray> { readStreamBounded(process.errorStream, maxOutputBytes) }
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                return PrivilegedOpResult(false, "TIMEOUT", "Command timed out after ${timeoutMs}ms", outcomeUnknown = true, executor = executorTag)
            }
            val exitCode = process.exitValue()
            val stdout = runCatching { outFuture.get(1_500L, TimeUnit.MILLISECONDS) }.getOrDefault(ByteArray(0)).toString(StandardCharsets.UTF_8)
            val stderr = runCatching { errFuture.get(1_500L, TimeUnit.MILLISECONDS) }.getOrDefault(ByteArray(0)).toString(StandardCharsets.UTF_8)
            PrivilegedOpResult(
                ok = exitCode == 0,
                code = if (exitCode == 0) "OK" else "EXIT_$exitCode",
                message = if (exitCode == 0) "" else stderr.ifBlank { stdout }.take(240),
                executor = executorTag,
                extra = mapOf("exit_code" to "$exitCode", "stdout" to stdout, "stderr" to stderr),
            )
        } finally { runCatching { process.destroyForcibly() }; pool.shutdownNow() }
    }

    private fun readStreamBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 32 * 1024))
        val buffer = ByteArray(8 * 1024)
        input.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                val remaining = maxBytes - out.size()
                if (remaining > 0) out.write(buffer, 0, minOf(read, remaining))
            }
        }
        return out.toByteArray()
    }

    private companion object {
        const val INJECT_MODE_WAIT_FOR_FINISH = 2
        const val MAX_SCREENSHOT_BYTES = 14 * 1024 * 1024
        const val SCREENSHOT_TIMEOUT_MS = 6_000L
        val SAFE_IDENTIFIER_REGEX = Regex("[A-Za-z0-9_.-]{1,192}")
    }
}
