package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Closed visual fences are local deliverables. Do not publish message contents to SAF automatically. */
object ChatArtifactVersions {
    private val formats = setOf("html", "htm", "xhtml", "svg", "mermaid", "mmd", "chart", "echarts", "chartjs",
        "vega", "vega-lite", "threejs", "three", "webgl", "glsl", "frag", "shader", "md", "markdown", "csv", "diff", "patch")
    private val opening = Regex("""^ {0,3}(`{3,}|~{3,})\s*([a-zA-Z0-9+-]*)(?:\s+(.*))?$""")
    private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private data class Block(val format: String, val code: String, val name: String?)

    private val fileName = Regex("""(?:^|\s)(?:filename|file)=["']?([\p{L}\p{N}_.-]{1,96})["']?(?:\s|$)""")
    private val titleTag = Regex("""(?is)<title\b[^>]*>\s*([^<]{1,96}?)\s*</title>""")
    private fun workName(format: String, code: String, info: String): String? {
        val file = fileName.find(info)?.groupValues?.get(1)
        if (file != null) return file.removeSuffix(".$format").takeIf { it.isNotBlank() }
        val title = when (format) {
            "html", "htm", "xhtml", "svg" -> titleTag.find(code.take(8192))?.groupValues?.get(1)
            "md", "markdown" -> code.lineSequence().firstOrNull { it.startsWith("# ") }?.drop(2)
            else -> null
        }
        return title?.trim()?.takeIf { it.length in 1..96 && it.none { ch -> ch.isISOControl() || ch in "/\\" } }
    }

    private fun blocks(text: String): Sequence<Block> = sequence {
        var marker = ""
        var format = ""
        var info = ""
        val buffer = StringBuilder()
        for (line in text.lineSequence()) {
            if (marker.isEmpty()) {
                val match = opening.matchEntire(line) ?: continue
                marker = match.groupValues[1]
                format = match.groupValues[2].lowercase()
                info = match.groupValues[3]
                buffer.clear()
            } else if (line.trim().let { it.length >= marker.length && it.all { ch -> ch == marker.first() } }) {
                marker = ""
                val code = buffer.toString().trimEnd()
                val ext = if (format.isBlank() || format == "xml") detectMarkup(code) else format
                if (ext in formats && code.isNotBlank()) yield(Block(ext, code, workName(ext, code, info)))
            } else {
                buffer.appendLine(line)
            }
        }
        if (marker.isEmpty()) detectMarkup(text).takeIf { it.isNotEmpty() }?.let { yield(Block(it, text.trim(), workName(it, text, ""))) }
    }

    private fun detectMarkup(text: String): String {
        val head = text.trimStart().take(320).lowercase()
        return when {
            head.startsWith("<html") || head.startsWith("<!doctype html") -> "html"
            (head.startsWith("<svg") || head.startsWith("<?xml") && "<svg" in head) && text.contains("</svg", true) -> "svg"
            else -> ""
        }
    }

    suspend fun capture(context: Context, runId: String, subject: String, owner: String, text: String, now: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        val store = WorkspaceArtifactStore(context)
        val root = WorkspaceLayout.workspace(context.filesDir).canonicalFile
        val counts = mutableMapOf<String, Int>()
        val named = mutableMapOf<Pair<String, String>, Int>()
        for ((ext, code, name) in blocks(text)) {
            currentCoroutineContext().ensureActive()
            val number = counts.getOrDefault(ext, 0) + 1
            counts[ext] = number
            val hash = digest(code.trim())
            val key = digest("$subject\u0000$owner\u0000$runId\u0000$ext\u0000$number")
            val id = "canvas-$key-$hash"
            val relative = "artifacts/canvas/$key/$hash.$ext"
            val target = File(root, relative)
            check(target.canonicalFile == target.absoluteFile)
            check(target.parentFile!!.let { it.isDirectory || it.mkdirs() || it.isDirectory })
            if (!target.exists()) {
                val staged = File.createTempFile("canvas", ".part", target.parentFile)
                try {
                    staged.writeText(code)
                    try {
                        java.nio.file.Files.move(staged.toPath(), target.toPath())
                    } catch (_: java.nio.file.FileAlreadyExistsException) {
                        // Another capture may have written the same version concurrently.
                    }
                } finally {
                    staged.delete()
                }
            }
            check(target.length() == code.toByteArray().size.toLong() && target.readText() == code)
            // An ordinal alone is not a durable identity across independent replies.
            val label = if (name == null) {
                "作品 $number · " + key.take(12) + ".$ext"
            } else {
                val occurrence = named.getOrDefault(ext to name, 0) + 1
                named[ext to name] = occurrence
                if (occurrence == 1) "$name.$ext" else "$name ($occurrence).$ext"
            }
            if (store.find(id) == null) store.record(runId, relative, label, "chat-canvas", WorkspaceArtifact.STATUS_VERIFIED,
                id = id, now = now, subjectType = subject, subjectId = owner, sizeBytes = target.length(),
                mediaType = when (ext) {
                    "html", "htm", "xhtml" -> "text/html"
                    "svg" -> "image/svg+xml"
                    "csv" -> "text/csv"
                    else -> "text/plain"
                })
        }
    }

    suspend fun match(context: Context, conversation: String, code: String, language: String?): String? = withContext(Dispatchers.IO) {
        val hash = digest(code.trim())
        val ext = language?.trim()?.substringBefore(' ')?.lowercase()?.takeUnless { it.isBlank() || it == "xml" } ?: detectMarkup(code)
        val candidates = NexoArtifactLedger(context).forSubject("conversation", conversation).filter {
            it.kind == "chat-canvas" && it.id.endsWith("-$hash") && it.label.endsWith(".$ext") && it.status == ArtifactStatus.VERIFIED
        }
        val access = VerifiedArtifactFiles(context)
        candidates.firstOrNull { saved ->
            try {
                access.readText(saved.id).trim() == code.trim()
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (_: IllegalStateException) {
                false
            } catch (_: java.io.IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }?.id
    }

    fun siblings(context: Context, id: String): List<String> {
        val ledger = NexoArtifactLedger(context)
        val current = ledger.find(id) ?: return emptyList()
        val type = current.subjectType ?: return listOf(id)
        val owner = current.subjectId ?: return listOf(id)
        return related(current, ledger.forSubject(type, owner)).map { it.id }
    }

    internal fun related(current: ArtifactRecord, records: List<ArtifactRecord>) = records.filter {
        it.subjectId == current.subjectId && it.subjectType == current.subjectType && it.projectId == current.projectId &&
            it.kind == current.kind && it.label == current.label && it.status == ArtifactStatus.VERIFIED &&
            (it.id == current.id || current.kind == "chat-canvas" || it.runId != current.runId && it.path != current.path)
    }.sortedWith(compareBy({ it.createdAt }, { it.id }))
}
