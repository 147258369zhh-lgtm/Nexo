package io.github.mangi.nexo.fork.tasks

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import io.github.mangi.nexo.data.repository.RuntimeLimitsProvider
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

object AutomationInputFiles {
    private fun MessageDigest.hex(): String = digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun digestOf(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(32768)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.hex()
    }

    private fun readState(file: android.util.AtomicFile): String {
        val bytes = file.openRead().use { it.readNBytes(MAX_STATE_BYTES + 1) }
        require(bytes.size <= MAX_STATE_BYTES) { "自动任务输入记录过大" }
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }

    private const val MAX_STATE_BYTES = 1024 * 1024

    private fun limitMb(): Int =
        RuntimeLimitsProvider.current().fileAttachmentMaxMb.coerceAtLeast(32)
    fun import(context: Context, runId: String, payload: JSONObject): JSONObject {
        val maxMb = limitMb()
        val limitBytes = maxMb.toLong() * 1024L * 1024L
        val poolLimitMb = maxOf(256L, maxMb.toLong() * 4L)
        val poolLimitBytes = poolLimitMb * 1024L * 1024L
        val raw = payload.optString("fileUri")
        if (raw.isBlank()) return payload
        val uri = Uri.parse(raw); require(uri.scheme == "content")
        val root = File(context.filesDir, "automation-inputs")
        val directory = File(root, runId.replace(Regex("[^a-zA-Z0-9_-]"), "_"))
        require(directory.canonicalFile.parentFile == root.canonicalFile)
        require(!java.nio.file.Files.isSymbolicLink(directory.toPath()))
        val snapshot = android.util.AtomicFile(File(directory, ".nexo-input-state.json"))
        for (suffix in listOf("", ".new", ".bak")) {
            require(!java.nio.file.Files.isSymbolicLink(File(snapshot.baseFile.path + suffix).toPath()))
        }
        if (snapshot.baseFile.exists() || File(snapshot.baseFile.path + ".bak").exists()) {
            val saved = JSONObject(readState(snapshot))
            require(saved.getString("source") == raw) { "自动任务输入来源已变化，未覆盖原副本" }
            val copy = File(directory, saved.getString("name"))
            require(copy.canonicalFile.parentFile == directory.canonicalFile && copy.isFile &&
                !java.nio.file.Files.isSymbolicLink(copy.toPath()) && copy.length() == saved.getLong("size")) {
                "自动任务输入副本损坏，未重新读取变化后的源文件"
            }
            // Old snapshots had only the URI and byte count. New snapshots also detect
            // same-size edits and collisions in sanitized run directory names.
            if (saved.has("sha256") || saved.has("taskRunId")) {
                require(saved.getString("taskRunId") == runId && saved.getString("sha256") == digestOf(copy)) {
                    "自动任务输入副本损坏，未重新读取变化后的源文件"
                }
            }
            return JSONObject(payload.toString()).put("importedPath", copy.absolutePath)
                .put("name", saved.getString("name")).put("isCopy", true)
        }
        var name = "input.bin"
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            Bundle.EMPTY,
            null,
        ).use {
            require(it != null && it.moveToFirst()) { "触发文件不可读" }
            name = it.getString(0).orEmpty().replace(Regex("[^\\p{L}\\p{N}._-]"), "_").take(120).ifBlank { "input.bin" }
            require(it.isNull(1) || it.getLong(1) <= limitBytes) { "触发文件超过 $maxMb MiB" }
        }
        root.listFiles().orEmpty().filter { it.isDirectory && it.canonicalFile.parentFile == root.canonicalFile &&
            !java.nio.file.Files.isSymbolicLink(it.toPath()) && System.currentTimeMillis() - it.lastModified() > 7L * 86400000 }
            .forEach { directory -> directory.listFiles().orEmpty().filter { it.isFile && it.canonicalFile.parentFile == directory.canonicalFile }.forEach { it.delete() }; directory.delete() }
        require(root.walkTopDown().filter { it.isFile && !java.nio.file.Files.isSymbolicLink(it.toPath()) }.sumOf { it.length() } + limitBytes <= poolLimitBytes) { "自动任务输入副本已达到 $poolLimitMb MiB 上限，请清理旧副本" }
        require(name !in setOf(".nexo-input-state.json", ".nexo-input-state.json.bak", ".nexo-input-state.json.new", ".input.part")) { "触发文件名称保留" }
        directory.mkdirs()
        require(directory.canonicalFile.parentFile == root.canonicalFile)
        val target = File(directory, name)
        require(target.canonicalFile.parentFile == directory.canonicalFile)
        val partial = File(directory, ".input.part")
        require(!java.nio.file.Files.isSymbolicLink(partial.toPath()))
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input)
                partial.outputStream().use { output ->
                    val buffer = ByteArray(32768); var total = 0L
                    while (true) {
                        val n = input.read(buffer); if (n < 0) break
                        total += n; require(total <= limitBytes) { "触发文件超过 $maxMb MiB" }
                        digest.update(buffer, 0, n)
                        output.write(buffer, 0, n)
                    }
                }
            }
            check(partial.renameTo(target)) { "导入副本失败" }
            val metadata = JSONObject().put("source", raw).put("name", name).put("size", target.length())
                .put("taskRunId", runId).put("sha256", digest.hex())
            val encoded = metadata.toString()
            val bytes = encoded.toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_STATE_BYTES) { "自动任务输入记录过大" }
            val stream = snapshot.startWrite()
            try {
                stream.write(bytes)
                snapshot.finishWrite(stream)
            } catch (failure: Throwable) {
                snapshot.failWrite(stream)
                throw failure
            }
            check(readState(snapshot) == encoded) { "自动任务输入记录写入校验失败" }
            return JSONObject(payload.toString()).put("importedPath", target.absolutePath).put("name", name).put("isCopy", true)
        } finally { partial.delete() }
    }
}
