package io.github.mangi.nexo.agent.virtualdisplay

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.view.Display
import android.view.Surface
import io.github.mangi.nexo.agent.device.DeviceToolContract
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedVirtualDisplayOps
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.mangi.nexo.agent.terminal.ShellProcessSupervisor
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedOpResult
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedVirtualDisplayOps
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.json.JSONObject
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Optional runtime hook connecting Stage 4B Virtual Display transport to Stage 4A
 * [PrivilegedVirtualDisplayOps] without hard-failing when the daemon is disconnected.
 */
internal object VirtualDisplayPrivilegedOpsBridge {
    @Volatile
    var opsProvider: ((Context) -> PrivilegedVirtualDisplayOps?)? = null

    fun resolve(context: Context?): PrivilegedVirtualDisplayOps? {
        val ctx = context?.applicationContext ?: return null
        opsProvider?.let { provider ->
            return runCatching { provider(ctx) }.getOrNull()?.takeIf { it.isServerConnected() }
        }
        return runCatching {
            NexoPrivilegedVirtualDisplayOps.default(ctx)
        }.getOrNull()?.takeIf { it.isServerConnected() }
    }
}

/**
 * Manages the underlying virtual display backend (in-process [DisplayManager] or Root
 * `app_process` bridge), RPC command dispatch, opportunistic [PrivilegedVirtualDisplayOps]
 * fast path, and task migration back to the main display.
 */
internal class VirtualDisplayBackendTransport {
    private var inProcessVirtualDisplay: VirtualDisplay? = null
    private var rootBridgeProcess: Process? = null
    private var rootSurfaceToken: String? = null
    private var processSupervisor: ShellProcessSupervisor? = null
    private val pendingRpcCommands = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()

    var currentBackend: VirtualDisplayBackend = VirtualDisplayBackend.NONE
        private set
    var currentFlagProfile: VirtualDisplayFlagProfile = VirtualDisplayFlagProfile.UNKNOWN
        private set

    data class InProcessDisplayCreation(
        val display: VirtualDisplay,
        val flagProfile: VirtualDisplayFlagProfile,
    )

    data class RootDisplayCreation(
        val displayId: Int,
        val flagProfile: VirtualDisplayFlagProfile,
    )

    fun isInProcessDisplayLocked(candidate: VirtualDisplay?): Boolean =
        candidate != null && currentBackend == VirtualDisplayBackend.IN_PROCESS && inProcessVirtualDisplay === candidate

    fun hasResourcesLocked(): Boolean = inProcessVirtualDisplay != null || rootBridgeProcess != null

    fun resetStateLocked() {
        currentBackend = VirtualDisplayBackend.NONE
        currentFlagProfile = VirtualDisplayFlagProfile.UNKNOWN
    }

    fun markInProcessLocked(display: VirtualDisplay, flagProfile: VirtualDisplayFlagProfile) {
        inProcessVirtualDisplay = display
        currentBackend = VirtualDisplayBackend.IN_PROCESS
        currentFlagProfile = flagProfile
    }

    fun markRootBridgeLocked(flagProfile: VirtualDisplayFlagProfile) {
        currentBackend = VirtualDisplayBackend.ROOT_BRIDGE
        currentFlagProfile = flagProfile
    }

    fun isDisplayHealthyLocked(context: Context, displayId: Int): Boolean {
        if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) return false
        if (currentBackend == VirtualDisplayBackend.ROOT_BRIDGE && rootBridgeProcess?.isAlive != true) {
            return false
        }
        val displayManager = context.getSystemService(DisplayManager::class.java) ?: return false
        return displayManager.getDisplay(displayId) != null
    }

    fun releaseResourcesLocked() {
        inProcessVirtualDisplay?.let { vd -> runCatching { vd.release() } }
        inProcessVirtualDisplay = null

        val bridge = rootBridgeProcess
        val supervisor = processSupervisor
        rootBridgeProcess = null
        processSupervisor = null
        rootSurfaceToken?.let(VirtualDisplaySurfaceRegistry::unregister)
        rootSurfaceToken = null
        if (bridge != null) {
            thread(name = "nexo-vd-bridge-cleanup", isDaemon = true) {
                runCatching {
                    bridge.outputStream.write("release\n".toByteArray(Charsets.UTF_8))
                    bridge.outputStream.flush()
                    bridge.outputStream.close()
                }
                if (supervisor != null) {
                    supervisor.beginClosing()
                    if (bridge.isAlive) supervisor.terminateAndReap(bridge) else supervisor.reapProcess(bridge)
                    supervisor.unregisterProcess(bridge)
                } else {
                    runCatching { bridge.destroyForcibly() }
                }
            }
        }
    }

    fun executeBridgeRpc(
        dispatchIfLeaseCurrent: ((() -> Unit) -> Boolean),
        cmd: String,
        params: JSONObject = JSONObject(),
        timeoutMs: Long = 2_500L,
    ): VirtualDisplayBridgeReply? {
        val reqId = UUID.randomUUID().toString()
        val future = CompletableFuture<JSONObject>()
        val line = JSONObject(params.toString()).put("id", reqId).put("cmd", cmd).toString() + "\n"
        try {
            var attempted = false
            var written = false
            dispatchIfLeaseCurrent {
                val process = rootBridgeProcess?.takeIf { it.isAlive } ?: return@dispatchIfLeaseCurrent
                pendingRpcCommands[reqId] = future
                attempted = true
                written = runCatching {
                    RunExecutionScope.current()?.recordDeviceExecution(
                        DeviceExecutionChannel.VIRTUAL_DISPLAY_RPC,
                        DeviceExecutionStage.REQUEST_STARTED,
                    )
                    process.outputStream.write(line.toByteArray(Charsets.UTF_8))
                    process.outputStream.flush()
                }.isSuccess
            }
            if (!attempted) return null
            val reply = if (written) {
                try {
                    future.get(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    null
                } catch (_: java.util.concurrent.TimeoutException) {
                    null
                } catch (_: java.util.concurrent.ExecutionException) {
                    null
                } catch (_: java.util.concurrent.CancellationException) {
                    null
                }
            } else {
                null
            }
            if (reply != null) {
                RunExecutionScope.current()?.recordDeviceExecution(
                    DeviceExecutionChannel.VIRTUAL_DISPLAY_RPC,
                    DeviceExecutionStage.REPLY_RECEIVED,
                )
            }
            return VirtualDisplayBridgeReply(reply)
        } finally {
            pendingRpcCommands.remove(reqId)
        }
    }

    fun tryPrivilegedInput(
        context: Context?,
        lease: VirtualDisplayLease?,
        dispatchIfLeaseCurrent: ((() -> Unit) -> Boolean),
        op: (PrivilegedVirtualDisplayOps, Int) -> PrivilegedOpResult,
    ): VirtualDisplayBridgeInput {
        val displayId = lease?.displayId ?: return VirtualDisplayBridgeInput.NOT_SENT
        val ops = VirtualDisplayPrivilegedOpsBridge.resolve(context) ?: return VirtualDisplayBridgeInput.NOT_SENT
        var result: PrivilegedOpResult? = null
        val dispatched = dispatchIfLeaseCurrent {
            result = runCatching { op(ops, displayId) }.getOrNull()
        }
        if (!dispatched || result == null) return VirtualDisplayBridgeInput.NOT_SENT
        val outcome = result!!
        return when {
            outcome.ok -> VirtualDisplayBridgeInput.SENT
            outcome.outcomeUnknown -> VirtualDisplayBridgeInput.UNKNOWN
            else -> VirtualDisplayBridgeInput.NOT_SENT
        }
    }

    fun tryPrivilegedTopPackage(context: Context?, displayId: Int): String? {
        if (!CanvasRoutingPolicy.isVirtualDisplay(displayId)) return null
        val ops = VirtualDisplayPrivilegedOpsBridge.resolve(context) ?: return null
        return runCatching { ops.queryTopPackageOnDisplay(displayId) }.getOrNull()?.takeIf(String::isNotBlank)
    }

    @SuppressLint("WrongConstant")
    fun tryCreateInProcessVirtualDisplay(
        appContext: Context,
        reader: ImageReader,
        callbackHandler: Handler,
        width: Int,
        height: Int,
        densityDpi: Int,
        candidates: List<Int>,
        onSurfaceStateChanged: (candidate: VirtualDisplay?, paused: Boolean, stopped: Boolean) -> Unit,
    ): InProcessDisplayCreation? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("Landroid/hardware/display/") }
        }
        val dm = appContext.getSystemService(DisplayManager::class.java) ?: return null
        for (flags in candidates) {
            if (!CanvasRoutingPolicy.destroysContentOnRemoval(flags)) continue
            var candidate: VirtualDisplay? = null
            val callback = object : VirtualDisplay.Callback() {
                override fun onPaused() = onSurfaceStateChanged(candidate, true, false)
                override fun onResumed() = onSurfaceStateChanged(candidate, false, false)
                override fun onStopped() = onSurfaceStateChanged(candidate, true, true)
            }
            val display = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val config = VirtualDisplayConfig.Builder(
                        CanvasRoutingPolicy.VIRTUAL_DISPLAY_NAME,
                        width,
                        height,
                        densityDpi,
                    )
                        .setSurface(reader.surface)
                        .setFlags(flags)
                        .build()
                    dm.createVirtualDisplay(config, callbackHandler, callback)
                } else {
                    dm.createVirtualDisplay(
                        CanvasRoutingPolicy.VIRTUAL_DISPLAY_NAME,
                        width,
                        height,
                        densityDpi,
                        reader.surface,
                        flags,
                        callback,
                        callbackHandler,
                    )
                }
            }.onFailure { failure ->
                AndroidAgentLogger.warnThrottled("vd_create_$flags") {
                    "Virtual display in-process rejected: flags=$flags type=${failure.safeLogType()}"
                }
            }.getOrNull()
            candidate = display
            val displayId = display?.display?.displayId ?: Display.INVALID_DISPLAY
            if (display != null && CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
                if (flags != CanvasRoutingPolicy.TRUSTED_INTERACTIVE_FLAGS) {
                    AndroidAgentLogger.warn("Virtual display in-process compatibility flags=$flags")
                }
                return InProcessDisplayCreation(display, CanvasRoutingPolicy.flagProfile(flags))
            }
            display?.let { runCatching { it.release() } }
        }
        return null
    }

    fun tryCreateRootBridgedVirtualDisplay(
        appContext: Context,
        surface: Surface,
        width: Int,
        height: Int,
        densityDpi: Int,
        rootAvailable: () -> Boolean,
    ): RootDisplayCreation? {
        val token = VirtualDisplaySurfaceRegistry.register(surface)
        val supervisor = ShellProcessSupervisor(rootAvailable = rootAvailable)
        val apkPath = appContext.applicationInfo.sourceDir
        val cmd = "CLASSPATH=${DeviceToolContract.quote(apkPath)} app_process /system/bin " +
            "io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayCommandMain"
        val process = supervisor.startShellProcess("root", cmd, mergeStderr = true)
        if (process == null) {
            VirtualDisplaySurfaceRegistry.unregister(token)
            AndroidAgentLogger.warn("Virtual display root bridge failed: process_unavailable")
            return null
        }

        val readyLatch = CountDownLatch(1)
        var resolvedDisplay: RootDisplayCreation? = null
        val rootFailure = AtomicReference<String?>(null)
        val payload = JSONObject()
            .put("action", "hold_display")
            .put("user_id", DeviceToolContract.appUserId(appContext))
            .put("surface_token", token)
            .put("width", width)
            .put("height", height)
            .put("density_dpi", densityDpi)
            .toString() + "\n"

        thread(name = "nexo-vd-bridge-stdout", isDaemon = true) {
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        val ready = VirtualDisplayCommandMain.parseDisplayReadyLine(line)
                        if (ready != null) {
                            resolvedDisplay = RootDisplayCreation(
                                ready.displayId,
                                CanvasRoutingPolicy.flagProfile(ready.flags),
                            )
                            readyLatch.countDown()
                        } else if (line.startsWith(VirtualDisplayCommandMain.CMD_PREFIX)) {
                            val reply = runCatching {
                                JSONObject(line.removePrefix(VirtualDisplayCommandMain.CMD_PREFIX))
                            }.getOrNull()
                            val id = reply?.optString("id").orEmpty()
                            if (id.isNotEmpty()) {
                                pendingRpcCommands.remove(id)?.complete(reply)
                            }
                        } else if (line.startsWith(VirtualDisplayCommandMain.RESULT_PREFIX)) {
                            val result = runCatching {
                                JSONObject(line.removePrefix(VirtualDisplayCommandMain.RESULT_PREFIX))
                            }.getOrNull()
                            val code = result?.optString("code").orEmpty()
                            rootFailure.set(code.takeIf { it.matches(Regex("[A-Z_]{1,48}")) } ?: "INVALID_BRIDGE_RESULT")
                            readyLatch.countDown()
                        }
                    }
                }
            }
            pendingRpcCommands.values.forEach { it.cancel(false) }
            pendingRpcCommands.clear()
            readyLatch.countDown()
        }

        val written = runCatching {
            process.outputStream.write(payload.toByteArray(Charsets.UTF_8))
            process.outputStream.flush()
            true
        }.getOrDefault(false)

        if (!written) {
            VirtualDisplaySurfaceRegistry.unregister(token)
            supervisor.beginClosing()
            supervisor.terminateAndReap(process)
            supervisor.unregisterProcess(process)
            return null
        }

        val awaited = runCatching { readyLatch.await(4, TimeUnit.SECONDS) }.getOrDefault(false)
        val displayCreation = resolvedDisplay
        if (!awaited || displayCreation == null || !CanvasRoutingPolicy.isVirtualDisplay(displayCreation.displayId)) {
            val reason = rootFailure.get() ?: if (awaited) "NO_DISPLAY_ID" else "TIMEOUT"
            AndroidAgentLogger.warn("Virtual display root bridge failed: $reason")
            VirtualDisplaySurfaceRegistry.unregister(token)
            supervisor.beginClosing()
            if (process.isAlive) supervisor.terminateAndReap(process) else supervisor.reapProcess(process)
            supervisor.unregisterProcess(process)
            return null
        }

        rootBridgeProcess = process
        processSupervisor = supervisor
        rootSurfaceToken = token
        return displayCreation
    }

    fun moveVirtualTaskToMainDisplay(
        context: Context,
        displayId: Int,
        packageName: String,
        rootAvailable: () -> Boolean,
    ): VirtualDisplayMoveResult {
        if (packageName.isBlank() || !CanvasRoutingPolicy.isVirtualDisplay(displayId)) return VirtualDisplayMoveResult.UNAVAILABLE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                HiddenApiBypass.addHiddenApiExemptions("Landroid/app/ActivityTaskManager", "Landroid/app/IActivityTaskManager")
            }
        }
        val direct = VirtualDisplayTaskMove.move(displayId, packageName)
        if (direct.result != VirtualDisplayMoveResult.UNAVAILABLE) return direct.result

        // Opportunistic Stage 4A PrivilegedVirtualDisplayOps fast path before spawning one-shot app_process.
        VirtualDisplayPrivilegedOpsBridge.resolve(context)?.let { ops ->
            val opResult = runCatching {
                ops.movePackageTaskToDisplay(displayId, packageName, Display.DEFAULT_DISPLAY)
            }.getOrNull()
            if (opResult != null) {
                when {
                    opResult.ok -> return VirtualDisplayMoveResult.MOVED
                    opResult.outcomeUnknown -> return VirtualDisplayMoveResult.UNCONFIRMED
                }
            }
        }

        if (rootAvailable()) {
            val apkPath = context.applicationInfo.sourceDir
            val cmd = "CLASSPATH=${DeviceToolContract.quote(apkPath)} app_process /system/bin " +
                "io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayCommandMain"
            val req = JSONObject()
                .put("action", "move_to_main")
                .put("display_id", displayId)
                .put("package_name", packageName)
                .toString() + "\n"
            val supervisor = ShellProcessSupervisor(rootAvailable = rootAvailable)
            val proc = supervisor.startShellProcess("root", cmd, mergeStderr = true)
            if (proc != null) {
                val outputReader = Executors.newSingleThreadExecutor { action ->
                    Thread(action, "nexo-vd-handoff-output").apply { isDaemon = true }
                }
                val output = outputReader.submit<String> {
                    proc.inputStream.bufferedReader().use { reader ->
                        val buffer = CharArray(2_048)
                        val result = StringBuilder()
                        while (result.length < 32_768) {
                            val count = reader.read(buffer, 0, minOf(buffer.size, 32_768 - result.length))
                            if (count < 0) break
                            result.append(buffer, 0, count)
                        }
                        result.toString()
                    }
                }
                val rootResult = try {
                    proc.outputStream.write(req.toByteArray(Charsets.UTF_8))
                    proc.outputStream.flush()
                    proc.outputStream.close()
                    if (!proc.waitFor(4, TimeUnit.SECONDS)) throw java.util.concurrent.TimeoutException()
                    val out = output.get(250L, TimeUnit.MILLISECONDS)
                    val json = VirtualDisplayCommandMain.parseMoveResultOutput(out)
                    when {
                        json?.optBoolean("ok") == true && json.optInt("task_id", -1) > 0 &&
                            json.optInt("target_display_id", -1) == Display.DEFAULT_DISPLAY -> VirtualDisplayMoveResult.MOVED
                        json?.optString("code") in setOf("TASK_NOT_FOUND", "MOVE_UNAVAILABLE") -> VirtualDisplayMoveResult.UNAVAILABLE
                        else -> VirtualDisplayMoveResult.UNCONFIRMED
                    }
                } catch (_: Throwable) {
                    VirtualDisplayMoveResult.UNCONFIRMED
                } finally {
                    supervisor.beginClosing()
                    if (proc.isAlive) supervisor.terminateAndReap(proc) else supervisor.reapProcess(proc)
                    supervisor.unregisterProcess(proc)
                    output.cancel(true)
                    outputReader.shutdownNow()
                }
                return rootResult
            }
        }
        return VirtualDisplayMoveResult.UNAVAILABLE
    }
}
