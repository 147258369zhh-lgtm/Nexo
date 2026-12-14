package io.github.mangi.nexo.ui.screens.browser

import android.content.Context
import android.net.Uri
import java.io.File
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

internal data class BrowserBookmark(
    val url: String,
    val title: String,
    val addedAt: Long = System.currentTimeMillis(),
)

internal data class BrowserHistoryEntry(
    val url: String,
    val title: String,
    val visitedAt: Long = System.currentTimeMillis(),
)

internal data class BrowserSuggestion(
    val url: String,
    val title: String,
    val isBookmark: Boolean,
)

internal data class BrowserLibraryState(
    val bookmarks: List<BrowserBookmark> = emptyList(),
    val history: List<BrowserHistoryEntry> = emptyList(),
)

/**
 * Lightweight file-backed bookmarks & history store (zero new SQLite databases).
 * Stored at `filesDir/browser/bookmarks_history.json` with atomic write-and-rename.
 */
internal object BrowserBookmarksStore {
    private const val DIR_NAME = "browser"
    private const val FILE_NAME = "bookmarks_history.json"
    private const val MAX_BOOKMARKS = 120
    private const val MAX_HISTORY = 200
    private val lock = Any()

    internal val defaultSpeedDialBookmarks: List<BrowserBookmark> = listOf(
        BrowserBookmark("https://www.baidu.com/", "百度", 1L),
        BrowserBookmark("https://cn.bing.com/", "必应", 2L),
        BrowserBookmark("https://github.com/", "GitHub", 3L),
        BrowserBookmark("https://www.zhihu.com/", "知乎", 4L),
        BrowserBookmark("https://www.bilibili.com/", "Bilibili", 5L),
        BrowserBookmark("https://zh.wikipedia.org/", "维基百科", 6L),
        BrowserBookmark("https://chat.deepseek.com/", "DeepSeek", 7L),
        BrowserBookmark("https://news.ycombinator.com/", "Hacker News", 8L),
    )

    private fun storeFile(context: Context): File =
        File(File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }, FILE_NAME)

    fun load(context: Context): BrowserLibraryState = synchronized(lock) {
        val file = storeFile(context)
        if (!file.isFile) {
            val initial = BrowserLibraryState(bookmarks = defaultSpeedDialBookmarks, history = emptyList())
            saveLocked(file, initial)
            return initial
        }
        val raw = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull()
        val obj = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return BrowserLibraryState(bookmarks = defaultSpeedDialBookmarks)
        val initialized = obj.optBoolean("initialized", false)
        val bookmarks = parseBookmarks(obj.optJSONArray("bookmarks"))
        val history = parseHistory(obj.optJSONArray("history"))
        val resolvedBookmarks = if (!initialized && bookmarks.isEmpty()) defaultSpeedDialBookmarks else bookmarks
        BrowserLibraryState(bookmarks = resolvedBookmarks, history = history)
    }

    fun isBookmarked(state: BrowserLibraryState, url: String): Boolean {
        val norm = normalizeUrl(url) ?: return false
        return state.bookmarks.any { normalizeUrl(it.url) == norm }
    }

    fun toggleBookmark(context: Context, url: String, title: String): Pair<BrowserLibraryState, Boolean> = synchronized(lock) {
        val cleanUrl = url.trim()
        val norm = normalizeUrl(cleanUrl) ?: return load(context) to false
        val current = load(context)
        val exists = current.bookmarks.any { normalizeUrl(it.url) == norm }
        val nextBookmarks = if (exists) {
            current.bookmarks.filterNot { normalizeUrl(it.url) == norm }
        } else {
            val label = title.trim().ifBlank { hostOf(cleanUrl) }.take(60)
            (listOf(BrowserBookmark(cleanUrl, label, System.currentTimeMillis())) + current.bookmarks).take(MAX_BOOKMARKS)
        }
        val updated = current.copy(bookmarks = nextBookmarks)
        saveLocked(storeFile(context), updated)
        updated to !exists
    }

    fun addBookmark(context: Context, url: String, title: String): BrowserLibraryState = synchronized(lock) {
        val cleanUrl = url.trim()
        val norm = normalizeUrl(cleanUrl) ?: return load(context)
        val current = load(context)
        val label = title.trim().ifBlank { hostOf(cleanUrl) }.take(60)
        val filtered = current.bookmarks.filterNot { normalizeUrl(it.url) == norm }
        val updated = current.copy(
            bookmarks = (listOf(BrowserBookmark(cleanUrl, label, System.currentTimeMillis())) + filtered).take(MAX_BOOKMARKS),
        )
        saveLocked(storeFile(context), updated)
        updated
    }

    fun removeBookmark(context: Context, url: String): BrowserLibraryState = synchronized(lock) {
        val norm = normalizeUrl(url) ?: return load(context)
        val current = load(context)
        val updated = current.copy(bookmarks = current.bookmarks.filterNot { normalizeUrl(it.url) == norm })
        saveLocked(storeFile(context), updated)
        updated
    }

    fun updateBookmark(context: Context, oldUrl: String, newUrl: String, newTitle: String): BrowserLibraryState = synchronized(lock) {
        val cleanNewUrl = newUrl.trim()
        val oldNorm = normalizeUrl(oldUrl) ?: return load(context)
        val newNorm = normalizeUrl(cleanNewUrl) ?: return load(context)
        val current = load(context)
        val label = newTitle.trim().ifBlank { hostOf(cleanNewUrl) }.take(60)
        var replaced = false
        val next = buildList {
            for (item in current.bookmarks) {
                val itemNorm = normalizeUrl(item.url)
                if (itemNorm == oldNorm) {
                    if (!replaced) {
                        add(item.copy(url = cleanNewUrl, title = label))
                        replaced = true
                    }
                } else if (itemNorm != newNorm) {
                    add(item)
                }
            }
            if (!replaced) {
                add(0, BrowserBookmark(cleanNewUrl, label, System.currentTimeMillis()))
            }
        }.take(MAX_BOOKMARKS)
        val updated = current.copy(bookmarks = next)
        saveLocked(storeFile(context), updated)
        updated
    }

    fun recordHistory(context: Context, url: String, title: String, nowMs: Long = System.currentTimeMillis()): BrowserLibraryState =
        synchronized(lock) {
            val cleanUrl = url.trim()
            if (!cleanUrl.startsWith("http://", ignoreCase = true) && !cleanUrl.startsWith("https://", ignoreCase = true)) {
                return load(context)
            }
            val norm = normalizeUrl(cleanUrl) ?: return load(context)
            val current = load(context)
            val label = title.trim().ifBlank { hostOf(cleanUrl) }.take(100)
            val deduped = current.history.filterNot { normalizeUrl(it.url) == norm }
            val updated = current.copy(
                history = (listOf(BrowserHistoryEntry(cleanUrl, label, nowMs)) + deduped).take(MAX_HISTORY),
            )
            saveLocked(storeFile(context), updated)
            updated
        }

    fun clearHistory(context: Context): BrowserLibraryState = synchronized(lock) {
        val current = load(context)
        val updated = current.copy(history = emptyList())
        saveLocked(storeFile(context), updated)
        updated
    }

    fun suggest(
        query: String,
        state: BrowserLibraryState,
        limit: Int = 6,
    ): List<BrowserSuggestion> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return emptyList()
        val seen = linkedSetOf<String>()
        val results = mutableListOf<BrowserSuggestion>()
        for (bm in state.bookmarks) {
            if (bm.title.lowercase().contains(needle) || bm.url.lowercase().contains(needle)) {
                val key = normalizeUrl(bm.url) ?: bm.url
                if (seen.add(key)) results += BrowserSuggestion(bm.url, bm.title, isBookmark = true)
            }
            if (results.size >= limit) return results
        }
        for (item in state.history) {
            if (item.title.lowercase().contains(needle) || item.url.lowercase().contains(needle)) {
                val key = normalizeUrl(item.url) ?: item.url
                if (seen.add(key)) results += BrowserSuggestion(item.url, item.title, isBookmark = false)
            }
            if (results.size >= limit) return results
        }
        return results
    }

    private fun parseBookmarks(arr: JSONArray?): List<BrowserBookmark> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (url.isEmpty()) continue
                add(BrowserBookmark(url, obj.optString("title").ifBlank { hostOf(url) }, obj.optLong("addedAt", 0L)))
            }
        }
    }

    private fun parseHistory(arr: JSONArray?): List<BrowserHistoryEntry> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                if (url.isEmpty()) continue
                add(BrowserHistoryEntry(url, obj.optString("title").ifBlank { hostOf(url) }, obj.optLong("visitedAt", 0L)))
            }
        }
    }

    private fun saveLocked(file: File, state: BrowserLibraryState) {
        runCatching {
            val root = JSONObject()
                .put("initialized", true)
                .put(
                    "bookmarks",
                    JSONArray().apply {
                        state.bookmarks.forEach {
                            put(JSONObject().put("url", it.url).put("title", it.title).put("addedAt", it.addedAt))
                        }
                    },
                )
                .put(
                    "history",
                    JSONArray().apply {
                        state.history.forEach {
                            put(JSONObject().put("url", it.url).put("title", it.title).put("visitedAt", it.visitedAt))
                        }
                    },
                )
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString(), StandardCharsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), StandardCharsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun normalizeUrl(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        return trimmed.trimEnd('/').lowercase()
    }

    private fun hostOf(url: String): String =
        runCatching { Uri.parse(url).host }.getOrNull().orEmpty().ifBlank { url.take(40) }
}

/** Persists browser feature toggles alongside search engine inside existing `nexo_browser_prefs`. */
internal object BrowserFeaturePrefs {
    private const val KEY_AD_BLOCK = "ad_block_enabled"
    private const val KEY_DARK_WEB = "dark_web_enabled"

    fun isAdBlockEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(BrowserSearchEnginePrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AD_BLOCK, true)

    fun setAdBlockEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(BrowserSearchEnginePrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AD_BLOCK, enabled)
            .apply()
    }

    fun isDarkWebEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(BrowserSearchEnginePrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DARK_WEB, false)

    fun setDarkWebEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(BrowserSearchEnginePrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DARK_WEB, enabled)
            .apply()
    }
}
