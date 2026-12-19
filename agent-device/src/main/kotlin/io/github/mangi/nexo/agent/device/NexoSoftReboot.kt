package io.github.mangi.nexo.agent.device

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class NexoSoftRebootResult { REQUESTED, ROOT_REQUIRED, UNSUPPORTED, BUSY, UNCONFIRMED }

/** One explicit action, never a saved boot preference or an automatic retry. */
object NexoSoftReboot {
    private val runner = NexoSoftRebootRunner { command ->
        BoundedRootCommandExecutor(AndroidAgentLogger).use {
            it.execute(command, timeoutMillis = 15_000L, maxOutputBytes = 2_048)
        }
    }

    suspend fun request(context: Context): NexoSoftRebootResult = withContext(Dispatchers.IO) {
        if (!RootAccess.isGranted) RootAccess.request(context.applicationContext).join()
        runner.request(RootAccess.isGranted)
    }
}

internal class NexoSoftRebootRunner(
    private val execute: (String) -> BoundedRootCommandExecutor.Result,
) {
    private val running = AtomicBoolean(false)

    fun request(rootGranted: Boolean): NexoSoftRebootResult {
        if (!rootGranted) return NexoSoftRebootResult.ROOT_REQUIRED
        if (!running.compareAndSet(false, true)) return NexoSoftRebootResult.BUSY
        return try {
            val result = execute(COMMAND)
            when {
                result.errorCode == "ROOT_REQUIRED" || result.errorCode == "ROOT_UNAVAILABLE" -> NexoSoftRebootResult.ROOT_REQUIRED
                result.exitCode == 64 && !result.timedOut -> NexoSoftRebootResult.UNSUPPORTED
                result.ok && result.stdout.lineSequence().any { it == REQUEST_MARKER } -> NexoSoftRebootResult.REQUESTED
                else -> NexoSoftRebootResult.UNCONFIRMED
            }
        } catch (_: Exception) {
            NexoSoftRebootResult.UNCONFIRMED
        } finally {
            running.set(false)
        }
    }

    companion object {
        private const val REQUEST_MARKER = "NEXO_SOFT_REBOOT_REQUESTED"

        // This userspace-restart path was verified on the supported KernelSU device.
        // Do not substitute a full reboot when this exact capability is unavailable.
        internal val COMMAND = """
            nexo_ksud=${'$'}(command -v ksud 2>/dev/null || true)
            if [ -z "${'$'}nexo_ksud" ] || [ ! -x "${'$'}nexo_ksud" ]; then
                nexo_ksud=/data/adb/ksud
            fi
            [ -x "${'$'}nexo_ksud" ] || exit 64
            printf '%s\n' '$REQUEST_MARKER'
            exec "${'$'}nexo_ksud" soft-reboot
        """.trimIndent()
    }
}
