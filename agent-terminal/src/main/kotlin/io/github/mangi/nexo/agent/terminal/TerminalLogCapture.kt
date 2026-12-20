package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.UUID
import org.json.JSONObject

/** Only terminal.exec installs these taps. File reads, credentials and internal probes never do. */
internal class TerminalLogCapture(
    private val root: File = File(TerminalRuntime.userWorkspacePath),
    private val runId: String? = RunExecutionScope.current()?.executionIdentity?.runId?.value,
    marker: String? = null,
) : AutoCloseable {
    val stdout = Stream("stdout", marker)
    val stderr = Stream("stderr", null)
    private val id = UUID.randomUUID().toString()

    inner class Stream(private val name: String, private val marker: String?) {
        private val initial = ByteArrayOutputStream()
        private var probePending = marker != null
        private var writer: OutputStream? = null
        private var file: File? = null
        private var failure: IOException? = null
        private var finished = false

        // A full disk must not leave the process blocked on an undrained pipe.
        @Synchronized fun accept(bytes: ByteArray, count: Int = bytes.size) {
            if (finished || failure != null) return
            try {
                val output = writer
                if (output != null) output.write(bytes, 0, count)
                else {
                    initial.write(bytes, 0, count)
                    if (probePending) {
                        val end = "$marker:end\n".toByteArray()
                        val value = initial.toByteArray()
                        val at = value.indexOfToken(end)
                        if (at < 0 && value.size < 8192) return
                        probePending = false
                        val start = value.indexOfToken("$marker:begin\n".toByteArray())
                        if (start >= 0 && at > start) {
                            initial.reset()
                            initial.write(value, 0, start)
                            initial.write(value, at + end.size, value.size - at - end.size)
                        }
                    }
                    if (initial.size() > LIMIT) {
                        val path = newFile(name)
                        writer = Files.newOutputStream(path.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                            .buffered()
                        file = path
                        initial.writeTo(requireNotNull(writer))
                        initial.reset()
                    }
                }
            } catch (error: IOException) {
                failure = error
            }
        }

        @Synchronized fun finish(): File? {
            if (!finished) {
                finished = true
                try { writer?.close() } catch (error: IOException) { failure = error }
            }
            return file.takeIf { failure == null }
        }

        fun report(json: JSONObject, exit: Int): String? {
            val path = finish()
            if (failure != null) {
                json.put("archive_error", "无法保存完整日志，请检查工作区写入权限与剩余空间。")
                return null
            }
            if (path == null) return null
            json.put(name + "_path", path.absolutePath)
                .put(name + "_bytes", path.length())
                .put("read_hint", "使用 read_file 读取原始日志，续读时传 next_offset_bytes 对应的 offset_bytes 和 expected_revision，可用 max_bytes 设置每次读取量。")
            return TerminalLogSummary.render(path, exit)
        }
    }

    private fun newFile(channel: String): File {
        val scope = runId?.let { TerminalTaskOutput.relative(it).substringAfterLast('/') } ?: "standalone"
        val base = root.canonicalFile
        val folder = File(base, ".terminal-logs/$scope")
        if (folder.canonicalFile != folder || (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) ||
            folder.canonicalFile != folder) throw IOException("Unsafe terminal log directory")
        return File(folder, "$id-$channel.log")
    }

    fun attach(json: JSONObject, out: String, err: String, merge: Boolean, truncatedOut: Boolean, truncatedErr: Boolean,
        stdoutDrainIncomplete: Boolean = false, stderrDrainIncomplete: Boolean = false): JSONObject {
        if (stdoutDrainIncomplete || stderrDrainIncomplete) json.put("archive_incomplete", true)
        val exit = json.getInt("exit_code")
        val summary = stdout.report(json, exit)
        val errors = stderr.report(json, exit)
        val actualErr = errors ?: err.take(16_000)
        val actualOut = summary ?: out.take(16_000)
        val shortOut = stdoutDrainIncomplete || truncatedOut || summary != null || out.length > 16_000
        val shortErr = stderrDrainIncomplete || truncatedErr || errors != null || err.length > 16_000
        return json.put("stdout", if (merge && actualErr.isNotBlank()) "$actualOut\n[stderr]\n$actualErr" else actualOut)
            .put("stderr", if (merge) "" else actualErr)
            .put("stdout_truncated", shortOut || (merge && shortErr))
            .put("stderr_truncated", !merge && shortErr)
            .put("output_truncated", shortOut || shortErr)
    }

    override fun close() {
        stdout.finish()
        stderr.finish()
    }

    private fun ByteArray.indexOfToken(token: ByteArray): Int {
        for (i in 0..size - token.size) if (this[i] == token[0] && token.indices.all { this[i + it] == token[it] }) return i
        return -1
    }

    private companion object { const val LIMIT = 4096 }
}
