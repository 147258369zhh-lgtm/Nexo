package io.github.mangi.nexo.agent.browser

import android.app.Application
import android.webkit.WebView
import android.widget.FrameLayout
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BrowserTabManagerTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun windowListenersEndOnHandoffSwapAndDetachOnlyForTheirOwner() {
        val manager = BrowserTabManager()
        val previous = FrameLayout(context)
        val current = FrameLayout(context)
        val view = object : WebView(context) {
            var listening = false
            override fun setFindListener(listener: FindListener?) {
                listening = listener != null
                super.setFindListener(listener)
            }
        }
        fun listen() {
            view.setOnLongClickListener { true }
            view.setFindListener { _, _, _ -> }
        }
        fun assertReleased() {
            assertFalse(view.hasOnLongClickListeners())
            assertFalse(view.listening)
        }
        manager.activeTab().webView = view
        try {
            manager.attachContainer(previous, context)
            listen()
            manager.attachContainer(current, context)
            assertReleased()
            listen()
            assertFalse(manager.detachContainer(previous, context))
            assertTrue(view.hasOnLongClickListeners())
            assertTrue(view.listening)
            val second = manager.createTab(switchTo = false).getOrThrow()
            val (first, next) = manager.switchTab(second.tabId)!!
            manager.swapVisibleTab(first, next, context)
            assertReleased()
            manager.switchTab(first.tabId)
            manager.swapVisibleTab(next, first, context)
            listen()
            assertTrue(manager.detachContainer(current, context))
            assertReleased()
        } finally {
            manager.resetAll()
        }
    }

    @Test
    fun createSwitchCloseAndCapAtMaxTabs() {
        val manager = BrowserTabManager()
        assertEquals(1, manager.tabCount())
        assertEquals(BrowserTabManager.FIRST_TAB_ID, manager.activeTabId)

        val createdIds = mutableListOf(BrowserTabManager.FIRST_TAB_ID)
        repeat(BrowserTabManager.MAX_TABS - 1) { index ->
            val tab = manager.createTab("http://127.0.0.1:${3000 + index}").getOrThrow()
            createdIds.add(tab.tabId)
        }
        assertEquals(BrowserTabManager.MAX_TABS, manager.tabCount())
        assertEquals("tab_8", manager.activeTabId)

        // 9th tab must fail cleanly at cap.
        assertTrue(manager.createTab("http://127.0.0.1:9999").isFailure)
        assertEquals(BrowserTabManager.MAX_TABS, manager.tabCount())

        // Switch back to tab_2 and record per-tab errors.
        val switched = manager.switchTab("tab_2")
        assertNotNull(switched)
        assertEquals("tab_2", manager.activeTabId)
        manager.activeTab().devTools.recordConsole("ERROR", "boom", "main.js", 5)
        manager.activeTab().devTools.recordNetwork("GET", "http://127.0.0.1:3000/fail", "fetch", false, 500, false)

        val summaries = manager.summaries()
        assertEquals(BrowserTabManager.MAX_TABS, summaries.size)
        val tab2Summary = summaries.single { it.tabId == "tab_2" }
        assertTrue(tab2Summary.active)
        assertEquals(1, tab2Summary.consoleErrorCount)
        assertEquals(1, tab2Summary.networkErrorCount)
        assertEquals(1, summaries.count { it.active })

        // Close active tab_2 -> falls back to neighbor tab_1.
        val closed = mutableListOf<String>()
        val closeOutcome = manager.closeTab("tab_2") { closed.add(it.tabId) }
        assertNotNull(closeOutcome)
        assertEquals("tab_2", closeOutcome!!.closedTabId)
        assertEquals("tab_1", closeOutcome.newActiveTab.tabId)
        assertEquals(listOf("tab_2"), closed)
        assertEquals(BrowserTabManager.MAX_TABS - 1, manager.tabCount())
    }

    @Test
    fun closingLastTabCreatesFreshBlankActiveTab() {
        val manager = BrowserTabManager()
        val outcome = manager.closeTab(BrowserTabManager.FIRST_TAB_ID)
        assertNotNull(outcome)
        assertEquals(1, manager.tabCount())
        assertEquals(outcome!!.newActiveTab.tabId, manager.activeTabId)
        assertTrue(manager.activeTab().url.isEmpty())
    }

    @Test
    fun foregroundAttachSwapAndDetachPreservesBackgroundTabWebView() {
        val manager = BrowserTabManager()
        val container = FrameLayout(context)
        val tab1 = manager.activeTab().apply {
            webView = WebView(context)
            url = "http://localhost:3000"
        }
        val tab2 = manager.createTab("http://127.0.0.1:8080", switchTo = false).getOrThrow().apply {
            webView = WebView(context)
        }

        try {
            manager.attachContainer(container, context)
            assertSame(tab1.webView, container.getChildAt(0))
            assertNull(tab2.webView?.parent)

            val (prev, next) = manager.switchTab(tab2.tabId)!!
            manager.swapVisibleTab(prev, next, context)
            assertSame(tab2.webView, container.getChildAt(0))
            assertNull(tab1.webView?.parent)
            assertNotNull(tab1.webView) // Background tab stays alive offscreen.

            assertTrue(manager.detachContainer(container, context))
            assertEquals(0, container.childCount)
            assertNull(manager.attachedContainer)
        } finally {
            manager.resetAll()
        }
    }

    @Test
    fun sessionExposesMultiTabActionsAndSnapshotSummaries() {
        val session = AgentBrowserSession()
        session.initialize(context)
        val container = FrameLayout(context)
        try {
            val created = runOnWorker { session.createTab(context) }
            val createdJson = JSONObject(created.content)
            assertTrue(createdJson.getBoolean("ok"))
            assertEquals("tab_2", createdJson.getString("tab_id"))
            assertEquals(2, createdJson.getInt("tab_count"))
            assertEquals("tab_2", session.snapshots.value.activeTabId)
            assertEquals(2, session.snapshots.value.tabs.size)

            val switched = runOnWorker { session.switchTab("tab_1") }
            assertTrue(JSONObject(switched.content).getBoolean("ok"))
            assertEquals("tab_1", session.snapshots.value.activeTabId)

            // Foreground attach/detach toggles takeover state cleanly without losing tabs.
            session.attachTo(container, context)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(session.snapshots.value.isUserControlling)
            assertEquals(2, session.snapshots.value.tabs.size)

            session.detachFrom(container)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse(session.snapshots.value.isUserControlling)

            val closed = runOnWorker { session.closeTab("tab_2") }
            assertTrue(JSONObject(closed.content).getBoolean("ok"))
            assertEquals(1, session.snapshots.value.tabs.size)
        } finally {
            session.resetFromUser()
        }
    }

    private fun <T> runOnWorker(block: () -> T): T {
        val task = FutureTask(block)
        val worker = Thread(task).apply { start() }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
            while (!task.isDone && System.nanoTime() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(5L)
            }
            return task.get(1L, TimeUnit.SECONDS)
        } finally {
            worker.interrupt()
            worker.join(1_000L)
        }
    }
}
