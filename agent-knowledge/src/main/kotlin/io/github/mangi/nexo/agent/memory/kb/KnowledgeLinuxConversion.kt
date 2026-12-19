package io.github.mangi.nexo.agent.memory.kb

import android.content.Context
import io.github.mangi.nexo.agent.terminal.LinuxCapabilityCatalog
import io.github.mangi.nexo.agent.terminal.LinuxDistribution
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentPaths
import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.agent.terminal.LinuxPackageProfile
import io.github.mangi.nexo.agent.terminal.ProotCommandBuilder
import io.github.mangi.nexo.agent.terminal.ShellProcessSupervisor
import io.github.mangi.nexo.agent.terminal.TerminalEnvironment
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal suspend fun convertViaLinuxPackOrPrompt(
    context: Context,
    file: File,
    baseTitle: String,
    displayName: String,
    preferredPack: LinuxPackageProfile,
    fallbackPack: LinuxPackageProfile?,
    commandBuilder: (String) -> String,
): KnowledgeConversionOutcome {
    val packs = listOfNotNull(preferredPack, fallbackPack)
    val converted = tryConvertInLinuxIfInstalled(context, file, packs, commandBuilder)
    if (!converted.isNullOrBlank()) {
        return KnowledgeConversionOutcome.Ready(
            title = baseTitle,
            markdown = "# $baseTitle\n\n${converted.trim()}".take(KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS),
            conversionMode = "local_linux",
            mimeType = "text/markdown",
        )
    }
    return KnowledgeConversionOutcome.NeedsLocalPack(
        fileName = displayName,
        packId = preferredPack.id,
        packDisplayName = preferredPack.displayName,
        reason = "本地转换「$displayName」需要先安装本地插件「${preferredPack.displayName}」（${preferredPack.description}）。",
        canFallbackCloud = true,
    )
}

internal suspend fun tryConvertInLinuxIfInstalled(
    context: Context,
    file: File,
    packs: List<LinuxPackageProfile>,
    commandBuilder: (String) -> String,
): String? {
    if (!ProotCommandBuilder.available()) return null
    val rootfs = resolveInstalledRootfsDir(context) ?: return null
    val hasAnyPack = packs.any { profile ->
        File(rootfs, profile.markerName).isFile ||
            File(rootfs, "root/${profile.markerName}").isFile ||
            File(rootfs, "etc/nexo/${profile.markerName}").isFile ||
            (profile.id == LinuxCapabilityCatalog.OCR.id && File(rootfs, "usr/bin/tesseract").isFile) ||
            (profile.id == LinuxCapabilityCatalog.PDF.id && File(rootfs, "usr/bin/pdftotext").isFile)
    }
    if (!hasAnyPack) return null
    // Only the private staging copy is projected. No CLI token, user workspace or root identity.
    val guestPath = "/tmp/${file.name}"
    return try {
        runInterruptible(Dispatchers.IO) {
            val supervisor = ShellProcessSupervisor(cliEnvProvider = { emptyMap() })
            val process = supervisor.startShellProcess(
                identity = "user",
                command = commandBuilder(guestPath),
                mergeStderr = false,
                environment = TerminalEnvironment.UBUNTU,
                linuxRootfsPath = rootfs.absolutePath,
                linuxBackend = LinuxExecutionBackend.PROOT,
                isolateFromHostStorage = true,
                restrictDirectNetwork = true,
                extraReadOnlyMounts = mapOf(file.absolutePath to guestPath),
            ) ?: return@runInterruptible null
            try {
                collectConversion(process, 45_000)
            } finally {
                try {
                    if (process.isAlive) supervisor.terminateAndReap(process) else supervisor.reapProcess(process)
                } finally {
                    supervisor.unregisterProcess(process)
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }
}

/** The deadline covers process exit and both pipes. Stderr is never included in the document. */
internal fun collectConversion(process: Process, timeoutMillis: Long): String? {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    fun left() = (deadline - System.nanoTime()).coerceAtLeast(0L)
    val drains = Executors.newFixedThreadPool(2) { block ->
        Thread(block, "nexo-document-pipe").apply { isDaemon = true }
    }
    return try {
        process.outputStream.close()
        val output = drains.submit<String> {
            process.inputStream.reader(Charsets.UTF_8).use { it.readPrefix(KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS, drain = true) }
        }
        val errors = drains.submit {
            process.errorStream.use { stream ->
                val data = ByteArray(8192)
                while (stream.read(data) > 0) {
                    if (Thread.currentThread().isInterrupted) break
                }
            }
        }
        if (!process.waitFor(left(), TimeUnit.NANOSECONDS) || process.exitValue() != 0) return null
        errors.get(left(), TimeUnit.NANOSECONDS)
        output.get(left(), TimeUnit.NANOSECONDS).takeIf(String::isNotBlank)
    } catch (_: TimeoutException) {
        null
    } catch (failure: ExecutionException) {
        when (val cause = failure.cause) {
            is IOException -> null
            else -> throw cause ?: failure
        }
    } finally {
        drains.shutdownNow()
    }
}

@Suppress("DEPRECATION")
private fun resolveInstalledRootfsDir(context: Context): File? {
    val current = LinuxEnvironmentPaths.rootfsDir(context, LinuxDistribution.UBUNTU, LinuxExecutionBackend.PROOT)
    if (LinuxEnvironmentPaths.rootfsReady(current.absolutePath)) return current
    val legacy = LinuxEnvironmentPaths.rootfsDir(context, LinuxDistribution.DEBIAN, LinuxExecutionBackend.PROOT)
    if (LinuxEnvironmentPaths.rootfsReady(legacy.absolutePath)) return legacy
    val legacyPaths = listOf(
        File(context.filesDir, "linux-rootfs/proot-ubuntu"),
        File(context.filesDir, "linux-rootfs/proot-debian"),
        File(context.filesDir, "linux/rootfs"),
    )
    return legacyPaths.firstOrNull { File(it, "bin/sh").exists() }
        ?: File(context.filesDir, "linux-rootfs").listFiles()?.firstOrNull { it.isDirectory && File(it, "bin/sh").exists() }
}
