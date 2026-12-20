package io.github.mangi.nexo.agent.terminal

import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * 宿主侧 `<2ms` 轻量探测 Ubuntu rootfs 内已安装的精选 CLI 清单，
 * 并压缩为单行 `<200` 字符摘要注入 Prompt，避免把大量工具 schema 塞进模型上下文。
 */
object LinuxCliInventoryProbe {
    const val DEFAULT_MAX_LINE_CHARS: Int = 190

    val CURATED_BINARIES: List<String> = listOf(
        "nexo",
        "uv",
        "python3",
        "pip",
        "node",
        "npm",
        "npx",
        "git",
        "curl",
        "jq",
        "rg",
        "fd",
        "sqlite3",
        "ffmpeg",
        "gh",
        "pandoc",
        "pdftotext",
        "magick",
        "7z",
        "aria2c",
        "rsync",
        "ssh",
        "gcc",
        "go",
        "rustc",
        "java",
        "apktool",
        "jadx",
        "psql",
        "redis-cli",
        "rclone",
        "tesseract",
        "nginx",
        "typst",
        "yt-dlp",
        "sox",
        "nexo-duckdb",
        "tmux",
        "yq",
        "sqlite-utils",
        "datasette",
    )

    private val SCAN_RELATIVE_DIRS: List<String> = listOf(
        "opt/nexo/venv/bin",
        "usr/local/bin",
        "usr/bin",
    )

    fun probeInstalled(rootfsPath: String?): List<String> {
        if (rootfsPath.isNullOrBlank()) return emptyList()
        val rootfs = File(rootfsPath)
        if (!rootfs.isDirectory) return emptyList()
        val binDirs = SCAN_RELATIVE_DIRS.map { File(rootfs, it) }.filter { it.isDirectory }
        if (binDirs.isEmpty()) return emptyList()
        return CURATED_BINARIES.filter { name ->
            binDirs.any { dir ->
                val candidate = File(dir, name)
                isInstalled(rootfs, candidate)
            }
        }
    }

    // Resolve only inside this rootfs. Broken links and host-side binaries are not guest tools.
    private fun isInstalled(rootfs: File, candidate: File): Boolean = try {
        candidate.isFile && candidate.length() > 0 && Files.isExecutable(candidate.toPath()) &&
            candidate.canonicalFile.toPath().startsWith(rootfs.canonicalFile.toPath())
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    fun formatCompactPromptLine(
        installed: List<String>,
        maxChars: Int = DEFAULT_MAX_LINE_CHARS,
    ): String {
        val unique = installed.map(String::trim).filter(String::isNotEmpty).distinct()
        if (unique.isEmpty()) return ""
        val effectiveMax = maxChars.coerceIn(32, 199)
        val prefix = "已装CLI: "
        val full = prefix + unique.joinToString(",")
        if (full.length <= effectiveMax) return full

        val shown = mutableListOf<String>()
        for (i in unique.indices) {
            val remaining = unique.size - (i + 1)
            val suffix = if (remaining > 0) " (+$remaining)" else ""
            val candidate = prefix + (shown + unique[i]).joinToString(",") + suffix
            if (candidate.length > effectiveMax) break
            shown += unique[i]
        }
        val omitted = unique.size - shown.size
        return if (shown.isEmpty()) {
            (prefix + "(+${unique.size})").take(effectiveMax)
        } else if (omitted > 0) {
            prefix + shown.joinToString(",") + " (+$omitted)"
        } else {
            prefix + shown.joinToString(",")
        }
    }

    fun compactPromptLineForRootfs(
        rootfsPath: String?,
        maxChars: Int = DEFAULT_MAX_LINE_CHARS,
    ): String = formatCompactPromptLine(probeInstalled(rootfsPath), maxChars)
}
