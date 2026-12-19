package io.github.mangi.nexo.agent.mcp

import android.content.Context
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.zhh_lgtm.nexo.run.RunExecutionScope

/** App-owned services survive individual calls; only an explicit stop closes a live service. */
object McpProcessManager {
    private data class Managed(
        val process: Process,
        val logFile: File,
        val pidFile: File,
        val command: String,
        val directory: String,
        val target: String = "android",
        val backend: String = "chroot",
        val ownedProcess: McpExecutionProcess? = null,
        var pendingChildren: List<McpProcessIdentity> = emptyList(),
    )
    private val processes = McpProcessTable<Managed>()

    fun isRunning(serverId: String): Boolean = processes[serverId]?.process?.isAlive == true

    suspend fun ensureReady(context: Context, server: McpServerSetting, checkActive: () -> Unit = {}) {
        currentCoroutineContext().ensureActive()
        RunExecutionScope.current()?.throwIfCancelled()
        checkActive()
        if (server.transportType != McpTransportType.HTTP || server.launchCommand.isBlank()) return
        val started = ensureStarted(context, server)
        awaitReady(server, started, checkActive = checkActive)
    }

    private fun ensureStarted(context: Context, server: McpServerSetting): Managed =
        processes.startOrReuse(server.id) { current ->
            if (current?.process?.isAlive == true) {
                require(current.command == server.launchCommand && current.directory == server.workingDirectory &&
                    current.target == server.executionTarget && current.backend == server.linuxBackend) {
                    "MCP 本地服务仍在使用旧配置，请先停止服务后重试"
                }
                return@startOrReuse current
            }
            if (current != null) check(terminate(current)) { "MCP_PROCESS_STOP_INCOMPLETE" }
            validateMcpExecutionBinding(server)
            val logDir = File(context.filesDir, "mcp_logs").apply { mkdirs() }
            val safeId = server.id.replace(Regex("[^A-Za-z0-9_.-]"), "_")
            val logFile = File(logDir, "$safeId.log")
            val pidFile = File(logDir, "${java.util.UUID.randomUUID()}.pid")
            if (server.executionTarget != "android") {
                val owned = McpExecutionProcess.start(context, server, server.launchCommand, mergeStderr = true)
                val started = Managed(owned.process, logFile, pidFile, server.launchCommand, server.workingDirectory, server.executionTarget, server.linuxBackend, owned)
                kotlin.concurrent.thread(name = "nexo-mcp-linux-log", isDaemon = true) {
                    runCatching {
                        owned.process.inputStream.use { input ->
                            logFile.outputStream().use { output ->
                                val buffer = ByteArray(4096)
                                var written = 0L
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    val keep = minOf(count, (1024L * 1024 - written).coerceAtLeast(0).toInt())
                                    if (keep > 0) { output.write(buffer, 0, keep); written += keep }
                                }
                            }
                        }
                    }
                }
                return@startOrReuse started
            }
            // Android's java.lang.Process has no public pid(). Record this launch's kernel identity.
            val script = "cat /proc/\$\$/stat > ${shellQuote(pidFile.absolutePath)} 2>/dev/null\n${server.launchCommand}"
            val builder = ProcessBuilder("sh", "-c", script)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
            server.workingDirectory.takeIf(String::isNotBlank)?.let { directory ->
                val file = File(directory)
                require(file.isDirectory) { "MCP 工作目录不存在" }
                builder.directory(file)
            }
            val process = builder.start()
            Managed(process, logFile, pidFile, server.launchCommand, server.workingDirectory, server.executionTarget, server.linuxBackend)
        }

    private suspend fun awaitReady(server: McpServerSetting, started: Managed, timeoutMs: Long = 12_000L, checkActive: () -> Unit) {
        val uri = runCatching { URI(server.url) }.getOrElse {
            throw IOException("MCP 地址无效", it)
        }
        val host = uri.host ?: throw IOException("MCP 地址缺少主机名")
        val port = when {
            uri.port > 0 -> uri.port
            uri.scheme.equals("https", ignoreCase = true) -> 443
            else -> 80
        }
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            currentCoroutineContext().ensureActive()
            RunExecutionScope.current()?.throwIfCancelled()
            checkActive()
            if (processes[server.id] !== started || !started.process.isAlive) {
                throw IOException("MCP 本地服务启动失败，所选执行位置中的进程未运行")
            }
            val reachable = runCatching {
                Socket().use { socket ->
                    val binding = RunExecutionScope.current()?.registerCancel { runCatching { socket.close() } }
                    try { socket.connect(InetSocketAddress(host, port), 600) } finally { binding?.close() }
                }
                true
            }.getOrDefault(false)
            RunExecutionScope.current()?.throwIfCancelled()
            checkActive()
            if (reachable && processes[server.id] === started && started.process.isAlive) return
            delay(250)
        }
        throw IOException("MCP 本地服务启动超时，端口 $host:$port 未就绪")
    }

    fun stop(serverId: String) {
        processes.stop(serverId, ::terminate)
    }

    /** Stops the owned process tree and keeps the record if any process is still alive. */
    suspend fun stopAndAwait(serverId: String, timeoutMs: Long = 3_000L): Boolean = withContext(Dispatchers.IO) {
        processes.stop(serverId) { terminate(it, timeoutMs) }
    }

    fun stopAll() = processes.ids().forEach(::stop)

    private fun terminate(managed: Managed): Boolean = terminate(managed, null)

    private fun terminate(managed: Managed, timeoutMs: Long?): Boolean {
        managed.ownedProcess?.let { owned ->
            owned.close()
            val stopped = !managed.process.isAlive
            if (stopped) managed.pidFile.delete()
            return stopped
        }
        val descendants = (managed.pendingChildren + processTree(managed)).distinct()
        managed.pendingChildren = descendants
        descendants.forEach { pid -> signal(pid, force = false) }
        runCatching { managed.process.destroy() }
        val graceful = timeoutMs != null && runCatching { managed.process.waitFor(minOf(timeoutMs, 750L), TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        if (!graceful || descendants.any(::isAlive)) {
            descendants.filter(::isAlive).forEach { pid -> signal(pid, force = true) }
            if (managed.process.isAlive) runCatching { managed.process.destroyForcibly() }
            if (timeoutMs != null) runCatching { managed.process.waitFor(timeoutMs.coerceAtLeast(750L), TimeUnit.MILLISECONDS) }
        }
        val stopped = !managed.process.isAlive && descendants.none(::isAlive)
        if (stopped) managed.pidFile.delete()
        return stopped
    }

    private fun processTree(managed: Managed): List<McpProcessIdentity> {
        if (!managed.process.isAlive) return emptyList()
        val root = readIdentity(managed.pidFile) ?: return emptyList()
        if (root.parent != android.os.Process.myPid() || !isAlive(root) || !managed.process.isAlive) return emptyList()
        val discovered = linkedSetOf<McpProcessIdentity>()
        val pending = ArrayDeque<McpProcessIdentity>().apply { addLast(root) }
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            val children = runCatching {
                File("/proc/${parent.pid}/task/${parent.pid}/children").readText().split(Regex("\\s+"))
            }.getOrDefault(emptyList())
            if (!isAlive(parent)) continue
            children.mapNotNull(String::toIntOrNull).filter { it > 1 }.forEach { pid ->
                val child = readIdentity(File("/proc/$pid/stat"))
                if (child != null && child.parent == parent.pid && isAlive(parent) && discovered.add(child)) {
                    pending.addLast(child)
                }
            }
        }
        return discovered.toList()
    }

    private fun readIdentity(file: File): McpProcessIdentity? = try {
        McpProcessIdentity.parse(file.readText())
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun isAlive(identity: McpProcessIdentity): Boolean =
        identity.matches(readIdentity(File("/proc/${identity.pid}/stat")))

    private fun signal(identity: McpProcessIdentity, force: Boolean) {
        if (isAlive(identity)) runCatching { android.os.Process.sendSignal(identity.pid, if (force) 9 else 15) }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun File.tail(limit: Int = 600): String = runCatching {
        RandomAccessFile(this, "r").use { file ->
            val count = minOf(file.length(), limit * 4L).toInt()
            file.seek(file.length() - count)
            ByteArray(count).also(file::readFully).toString(Charsets.UTF_8).takeLast(limit)
        }.trim().ifBlank { "无进程日志" }
    }.getOrDefault("无法读取进程日志")
}

/** Reserve a server id until its old process and pid file are settled. Never wait under the table lock. */
internal class McpProcessTable<T : Any> {
    private val entries = mutableMapOf<String, T>()
    private val stopping = mutableSetOf<String>()

    @Synchronized fun ids(): List<String> = entries.keys.toList()
    @Synchronized operator fun get(id: String): T? = if (id in stopping) null else entries[id]

    @Synchronized fun startOrReuse(id: String, start: (T?) -> T): T {
        check(id !in stopping) { "MCP_PROCESS_STOPPING" }
        return start(entries[id]).also { entries[id] = it }
    }

    fun stop(id: String, terminate: (T) -> Boolean): Boolean {
        val current = synchronized(this) {
            val entry = entries[id] ?: return true
            if (!stopping.add(id)) return false
            entry
        }
        var stopped = false
        try {
            stopped = terminate(current)
            return stopped
        } finally {
            synchronized(this) {
                if (stopped) entries.remove(id)
                stopping.remove(id)
            }
        }
    }
}

/** A descendant may be reparented after the shell exits. A recycled pid has a different start time. */
internal data class McpProcessIdentity(val pid: Int, val parent: Int, val startTicks: Long) {
    fun matches(current: McpProcessIdentity?): Boolean =
        current != null && current.pid == pid && current.startTicks == startTicks

    companion object {
        fun parse(stat: String): McpProcessIdentity? {
            val pid = stat.substringBefore(" (", "").toIntOrNull()?.takeIf { it > 1 } ?: return null
            // Field 2 (comm) may itself contain spaces and closing parentheses.
            val fields = stat.substringAfterLast(") ", "").trim().split(' ')
            val parent = fields.getOrNull(1)?.toIntOrNull() ?: return null
            val start = fields.getOrNull(19)?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
            return McpProcessIdentity(pid, parent, start)
        }
    }
}
