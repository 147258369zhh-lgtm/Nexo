package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import io.github.mangi.nexo.data.repository.RunArtifactCapture.TerminalScanRoot
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONObject

/** Bounded directory snapshots. This scanner never creates or publishes an artifact. */
internal object TerminalArtifactScan {
    data class Candidate(val rootIndex: Int, val relative: String, val file: File, val version: String)
    data class TerminalScan(val files: Map<Path, Candidate>, val reports: List<JSONObject>) {
        val incomplete get() = reports.any { it.optBoolean("incomplete") }
    }

    fun scanTerminalFiles(
        roots: Collection<TerminalScanRoot>,
        include: (Path, String, BasicFileAttributes) -> Boolean,
    ): TerminalScan {
        val found = linkedMapOf<Path, Candidate>()
        val reports = mutableListOf<JSONObject>()
        val scanned = mutableSetOf<Path>()
        for ((index, root) in roots.withIndex()) {
            val base = runCatching { root.directory.canonicalFile.toPath() }.getOrNull()
            if (base != null && !scanned.add(base)) continue
            val report = JSONObject().put("root_index", index).put("environment", root.environment)
                .put("entry_limit", MAX_SCANNED_ENTRIES).put("depth_limit", MAX_SCAN_DEPTH)
            reports.add(report)
            var visited = 0
            var failures = 0
            var depth = 0
            var remainingHashBytes = if (root.ownedByRun == null) 2L * 1024 * 1024 else MAX_AUTO_REGISTER_BYTES
            var remainingHashFiles = if (root.ownedByRun == null) 96 else 24
            val queue = ArrayDeque<Pair<Path, Int>>()
            if (base == null || !Files.isDirectory(base, NOFOLLOW_LINKS) || Files.isSymbolicLink(root.directory.toPath())) {
                if (root.ownedByRun == null || root.directory.exists()) failures++
            } else queue.addLast(base to 0)
            // 按层访问。根目录的普通文件先于任何深层目录，任何一个根耗尽额度不影响下一个。
            while (queue.isNotEmpty()) {
                val (directory, level) = queue.removeFirst()
                var offset = 0
                try {
                    if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) { failures++; continue }
                    Files.newDirectoryStream(directory).use { children ->
                        for (file in children) {
                            if (visited >= MAX_SCANNED_ENTRIES) {
                                report.put("next_directory", base!!.relativize(directory).toString().replace(File.separatorChar, '/'))
                                    .put("next_offset", offset)
                                break
                            }
                            visited++
                            offset++
                            val name = file.fileName.toString()
                            val attrs = runCatching { Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
                                .getOrNull()
                            if (attrs == null) { failures++; continue }
                            if (attrs.isDirectory) {
                                if (name in EXCLUDED_DIRECTORIES || name == WorkspaceLayout.OUTPUT_ROOT ||
                                    name == "artifacts" && directory == base) continue
                                if (level + 1 >= MAX_SCAN_DEPTH) {
                                    if (depth++ == 0) report.put("depth_resume", base!!.relativize(file).toString().replace(File.separatorChar, '/'))
                                } else queue.addLast(file to level + 1)
                                continue
                            }
                            if (!attrs.isRegularFile || name.endsWith(".tmp", true) || name.endsWith(".partial", true)) continue
                            val value = file.toFile()
                            if (root.deliverableExtensionsOnly && !isAutoDeliverableTerminalFile(value, true)) continue
                            val shortHash = if (attrs.size() in 1..remainingHashBytes && remainingHashFiles > 0) {
                                remainingHashFiles--
                                remainingHashBytes -= attrs.size()
                                runCatching { VerifiedFileDelivery.digest(file) }.getOrElse { failures++; "" }
                            } else ""
                            val version = listOf(attrs.size(), attrs.lastModifiedTime(), attrs.fileKey(), shortHash).joinToString("|")
                            if (include(file, version, attrs)) {
                                val relative = base!!.relativize(file).toString().replace(File.separatorChar, '/')
                                found.putIfAbsent(file, Candidate(index, relative, value, version))
                            }
                        }
                    }
                    if (report.has("next_offset")) break
                } catch (_: Exception) { failures++ }
            }
            report.put("visited", visited).put("access_failures", failures).put("depth_skipped", depth)
                .put("incomplete", failures != 0 || depth != 0 || report.has("next_offset"))
        }
        return TerminalScan(found, reports)
    }

    fun terminalDescriptors(
        found: Map<Path, Candidate>,
        roots: Collection<TerminalScanRoot>,
    ): List<JSONObject> = found.values.sortedWith(
        compareByDescending<Candidate> { roots.elementAt(it.rootIndex).ownedByRun != null }
            .thenByDescending { it.file.lastModified() }.thenBy { it.relative },
    ).map { item ->
        val root = roots.elementAt(item.rootIndex)
        val relative = item.relative
        JSONObject().put("root_index", item.rootIndex).put("environment", root.environment)
            .put("path", relative)
            .put("deliver_path", root.deliveryBasePath?.trimEnd('/')?.plus("/$relative") ?: relative)
            .put("size_bytes", item.file.length()).put("modified_at", item.file.lastModified())
            .apply {
                val hash = item.version.substringAfterLast('|')
                if (root.ownedByRun != null && hash.length == 64) put("source_sha256", hash)
            }
    }

    fun isIntermediate(path: String): Boolean {
        val parts = path.lowercase().split('/')
        val name = parts.last()
        return parts.dropLast(1).any { it in EXCLUDED_DIRECTORIES } ||
            name in EXCLUDED_FILENAMES || EXCLUDED_SUFFIXES.any { name.endsWith(it) }
    }

    fun isAutoDeliverableTerminalFile(file: File, deliverableExtensionsOnly: Boolean): Boolean {
        val name = file.name
        if (name.isBlank() || name.startsWith('.')) return false
        val size = file.length()
        if (size <= 0L || size > MAX_AUTO_REGISTER_BYTES) return false
        val lower = name.lowercase()
        if (lower in EXCLUDED_FILENAMES) return false
        if (EXCLUDED_SUFFIXES.any { lower.endsWith(it) }) return false
        if (!deliverableExtensionsOnly) return true
        val ext = file.extension.lowercase()
        return ext in DELIVERABLE_EXTENSIONS
    }

    private const val MAX_SCAN_DEPTH = 8
    private const val MAX_SCANNED_ENTRIES = 4_000
    private const val MAX_AUTO_REGISTER_BYTES = 100L * 1024 * 1024
    private val EXCLUDED_DIRECTORIES = setOf(
        ".git", ".gradle", ".kotlin", ".analysis", ".cxx", "build", "node_modules", "__pycache__",
    )
    private val EXCLUDED_FILENAMES = setOf("thumbs.db", "desktop.ini")
    private val EXCLUDED_SUFFIXES = setOf(
        ".tmp", ".partial", ".part", ".crdownload", ".obj", ".temp", ".lock", ".pyc", ".pyo", ".swp", ".swo", ".bak", ".o", ".a", ".class", ".d", ".pid", "~",
    )
    private val DELIVERABLE_EXTENSIONS = setOf(
        "pdf", "png", "jpg", "jpeg", "webp", "gif", "svg", "bmp",
        "csv", "tsv", "xlsx", "xls", "docx", "doc", "pptx", "ppt", "odt", "rtf",
        "md", "txt", "html", "htm", "json", "xml", "yaml", "yml",
        "zip", "tar", "gz", "tgz", "7z", "apk",
        "mp3", "wav", "ogg", "m4a", "flac", "mp4", "webm", "mov",
        "py", "js", "ts", "kt", "java", "c", "cpp", "h", "go", "rs", "sh", "sql", "tex",
    )
}
