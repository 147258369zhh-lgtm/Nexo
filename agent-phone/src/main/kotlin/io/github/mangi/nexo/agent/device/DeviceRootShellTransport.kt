package io.github.mangi.nexo.agent.device

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.view.Display
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityClient
import io.github.mangi.nexo.agent.device.privileged.PrivilegedDeviceBridge
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.mangi.nexo.agent.terminal.ShellProcessSupervisor
import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.core.AgentLogger
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject

fun interface DeviceImeInput {
    fun tryInjectText(
        context: Context?,
        text: String,
        replaceExisting: Boolean,
        canContinue: () -> Boolean,
        runRoot: (String) -> Pair<Int, String>,
    ): Boolean
}

data class ShellTextResult(
    val exitCode: Int,
    val output: String,
    val outcomeUnknown: Boolean = false,
) {
    fun unknownOutcomeMessage(): String =
        if (output == "ROOT_OUTCOME_UNKNOWN") {
            "Root 授权已撤销，动作可能已经执行。请先重新观察，避免重复操作。"
        } else {
            WIRELESS_ADB_OUTCOME_UNKNOWN
        }

    companion object {
        const val WIRELESS_ADB_OUTCOME_UNKNOWN =
            "无线调试连接中断，动作可能已经执行。请先重新观察，避免重复操作。"
    }
}

internal data class ShellBytesResult(val exitCode: Int, val output: ByteArray, val stderr: String)

internal data class ProcessBytesResult(
    val exitCode: Int,
    val output: ByteArray,
    val stderr: ByteArray,
    val stderrComplete: Boolean = false,
    val outcomeUnknown: Boolean = false,
)

/**
 * Supervised Root `su` + Wireless ADB shell transport, window/display queries,
 * shell input execution, and Root scroll verification extracted from [RootShellDeviceController].
 */
class DeviceRootShellTransport(
    private val logger: AgentLogger,
    private val rootAvailable: () -> Boolean,
    private val context: Context?,
    private val suTextRunnerOverride: ((command: String, timeoutSeconds: Long) -> ShellTextResult)? = null,
    private val uiNodesDumperOverride: ((maxNodes: Int, displayId: Int) -> List<RootShellDeviceController.UiNode>)? = null,
    private val rootImeOverride: ((text: String, replaceExisting: Boolean) -> ShellTextResult)? = null,
    private val ime: DeviceImeInput,
) : AutoCloseable {

    private val processSupervisor = ShellProcessSupervisor(rootAvailable = rootAvailable)

    internal val isClosing: Boolean get() = processSupervisor.isClosing

    internal fun canUseShell(displayId: Int): Boolean =
        rootAvailable() ||
            (displayId == Display.DEFAULT_DISPLAY && context?.let(WirelessAdbRuntime::canAttemptConnection) == true)

    internal fun inputCommandPrefix(displayId: Int): String =
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) "input -d $displayId" else "input"

    internal fun dumpUiNodes(maxNodes: Int, displayId: Int = Display.DEFAULT_DISPLAY): List<RootShellDeviceController.UiNode> {
        uiNodesDumperOverride?.let { return it(maxNodes, displayId) }
        val result = dumpUiXml(displayId) ?: return emptyList()
        if (result.exitCode != 0 || result.output.isBlank()) {
            logger.warn("Agent device action=dump_ui outcome=failed exitCode=${result.exitCode} outputChars=${result.output.length}")
            return emptyList()
        }
        return UiAutomatorDumpParser.parseUiNodes(result.output, maxNodes)
    }

    internal fun focusedWindow(privilegedBridge: PrivilegedDeviceBridge): JSONObject {
        privilegedBridge.tryQueryTopWindow(Display.DEFAULT_DISPLAY)?.let { return it }
        val useRoot = rootAvailable()
        val output = if (useRoot) {
            runSuText("dumpsys window", timeoutSeconds = 8).output
        } else {
            val read = context?.let(WirelessAdbRuntime::readWindowState)
            if (read == null || !read.ok || read.stdout.isEmpty()) {
                return JSONObject().put("source", "unavailable").put("code", read?.readFailureCode())
            }
            read.outputText()
        }
        if (output.isBlank()) return JSONObject().put("source", "unavailable")
        val focused = FocusedWindowParser.parse(output)
        return JSONObject()
            .put("source", if (useRoot) "root" else "wireless_adb")
            .put("raw", focused?.rawLine?.take(240).orEmpty())
            .put("component", focused?.component.orEmpty())
            .put("package", focused?.packageName.orEmpty())
    }

    internal fun screenSize(
        displayId: Int,
        guiLease: VirtualDisplayLease?,
        accessibility: AgentAccessibilityClient?,
    ): Pair<Int, Int> {
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            val vd = VirtualDisplayController.snapshotFor(guiLease)
            if (vd?.active == true && vd.displayId == displayId && vd.width > 0 && vd.height > 0) {
                return vd.width to vd.height
            }
        }
        accessibility?.displaySize(displayId)?.let { return it }
        val output = if (rootAvailable()) {
            runSuText("wm size", timeoutSeconds = 5).output
        } else {
            val read = context?.let(WirelessAdbRuntime::readDisplaySize) ?: throw DeviceControlUnavailableException()
            if (!read.ok || read.stdout.isEmpty()) throw DeviceControlUnavailableException(read.readFailureCode())
            read.outputText()
        }
        if (output.isBlank()) throw DeviceControlUnavailableException()
        return AndroidDisplaySizeParser.parse(output) ?: error("无法读取屏幕尺寸：${output.take(160)}")
    }

    internal fun executeInputCommandJson(
        command: String,
        tool: String,
        lease: VirtualDisplayLease? = null,
        onSettled: (String) -> Unit,
    ): String {
        val result = runInputCommand(command, timeoutSeconds = 8, lease = lease)
        if (result.output == "GUI_DISPLAY_LEASE_REJECTED" && result.exitCode == -1) {
            return RootDeviceJsonFormatter.leaseRejectionJson(tool, lease)
        }
        if (result.outcomeUnknown) return RootDeviceJsonFormatter.errorJson("ACTION_OUTCOME_UNKNOWN", result.unknownOutcomeMessage())
        if (result.output in setOf("ROOT_REVOKED", "WIRELESS_ADB_REVOKED")) {
            return RootDeviceJsonFormatter.errorJson(result.output, result.output)
        }
        if (result.output == "ROOT_REQUIRED" && result.exitCode == -1) return RootDeviceJsonFormatter.rootRequired()
        return when (ShellActionOutcomePolicy.classify(result.exitCode)) {
            ShellActionOutcomePolicy.Outcome.SUCCEEDED -> {
                if (lease == null) onSettled(tool)
                JSONObject().put("ok", true).put("tool", tool).toString()
            }
            ShellActionOutcomePolicy.Outcome.TIMED_OUT -> RootDeviceJsonFormatter.errorJson(
                "ACTION_OUTCOME_UNKNOWN", "Root 动作命令超时，动作可能已经执行；请先重新观察，避免重复操作",
            )
            ShellActionOutcomePolicy.Outcome.FAILED ->
                RootDeviceJsonFormatter.errorJson("COMMAND_FAILED", result.output.ifBlank { "exit=${result.exitCode}" })
        }
    }

    internal fun executeRootScroll(
        tool: String,
        direction: ScrollDirection,
        bounds: Rect,
        beforeNodes: List<RootShellDeviceController.UiNode>,
        maxNodes: Int,
        targetIndex: Int?,
        amount: ScrollAmount,
        displayId: Int,
        expectedLease: VirtualDisplayLease?,
    ): String {
        val startedAt = SystemClock.elapsedRealtime()
        val gesture = direction.gestureWithin(bounds, amount)
            ?: return RootDeviceJsonFormatter.scrollErrorJson(tool, direction, "INVALID_NODE_BOUNDS", "滚动区域过小或不在屏幕内")
        val command = "${inputCommandPrefix(displayId)} swipe ${gesture.start.x} ${gesture.start.y} ${gesture.end.x} ${gesture.end.y} 300"
        var commandResult: ShellTextResult? = null
        val invoke = { commandResult = runInputCommand(command, timeoutSeconds = 8) }
        val dispatched = if (CanvasRoutingPolicy.isVirtualDisplay(displayId)) {
            VirtualDisplayController.dispatchIfLeaseCurrent(expectedLease, invoke)
        } else { invoke(); true }
        if (!dispatched) {
            return RootDeviceJsonFormatter.scrollErrorJson(
                tool, direction, "DISPLAY_LEASE_EXPIRED", "虚拟屏操作所属会话已变化；本次滚动未发送，请重新观察后再操作。",
            )
        }
        val result = commandResult ?: return RootDeviceJsonFormatter.scrollErrorJson(tool, direction, "ACTION_FAILED", "Root 滚动命令未返回结果")
        if (result.outcomeUnknown) return RootDeviceJsonFormatter.scrollErrorJson(tool, direction, "ACTION_OUTCOME_UNKNOWN", result.unknownOutcomeMessage())
        if (result.output == "ROOT_REQUIRED" && result.exitCode == -1) return RootDeviceJsonFormatter.rootRequired()
        val outcome = ShellActionOutcomePolicy.classify(result.exitCode)
        if (outcome == ShellActionOutcomePolicy.Outcome.FAILED) {
            return RootDeviceJsonFormatter.scrollErrorJson(tool, direction, "COMMAND_FAILED", result.output.ifBlank { "exit=${result.exitCode}" })
        }
        var afterNodes = dumpUiNodes(maxNodes, displayId)
        var inferredDelta = UiAutomatorDumpParser.inferRootScrollDelta(beforeNodes, afterNodes, bounds, direction)
        if (outcome == ShellActionOutcomePolicy.Outcome.SUCCEEDED) {
            val deadline = SystemClock.elapsedRealtime() + 450L
            while (inferredDelta == null && SystemClock.elapsedRealtime() < deadline) {
                if (isClosing) throw InterruptedException()
                RunExecutionScope.current()?.throwIfStopped()
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(minOf(100L, deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)))
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                afterNodes = dumpUiNodes(maxNodes, displayId)
                inferredDelta = UiAutomatorDumpParser.inferRootScrollDelta(beforeNodes, afterNodes, bounds, direction)
            }
        }
        val evidence = ScrollEvidenceContract.classify(direction, inferredDelta, inferredDelta?.let { ScrollMovementSource.ANCHOR_MOTION }, false)
        val moved = evidence == ScrollEvidence.MOVED_BY_ANCHOR_MOTION
        val json = JSONObject().put("ok", moved).put("tool", tool).put("direction", direction.name.lowercase())
            .put("moved", moved).put("at_boundary", JSONObject.NULL).put("executor", "root").put("method", "INPUT_SWIPE")
            .put("verified_by", if (moved) "ui_node_motion" else "none").put("elapsed_ms", SystemClock.elapsedRealtime() - startedAt)
        inferredDelta?.let { json.put(if (direction.axis == ScrollAxis.VERTICAL) "delta_y" else "delta_x", it) }
        if (targetIndex != null) json.put("target_index", targetIndex)
        if (!moved) {
            when {
                outcome == ShellActionOutcomePolicy.Outcome.TIMED_OUT -> json.put("code", "ACTION_OUTCOME_UNKNOWN")
                    .put("message", "Root 滚动命令超时，动作可能已经执行但位移无法确认；请先重新观察")
                evidence == ScrollEvidence.DIRECTION_MISMATCH -> json.put("code", "DIRECTION_MISMATCH").put("message", "界面向请求方向的反方向移动")
                else -> json.put("code", "ACTION_OUTCOME_UNKNOWN").put("message", "滚动手势已发出，但无法确认方向或位移；请先重新观察，禁止直接重试")
            }
        }
        return json.toString()
    }

    internal fun tryRootImeInput(text: String, replaceExisting: Boolean): ShellTextResult {
        rootImeOverride?.let { return it(text, replaceExisting) }
        val lifetime = RootAccess.executionLifetime
        var uncertain: ShellTextResult? = null
        val injected = ime.tryInjectText(
            context, text, replaceExisting, canContinue = { !lifetime.isRevoked },
        ) { command ->
            val result = runSuText(command, 4L, lifetime = lifetime)
            if (result.outcomeUnknown) uncertain = result
            result.exitCode to result.output
        }
        return uncertain ?: ShellTextResult(if (injected) 0 else -1, "")
    }

    internal fun inputTextViaRootShell(text: String, displayId: Int = Display.DEFAULT_DISPLAY): ShellTextResult {
        if (text.isEmpty() || text.length > 4_000 ||
            text.any { it == '\u0000' || it == '\n' || it == '\r' || it.isISOControl() }
        ) {
            return ShellTextResult(-1, "INVALID_INPUT_TEXT")
        }
        val escaped = text.replace("'", "'\\''")
        return runSuText("${inputCommandPrefix(displayId)} text '$escaped'", timeoutSeconds = 8)
    }

    internal fun runInputCommand(command: String, timeoutSeconds: Long, lease: VirtualDisplayLease? = null): ShellTextResult {
        if (rootAvailable()) return runSuText(command, timeoutSeconds, lease)
        if (lease != null) return ShellTextResult(-1, "ROOT_REQUIRED")
        if (context == null) return ShellTextResult(-1, "WIRELESS_ADB_DISABLED")
        val result = WirelessAdbRuntime.executeInputCommand(context, command)
        return ShellTextResult(result.exitCode ?: -1, result.outputText().ifBlank { result.errorCode }, result.outcomeUnknown)
    }

    internal fun runSuText(
        command: String,
        timeoutSeconds: Long,
        lease: VirtualDisplayLease? = null,
        lifetime: RootExecutionLifetime = RootAccess.executionLifetime,
    ): ShellTextResult {
        if (lifetime.isRevoked) return ShellTextResult(-1, "ROOT_REVOKED")
        if (!rootAvailable()) return ShellTextResult(-1, "ROOT_REQUIRED")
        suTextRunnerOverride?.let { return it(command, timeoutSeconds) }
        val result = runRootProcess(command, timeoutSeconds, lease, lifetime)
        val output = listOf(result.output.decodeToString(), result.stderr.decodeToString())
            .filter(String::isNotBlank).joinToString("\n").trim()
        return ShellTextResult(result.exitCode, output, result.outcomeUnknown)
    }

    internal fun runSuBytes(command: String, timeoutSeconds: Long): ShellBytesResult {
        if (!rootAvailable()) return ShellBytesResult(-1, ByteArray(0), "ROOT_REQUIRED")
        val result = runRootProcess(command, timeoutSeconds)
        return ShellBytesResult(result.exitCode, result.output, result.stderr.decodeToString())
    }

    internal fun dumpUiXml(displayId: Int): ShellTextResult? {
        if (!canUseShell(displayId)) return null
        return if (rootAvailable()) {
            runSuText(
                "uiautomator dump --compressed /data/local/tmp/nexo_window.xml >/dev/null && " +
                    "cat /data/local/tmp/nexo_window.xml && rm -f /data/local/tmp/nexo_window.xml",
                timeoutSeconds = 10,
            )
        } else {
            val read = context?.let(WirelessAdbRuntime::readUiTree) ?: return null
            if (!read.ok || read.stdout.isEmpty()) {
                logger.warn("Agent device action=dump_ui outcome=failed source=wireless_adb code=${read.readFailureCode()}")
                return null
            }
            ShellTextResult(0, read.outputText())
        }
    }

    override fun close() {
        WirelessAdbRuntime.closeRunConnection()
        processSupervisor.beginClosing()
        val processes = processSupervisor.takeRemainingProcesses()
        if (processes.isEmpty()) return
        thread(name = "agent-gui-cleanup", isDaemon = true) { processes.forEach(::finishProcess) }
    }

    private fun runRootProcess(
        command: String,
        timeoutSeconds: Long,
        lease: VirtualDisplayLease? = null,
        lifetime: RootExecutionLifetime = RootAccess.executionLifetime,
    ): ProcessBytesResult {
        val envelope = RootCommandEnvelope(command)
        val result = runProcess(timeoutSeconds, envelope.script, lease, lifetime)
        val rootOutput = envelope.inspect(result.stderr.decodeToString())
        if (rootOutput.granted) {
            RunExecutionScope.current()?.recordDeviceExecution(DeviceExecutionChannel.ROOT, DeviceExecutionStage.ROOT_VERIFIED)
        }
        val completed = result.exitCode >= 0 && result.stderrComplete && !processSupervisor.isClosing
        if (rootOutput.denied(completed)) {
            if (rootOutput.confirmsDenial(result.exitCode)) RootAccess.markDenied(lifetime)
            logger.warn("Agent root access outcome=not_verified code=ROOT_REQUIRED")
            return ProcessBytesResult(-1, ByteArray(0), "ROOT_REQUIRED".toByteArray())
        }
        return result.copy(stderr = rootOutput.stderr.toByteArray())
    }

    private fun runProcess(
        timeoutSeconds: Long,
        command: String,
        lease: VirtualDisplayLease?,
        lifetime: RootExecutionLifetime,
    ): ProcessBytesResult {
        var dispatched = false
        fun startRootProcess() = processSupervisor.startShellProcess(
            "root", command, mergeStderr = false, rootLifetime = lifetime,
            onProcessStarted = {
                dispatched = true
                RunExecutionScope.current()?.recordDeviceExecution(DeviceExecutionChannel.ROOT, DeviceExecutionStage.PROCESS_STARTED)
            },
        )
        val process = (if (lease == null) {
            startRootProcess()
        } else {
            var started: Process? = null
            if (!VirtualDisplayController.dispatchIfLeaseCurrent(lease) { started = startRootProcess() }) {
                return ProcessBytesResult(-1, ByteArray(0), "GUI_DISPLAY_LEASE_REJECTED".toByteArray())
            }
            started
        }) ?: return if (lifetime.isRevoked) revokedRootProcess(dispatched)
        else ProcessBytesResult(-1, ByteArray(0), "GUI_PROCESS_UNAVAILABLE".toByteArray())

        val output = ByteArrayOutputCollector()
        val stderr = ByteArrayOutputCollector()
        val outputThread = thread(name = "agent-root-stdout") { process.inputStream.use(output::readFrom) }
        val stderrThread = thread(name = "agent-root-stderr") { process.errorStream.use(stderr::readFrom) }
        try {
            val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (lifetime.isRevoked) return revokedRootProcess(dispatched = true)
            if (!finished) {
                finishProcess(process); outputThread.join(500); stderrThread.join(500)
                return ProcessBytesResult(ShellActionOutcomePolicy.PROCESS_TIMEOUT_EXIT_CODE, output.bytes(), "命令执行超时".toByteArray())
            }
            outputThread.join(500); stderrThread.join(500)
            if (lifetime.isRevoked) return revokedRootProcess(dispatched = true)
            return ProcessBytesResult(process.exitValue(), output.bytes(), stderr.bytes(), stderr.completed)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } finally {
            finishProcess(process)
        }
    }

    private fun revokedRootProcess(dispatched: Boolean) = ProcessBytesResult(
        -1, ByteArray(0), (if (dispatched) "ROOT_OUTCOME_UNKNOWN" else "ROOT_REVOKED").toByteArray(), outcomeUnknown = dispatched,
    )

    private fun finishProcess(process: Process) {
        val interrupted = Thread.interrupted()
        try {
            synchronized(process) {
                if (process.isAlive) processSupervisor.terminateAndReap(process) else processSupervisor.reapProcess(process)
                processSupervisor.unregisterProcess(process)
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private class ByteArrayOutputCollector {
        private val output = ByteArrayOutputStream()
        @Volatile var completed: Boolean = false
            private set

        fun readFrom(input: InputStream) {
            runCatching {
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) { completed = true; break }
                    output.write(buffer, 0, read)
                }
            }.onFailure { if (it !is IOException) throw it }
        }

        fun bytes(): ByteArray = output.toByteArray()
    }
}
