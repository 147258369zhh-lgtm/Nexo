package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend
import io.github.zhh_lgtm.nexo.workspace.files.FileToolKind
import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import io.github.zhh_lgtm.nexo.workspace.files.FileToolDirectoryPage
import io.github.zhh_lgtm.nexo.workspace.files.FileToolBackend
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** 游标保留有限深度的目录栈和当前文本位置；每轮只扫描有界条目与字节。 */
class FileToolSearch(
    private val backend: FileToolBackend,
    private val nanoTime: () -> Long = System::nanoTime,
    private val softTimeLimitNanos: Long = 5_000_000_000L,
) {
    fun glob(path: String, pattern: String, limit: Int, cursor: String?, includeHidden: Boolean): String =
        search(path, pattern, null, limit, cursor, includeHidden, true, false, 0)

    fun grep(
        path: String,
        query: String,
        glob: String,
        limit: Int,
        cursor: String?,
        includeHidden: Boolean,
        caseSensitive: Boolean,
        regex: Boolean = false,
        contextLines: Int = 0,
    ): String = search(path, glob, query, limit, cursor, includeHidden, caseSensitive, regex, contextLines)

    private fun search(
        path: String, pattern: String, query: String?, limit: Int, cursor: String?,
        includeHidden: Boolean, caseSensitive: Boolean, regex: Boolean, contextLines: Int,
    ): String {
        fun run(pageLimit: Int, pageCursor: String?) = searchOnce(
            path, pattern, query, pageLimit, pageCursor, includeHidden, caseSensitive, regex, contextLines,
        )
        val first = run(limit, cursor)
        if (cursor.isNullOrBlank() || JSONObject(first).optString("code") != "STALE_CURSOR") return first
        fun restart(): String {
            backend.checkActive()
            val restarted = JSONObject(run(limit, null))
            if (restarted.optBoolean("ok")) restarted.put("cursor_rescanned", true).put("rescan_from_start", true)
            return restarted.toString()
        }
        val emitted = try {
            val json = JSONObject(String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8))
            if (!json.has("emitted") || json.optInt("skipped") != 0) null
            else json.getLong("emitted").also { require(it >= 0) }
        } catch (_: IllegalArgumentException) { return first }
          catch (_: org.json.JSONException) { return first }
        if (emitted == null) return restart()
        var remaining = emitted
        var replayCursor: String? = null
        var pages = 0
        while (remaining > 0) {
            if (++pages > MAX_REPLAY_PAGES) return restart()
            val replay = JSONObject(run(minOf(remaining, 200L).toInt(), replayCursor))
            if (!replay.optBoolean("ok")) return replay.toString()
            if (replay.optInt("total_skipped") != 0) return restart()
            remaining -= replay.getInt("count")
            replayCursor = if (replay.isNull("next_cursor")) null else replay.getString("next_cursor")
            if (replayCursor == null) {
                if (remaining > 0) return restart()
                return replay.put("matches", JSONArray()).put("count", 0).put("cursor_rescanned", true).toString()
            }
        }
        val resumed = JSONObject(run(limit, replayCursor))
        if (resumed.optBoolean("ok")) resumed.put("cursor_rescanned", true)
        return resumed.toString()
    }

    private fun searchOnce(
        path: String,
        pattern: String,
        query: String?,
        limit: Int,
        cursor: String?,
        includeHidden: Boolean,
        caseSensitive: Boolean,
        regex: Boolean,
        contextLines: Int,
    ): String = fileToolOperation(if (query == null) "glob_files" else "grep_files") {
        require(limit > 0)
        if (contextLines !in 0..5) {
            throw FileToolException("INVALID_ARGUMENT", "context_lines 必须在 0 到 5 之间")
        }
        if (query != null && (query.isEmpty() || query.length > 512 || query.contains('\n') || query.contains('\r'))) {
            throw FileToolException("INVALID_QUERY", "搜索词必须为 1 到 512 个字符的单行文本")
        }
        val compiledRegex = if (query != null && regex) {
            runCatching {
                Regex(query, if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
            }.getOrElse {
                throw FileToolException("INVALID_QUERY", "正则表达式语法无效")
            }
        } else null
        val root = backend.resolve(path)
        val rootStat = backend.stat(root)
        if (rootStat.kind != FileToolKind.DIRECTORY) throw FileToolException("NOT_DIRECTORY", "搜索范围必须是目录")
        val matcher = FileToolGlob(pattern)
        val signature = digest(JSONObject().put("tool", if (query == null) "glob_files" else "grep_files")
            .put("root", root).put("pattern", pattern).put("query", query ?: JSONObject.NULL)
            .put("include_hidden", includeHidden).put("case_sensitive", caseSensitive)
            .put("regex", regex).put("context_lines", contextLines)
            .put("environment", backend.environment).put("identity", backend.identity).toString())
        val state = if (cursor.isNullOrBlank()) State(mutableListOf(Frame("", 0, rootStat.revision))) else decodeCursor(cursor, signature)
        var stale = false
        if (!cursor.isNullOrBlank()) state.frames.forEach { frame ->
            val current = if (frame.relative.isEmpty()) rootStat else backend.stat(join(root, frame.relative))
            val delimiter = when (backend) {
                is ShellFileToolBackend -> '.'
                is LocalFileToolBackend -> '|'
                else -> null
            }
            if (current.kind != FileToolKind.DIRECTORY || delimiter != null &&
                current.revision.substringBefore(delimiter) != frame.revision.substringBefore(delimiter)) {
                throw FileToolException("DIRECTORY_REPLACED", "搜索目录已被替换，请重新确认目录")
            }
            if (current.revision != frame.revision.substringBefore('#')) {
                stale = true
            }
        }
        if (stale) throw FileToolException("STALE_CURSOR", "搜索目录已变化，请重新开始搜索")
        val startedAt = nanoTime()
        val timeExpired = { nanoTime() - startedAt >= softTimeLimitNanos }
        val matches = JSONArray()
        val skipped = JSONArray()
        val skippedBefore = state.skipped
        var entryBudget = MAX_ENTRIES
        var byteBudget = MAX_BYTES
        var outputChars = 0
        val maxResults = limit.coerceAtMost(200)
        var stopReason = "complete"
        val reader = FileToolTextReader(backend)
        val directoryPages = mutableMapOf<String, CachedPage>()
        while (matches.length() < maxResults && outputChars < MAX_MATCH_CHARS) {
            backend.checkActive()
            if (timeExpired() && (entryBudget < MAX_ENTRIES || byteBudget < MAX_BYTES)) { stopReason = "time_limit"; break }
            if (state.pending == null) {
                if (entryBudget <= 0) { stopReason = "entry_limit"; break }
                val next = nextFile(root, state, matcher, includeHidden, entryBudget, skipped, directoryPages, timeExpired)
                entryBudget -= next.visited
                state.pending = next.file
                if (next.file == null) {
                    if (state.frames.isNotEmpty()) stopReason = if (next.timeLimited) "time_limit" else "entry_limit"
                    break
                }
            }
            val pending = state.pending!!
            if (query == null) {
                val item = JSONObject().put("path", join(root, pending.relative)).put("relative_path", pending.relative)
                val cost = item.toString().length
                if (matches.length() > 0 && outputChars + cost > MAX_MATCH_CHARS) { stopReason = "output_limit"; break }
                matches.put(item)
                outputChars += cost
                state.pending = null
                continue
            }
            if (timeExpired() && entryBudget < MAX_ENTRIES) { stopReason = "time_limit"; break }
            if (byteBudget < 4) { stopReason = "byte_limit"; break }
            val filePath = join(root, pending.relative)
            try {
                val stat = backend.stat(filePath)
                if (stat.revision != pending.revision) throw FileToolException("STALE_CURSOR", "搜索中的文件已变化，请重新开始搜索")
                val chunk = reader.read(stat, pending.offset, minOf(16_000, byteBudget))
                if (chunk.text.isEmpty()) { state.pending = null; continue }
                var position = 0
                var paused = false
                while (position < chunk.text.length) {
                    backend.checkActive()
                    if (position > 0 && timeExpired()) { stopReason = "time_limit"; paused = true; break }
                    val newline = chunk.text.indexOf('\n', position)
                    val end = if (newline >= 0) newline else chunk.text.length
                    val segment = chunk.text.substring(position, end)
                    val combined = pending.tail + segment
                    val matchBounds = if (pending.lineMatched) null else if (compiledRegex != null) {
                        compiledRegex.find(combined)?.let { it.range.first to (it.range.last + 1) }
                    } else {
                        val found = combined.indexOf(query, ignoreCase = !caseSensitive)
                        if (found >= 0) found to (found + query.length) else null
                    }
                    if (matchBounds != null) {
                        val (foundStart, foundEnd) = matchBounds
                        val snippetStart = (foundStart - 100).coerceAtLeast(0)
                        val snippetEnd = (foundEnd + 100).coerceAtMost(combined.length)
                        val item = JSONObject().put("path", filePath).put("relative_path", pending.relative)
                            .put("line", pending.line).put("text", safeSubstring(combined, snippetStart, snippetEnd))
                            .put("match_offset_bytes", pending.offset - pending.tail.toByteArray(Charsets.UTF_8).size + combined.substring(0, foundStart).toByteArray(Charsets.UTF_8).size)
                            .put("line_truncated", pending.tail.isNotEmpty() || snippetStart > 0 || snippetEnd < combined.length || (newline < 0 && !chunk.eof))
                        if (contextLines > 0) {
                            if (pending.beforeLines.isNotEmpty()) {
                                item.put("before_context", JSONArray(pending.beforeLines.toList()))
                            }
                            if (newline >= 0) {
                                val after = collectAfterContext(chunk.text, newline + 1, contextLines)
                                if (after.isNotEmpty()) item.put("after_context", JSONArray(after))
                            }
                        }
                        val cost = item.toString().length
                        if (matches.length() > 0 && outputChars + cost > MAX_MATCH_CHARS) {
                            stopReason = "output_limit"
                            paused = true
                            break
                        }
                        matches.put(item)
                        outputChars += cost
                        pending.lineMatched = true
                    }
                    val consumedEnd = if (newline >= 0) newline + 1 else end
                    val consumedBytes = chunk.text.substring(position, consumedEnd).toByteArray(Charsets.UTF_8).size
                    pending.offset += consumedBytes
                    byteBudget -= consumedBytes
                    position = consumedEnd
                    if (newline >= 0) {
                        if (contextLines > 0) {
                            pending.beforeLines.addLast(safeSubstring(combined, 0, minOf(combined.length, 300)))
                            while (pending.beforeLines.size > contextLines) pending.beforeLines.removeFirst()
                        }
                        pending.line++
                        pending.tail = ""
                        pending.lineMatched = false
                    } else {
                        val keepChars = if (compiledRegex != null) 512 else (query.length - 1).coerceAtLeast(0)
                        pending.tail = safeSuffix(combined, keepChars)
                    }
                    if (matches.length() >= maxResults) { stopReason = "result_limit"; paused = true; break }
                }
                if (backend.stat(filePath).revision != stat.revision) throw FileToolException("STALE_CURSOR", "搜索期间文件已变化，请重新开始搜索")
                if (pending.offset >= stat.sizeBytes) state.pending = null
                if (paused) break
            } catch (error: FileToolException) {
                backend.checkActive()
                if (error.isGlobalFailure()) throw error
                skip(state, skipped, pending.relative, error.code)
                state.pending = null
            } catch (_: IOException) {
                backend.checkActive()
                skip(state, skipped, pending.relative, "FILE_UNREADABLE")
                state.pending = null
            } catch (_: SecurityException) {
                backend.checkActive()
                skip(state, skipped, pending.relative, "FILE_ACCESS_DENIED")
                state.pending = null
            }
        }
        if (state.emitted >= 0) state.emitted += matches.length()
        val hasMore = state.pending != null || state.frames.isNotEmpty()
        if (hasMore && stopReason == "complete") stopReason = "result_limit"
        JSONObject().put("ok", true).put("tool", if (query == null) "glob_files" else "grep_files")
            .put("environment", backend.environment).put("identity", backend.identity).put("path", root)
            .put("matches", matches).put("count", matches.length()).put("truncated", hasMore)
            .put("partial", hasMore || state.skipped > 0)
            .put("complete", !hasMore && state.skipped == 0).put("stop_reason", stopReason)
            .put("entries_scanned", MAX_ENTRIES - entryBudget).put("bytes_scanned", MAX_BYTES - byteBudget)
            .put("skipped_files", state.skipped - skippedBefore).put("total_skipped", state.skipped).put("skipped", skipped)
            .put("next_cursor", if (hasMore) encodeCursor(state, signature) else JSONObject.NULL)
    }

    private fun nextFile(root: String, state: State, matcher: FileToolGlob, includeHidden: Boolean, budget: Int, skipped: JSONArray, pages: MutableMap<String, CachedPage>, timeExpired: () -> Boolean): NextFile {
        var visited = 0
        while (state.frames.isNotEmpty() && visited < budget) {
            backend.checkActive()
            // 一次列表返回后至少消费一个条目，避免慢文件系统让同一游标反复停在原地。
            if (visited > 0 && timeExpired()) return NextFile(null, visited, timeLimited = true)
            val frame = state.frames.last()
            val cached = pages[frame.relative]
            if (cached != null && frame.offset == cached.offset + cached.page.entries.size && !cached.page.hasMore) {
                pages.remove(frame.relative)
                state.frames.removeAt(state.frames.lastIndex)
                continue
            }
            val page = try {
                if (cached != null && frame.offset >= cached.offset && frame.offset < cached.offset + cached.page.entries.size) cached
                else CachedPage(frame.offset, readPage(join(root, frame.relative), frame, minOf(64, budget - visited)))
                    .also {
                        frame.revision = it.page.revision
                        pages[frame.relative] = it
                    }
            } catch (error: FileToolException) {
                backend.checkActive()
                if (frame.relative.isEmpty() || error.isGlobalFailure()) throw error
                skip(state, skipped, frame.relative, error.code)
                state.frames.removeAt(state.frames.lastIndex)
                continue
            } catch (_: IOException) {
                backend.checkActive()
                skip(state, skipped, frame.relative, "DIRECTORY_UNREADABLE")
                state.frames.removeAt(state.frames.lastIndex)
                continue
            }
            if (page.page.entries.isEmpty()) { state.frames.removeAt(state.frames.lastIndex); continue }
            val entry = page.page.entries[frame.offset - page.offset]
            frame.offset++
            visited++
            if (!includeHidden && entry.name.startsWith('.')) continue
            val relative = if (frame.relative.isEmpty()) entry.name else "${frame.relative}/${entry.name}"
            validateRelative(relative)
            if (entry.kind == FileToolKind.DIRECTORY) {
                if (state.frames.size >= MAX_DEPTH) { skip(state, skipped, relative, "DEPTH_LIMIT"); continue }
                state.frames += Frame(relative, 0, entry.revision)
            } else if (entry.kind == FileToolKind.FILE && matcher.matches(relative)) {
                return NextFile(Pending(relative, 0, 1, entry.revision), visited)
            } else if (entry.kind == FileToolKind.SYMLINK) {
                skip(state, skipped, relative, "SYMLINK_NOT_FOLLOWED")
            }
        }
        return NextFile(null, visited)
    }

    private fun skip(state: State, skipped: JSONArray, relative: String, reason: String) {
        state.skipped++
        if (skipped.length() < 10) skipped.put(JSONObject().put("relative_path", relative).put("reason", reason))
    }

    private fun readPage(path: String, frame: Frame, limit: Int): FileToolDirectoryPage {
        return try {
            backend.list(path, frame.offset, limit, frame.revision)
        } catch (failure: FileToolException) {
            // 上层枚举和第一次进入子目录之间可能有改动。只允许同一个目录重新取首页一次。
            if (failure.code != "STALE_CURSOR" || frame.offset != 0 || '#' in frame.revision) throw failure
            val delimiter = when (backend) {
                is ShellFileToolBackend -> '.'
                is LocalFileToolBackend -> '|'
                else -> throw failure
            }
            val current = backend.stat(path)
            if (current.kind != FileToolKind.DIRECTORY ||
                current.revision.substringBefore(delimiter) != frame.revision.substringBefore(delimiter)) throw failure
            backend.list(path, 0, limit, current.revision)
        }
    }

    private fun encodeCursor(state: State, signature: String): String {
        val frames = JSONArray()
        state.frames.forEach { frames.put(JSONObject().put("path", it.relative).put("offset", it.offset).put("revision", it.revision)) }
        val json = JSONObject().put("version", 1).put("signature", signature).put("frames", frames).put("skipped", state.skipped)
        if (state.emitted >= 0) json.put("emitted", state.emitted)
        state.pending?.let { json.put("pending", JSONObject().put("path", it.relative).put("offset", it.offset).put("line", it.line)
            .put("revision", it.revision).put("tail", it.tail).put("matched", it.lineMatched)) }
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toString().toByteArray(Charsets.UTF_8))
        if (encoded.length > MAX_CURSOR_CHARS) throw FileToolException("CURSOR_LIMIT", "搜索路径过深或过长，请选择更小的搜索目录")
        return encoded
    }

    private fun decodeCursor(cursor: String, signature: String): State = try {
        require(cursor.length <= MAX_CURSOR_CHARS)
        val json = JSONObject(String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8))
        require(json.getInt("version") == 1 && json.getString("signature") == signature)
        val array = json.getJSONArray("frames")
        require(array.length() <= MAX_DEPTH)
        val frames = mutableListOf<Frame>()
        for (index in 0 until array.length()) {
            val frame = array.getJSONObject(index)
            val relative = frame.getString("path").also(::validateRelative)
            val offset = frame.getInt("offset").also { require(it >= 0) }
            frames += Frame(relative, offset, frame.getString("revision"))
        }
        require(frames.isNotEmpty() && frames.first().relative.isEmpty())
        val pending = json.optJSONObject("pending")?.let {
            Pending(it.getString("path").also(::validateRelative), it.getLong("offset").also { offset -> require(offset >= 0) },
                it.getLong("line").also { line -> require(line > 0) }, it.getString("revision"),
                it.getString("tail").also { tail -> require(tail.length <= 512) }, it.getBoolean("matched"))
        }
        State(frames, pending, json.getInt("skipped").also { require(it >= 0) },
            if (json.has("emitted")) json.getLong("emitted").also { require(it >= 0) } else -1)
    } catch (_: IllegalArgumentException) {
        throw FileToolException("INVALID_CURSOR", "搜索游标无效或不属于当前搜索条件")
    } catch (_: org.json.JSONException) {
        throw FileToolException("INVALID_CURSOR", "搜索游标无效")
    }

    private fun validateRelative(value: String) {
        require(!value.startsWith('/') && value.indexOf('\u0000') < 0 && value.split('/').none { it == ".." || it == "." })
    }

    private fun collectAfterContext(text: String, startIndex: Int, limit: Int): List<String> {
        val result = mutableListOf<String>()
        var pos = startIndex
        while (pos < text.length && result.size < limit) {
            val nl = text.indexOf('\n', pos)
            val end = if (nl >= 0) nl else text.length
            result += safeSubstring(text, pos, minOf(end, pos + 300))
            if (nl < 0) break
            pos = nl + 1
        }
        return result
    }

    private fun join(root: String, relative: String): String = if (relative.isEmpty()) root else "${root.trimEnd('/')}/$relative"
    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun safeSubstring(text: String, start: Int, end: Int): String {
        val safeStart = if (start > 0 && text[start].isLowSurrogate()) start - 1 else start
        val safeEnd = if (end < text.length && end > safeStart && text[end - 1].isHighSurrogate()) end - 1 else end
        return text.substring(safeStart, safeEnd)
    }
    private fun safeSuffix(text: String, count: Int): String = if (count == 0) "" else safeSubstring(text, (text.length - count).coerceAtLeast(0), text.length)
    private fun FileToolException.isGlobalFailure(): Boolean = code in setOf(
        "STALE_CURSOR", "DIRECTORY_REPLACED", "FILE_CHANGED", "ROOT_REQUIRED", "CANCELLED", "TERMINAL_CLOSED",
        "LINUX_ENVIRONMENT_NOT_READY", "LINUX_ENVIRONMENT_REQUIRES_ROOT", "INVALID_IDENTITY",
        "FILE_TIMEOUT", "FILE_PROCESS_FAILED",
    )

    private data class Frame(val relative: String, var offset: Int, var revision: String)
    private data class Pending(val relative: String, var offset: Long, var line: Long, val revision: String, var tail: String = "", var lineMatched: Boolean = false, val beforeLines: ArrayDeque<String> = ArrayDeque())
    private data class State(val frames: MutableList<Frame>, var pending: Pending? = null, var skipped: Int = 0, var emitted: Long = 0)
    private data class NextFile(val file: Pending?, val visited: Int, val timeLimited: Boolean = false)
    private data class CachedPage(val offset: Int, val page: FileToolDirectoryPage)

    companion object {
        const val MAX_REPLAY_PAGES = 1_000
        const val MAX_ENTRIES = 2_000
        const val MAX_BYTES = 256 * 1024
        const val MAX_MATCH_CHARS = 12_000
        const val MAX_CURSOR_CHARS = io.github.mangi.nexo.agent.model.AgentFileToolCatalog.MAX_CURSOR_CHARS
        const val MAX_DEPTH = 24
    }
}
