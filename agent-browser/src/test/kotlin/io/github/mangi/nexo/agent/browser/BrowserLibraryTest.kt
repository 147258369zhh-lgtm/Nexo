package io.github.mangi.nexo.agent.browser

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import android.app.Application
import java.io.File
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BrowserLibraryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val file get() = File(app.filesDir, "browser/bookmarks_history.json")
    private val store = BrowserBookmarksStore

    @Test
    fun browserAdBlockBlocksTrackersAndAllowsNormalDomains() {
        BrowserAdBlockPolicy.enabled = true
        assertTrue(BrowserAdBlockPolicy.isBlockedHost("googleads.g.doubleclick.net"))
        assertTrue(BrowserAdBlockPolicy.isBlockedHost("hm.baidu.com"))
        assertTrue(BrowserAdBlockPolicy.isBlockedHost("sub.cpro.baidu.com"))
        assertFalse(BrowserAdBlockPolicy.isBlockedHost("www.baidu.com"))
        assertFalse(BrowserAdBlockPolicy.isBlockedHost("github.com"))
        assertFalse(BrowserAdBlockPolicy.isBlockedHost("chat.deepseek.com"))
        assertFalse(BrowserAdBlockPolicy.isBlockedHost(""))
    }

    @Test
    fun browserBookmarksStorePersistsBookmarksHistoryAndOmniboxSuggestions() = runBlocking {
        val initial = BrowserBookmarksStore.load(app)
        assertTrue(initial.bookmarks.size >= 6)

        val (afterAdd, added) = BrowserBookmarksStore.toggleBookmark(app, "https://kotlinlang.org/", "Kotlin 官网")
        assertTrue(added)
        assertTrue(BrowserBookmarksStore.isBookmarked(afterAdd, "https://kotlinlang.org"))

        val withHistory = BrowserBookmarksStore.recordHistory(app, "https://developer.android.com/", "Android Developers")
        assertEquals(1, withHistory.history.size)

        val suggestions = BrowserBookmarksStore.suggest("kotlin", withHistory)
        assertEquals(1, suggestions.size)
        assertTrue(suggestions.first().isBookmark)
        assertEquals("https://kotlinlang.org/", suggestions.first().url)

        val historySuggestions = BrowserBookmarksStore.suggest("android", withHistory)
        assertEquals(1, historySuggestions.size)
        assertFalse(historySuggestions.first().isBookmark)

        val cleared = BrowserBookmarksStore.clearHistory(app)
        assertTrue(cleared.history.isEmpty())
    }

    @Test
    fun concurrentWindowsPublishTheLastSavedState() = runBlocking {
        val writes = List(16) { index ->
            async { store.addBookmark(app, "https://example.org/$index", "item $index") }
        }
        writes.awaitAll()
        val visible = store.state.value
        assertEquals(16, visible.bookmarks.count { it.url.startsWith("https://example.org/") })
        assertEquals(visible, store.load(app))
    }

    @Test
    fun failedWriteNeverReportsSuccessOrReplacesPreviousData() = runBlocking {
        val saved = store.load(app)
        assertTrue(File(file.parentFile, "${file.name}.tmp").mkdir())
        assertThrows(IOException::class.java) {
            runBlocking { store.addBookmark(app, "https://example.org/", "example") }
        }
        assertEquals(saved, store.load(app))
    }

    @Test
    fun unreadableExistingLibraryCannotBeOverwrittenByAnAutomaticVisit() = runBlocking {
        store.load(app)
        file.writeText("{truncated")
        assertThrows(IOException::class.java) {
            runBlocking { store.recordHistory(app, "https://example.org/", "example") }
        }
        assertEquals("{truncated", file.readText())
    }

    @Test
    fun visitsBookmarksAndSuggestionsRoundTripAcrossReopen() = runBlocking {
        val url = "https://example.org/page"
        val defaults = store.load(app)
        assertEquals(8, defaults.bookmarks.size)
        assertEquals(defaults, store.recordHistory(app, "about:blank", "blank"))
        store.recordHistory(app, url, "first", 100)
        store.recordHistory(app, "$url/", "last", 200)
        val (added, didAdd) = store.toggleBookmark(app, url, "saved")
        assertTrue(didAdd)
        assertEquals(added, store.load(app))
        assertEquals(200L, added.history.single().visitedAt)
        assertEquals(BrowserSuggestion(url, "saved", true), store.suggest("example.org", added).single())
        val edited = store.updateBookmark(app, url, "$url/2", "new")
        assertEquals(added.bookmarks.first().addedAt, edited.bookmarks.first().addedAt)
        assertEquals(2, store.suggest("example.org", edited).size)
        assertFalse(store.toggleBookmark(app, "$url/2", "new").second)
        assertEquals(defaults, store.clearHistory(app))
        assertTrue(JSONObject(file.readText()).getBoolean("initialized"))
    }

    @Test
    fun initializedEmptyLibraryAndLimitsArePreserved() = runBlocking {
        store.load(app)
        val bookmarks = List(120) { """{"url":"https://example.org/$it","addedAt":$it}""" }
        val history = List(200) { """{"url":"https://example.org/$it","visitedAt":$it}""" }
        file.writeText("""{"initialized":true,"bookmarks":$bookmarks,"history":$history}""")
        store.addBookmark(app, "https://example.org/new", "new")
        val next = store.recordHistory(app, "https://example.org/new", "new", 500)
        assertEquals(120, next.bookmarks.size)
        assertEquals(200, next.history.size)
        assertEquals(118L, next.bookmarks.last().addedAt)
        assertEquals(198L, next.history.last().visitedAt)
        file.writeText("""{"initialized":true,"bookmarks":[],"history":[]}""")
        assertTrue(store.load(app).bookmarks.isEmpty())
    }
}
