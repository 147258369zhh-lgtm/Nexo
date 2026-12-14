package io.github.mangi.nexo.agent.terminal

import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

internal data class InstallerCommandResult(
    val exitCode: Int,
    val output: String,
)

internal object InstallerShellRunner {
    suspend fun run(
        command: String,
        timeoutSeconds: Long,
        environment: TerminalEnvironment,
        linuxRootfsPath: String? = null,
        identity: String? = null,
        onOutput: (suspend (String) -> Unit)? = null,
        linuxBackend: LinuxExecutionBackend? = null,
    ): InstallerCommandResult = coroutineScope {
        val lines = if (onOutput != null) Channel<String>(128, BufferOverflow.DROP_OLDEST) else null
        val consumer = lines?.let { channel -> launch { for (line in channel) onOutput?.invoke(line) } }
        try {
            runInterruptible(Dispatchers.IO) {
                val supervisor = ShellProcessSupervisor(pkgStorePath = TerminalRuntime.packageStorePath)
                val resolvedBackend = LinuxEnvironmentPaths.resolveBackend(linuxRootfsPath, linuxBackend, identity)
                val effectiveIdentity = identity ?: TerminalRuntime.defaultIdentity(environment, linuxRootfsPath, resolvedBackend)
                val process = supervisor.startShellProcess(
                    identity = effectiveIdentity,
                    command = command,
                    mergeStderr = true,
                    environment = environment,
                    linuxRootfsPath = linuxRootfsPath,
                    linuxBackend = if (environment.isLinux) resolvedBackend else null,
                ) ?: return@runInterruptible InstallerCommandResult(
                    exitCode = -1,
                    output = supervisor.lastStartFailureDetail.orEmpty(),
                )
                val output = InstallerOutputCapture()
                val reader = thread(name = "nexo-linux-installer-output", isDaemon = true) {
                    runCatching {
                        process.inputStream.reader(Charsets.UTF_8).use { input ->
                            val buffer = CharArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.append(buffer, count) { lines?.trySend(it) }
                            }
                            output.finish { lines?.trySend(it) }
                        }
                    }
                }
                runCatching { process.outputStream.close() }
                try {
                    val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
                    if (!finished) {
                        supervisor.terminateProcessTree(process)
                        reader.join(1_000)
                        InstallerCommandResult(exitCode = -2, output = output.text())
                    } else {
                        reader.join(1_000)
                        InstallerCommandResult(exitCode = process.exitValue(), output = output.text())
                    }
                } finally {
                    if (process.isAlive) {
                        supervisor.terminateAndReap(process)
                    } else {
                        supervisor.reapProcess(process)
                    }
                    supervisor.unregisterProcess(process)
                }
            }
        } finally {
            lines?.close()
            consumer?.join()
        }
    }
}
