package io.github.mangi.nexo.ui.app

import java.io.File

// Only the workbench previews untracked content. Never include these bytes in the model's diff/stat.
internal fun projectPreviewPatch(status: String, tracked: String, resolve: (String) -> File): String {
    val patch = StringBuilder(tracked)
    val unborn = status.startsWith("## No commits yet") || status.startsWith("## Initial commit")
    val candidates = status.lineSequence().filter {
        it.startsWith("?? ") || (unborn && it.startsWith("AM "))
    }
    for (line in candidates.take(32)) {
        if (patch.length >= 32000) break
        val path = line.drop(3)
        if (path.startsWith('"') || path.endsWith('/') || '\\' in path || path.isBlank()) continue
        val file = resolve(path)
        if (!file.isFile || file.length() > 16000) continue
        val bytes = file.inputStream().use { stream ->
            val buffer = ByteArray(16001)
            var count = 0
            while (count < buffer.size) {
                val read = stream.read(buffer, count, buffer.size - count)
                if (read <= 0) break
                count += read
            }
            buffer.copyOf(count)
        }
        if (bytes.size > 16000 || 0.toByte() in bytes) continue
        val text = bytes.toString(Charsets.UTF_8)
        if ('\uFFFD' in text) continue
        val lines = if (text.isEmpty()) emptyList() else text.removeSuffix("\n").lines()
        val block = buildString {
            appendLine("diff --git a/$path b/$path")
            appendLine("new file mode 100644")
            appendLine("--- /dev/null")
            appendLine("+++ b/$path")
            appendLine("@@ -0,0 +1,${lines.size} @@")
            lines.forEach { appendLine("+$it") }
        }
        if (patch.length + block.length < 32000) patch.appendLine().append(block)
    }
    return patch.toString()
}
