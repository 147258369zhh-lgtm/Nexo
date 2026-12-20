package io.github.mangi.nexo.agent.browser

import android.app.Application
import android.os.Looper
import android.os.Message
import android.webkit.WebChromeClient
import android.webkit.WebView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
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
class BrowserPerTabConcurrencyAndNetworkTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun independentTabsUseDistinctLocksAndExecuteConcurrentlyWithoutBlockingEachOther() {
        val session = AgentBrowserSession()
        session.initialize(context)
        try {
            val tab2Res = runOnWorker { session.createTab(context) }
            assertTrue(JSONObject(tab2Res.content).getBoolean("ok"))

            val lock1 = session.lockForTab("tab_1")
            val lock2 = session.lockForTab("tab_2")
            val opLock = AgentBrowserSession::class.java.getDeclaredField("operationLock")
                .apply { isAccessible = true }.get(session) as ReentrantLock
            assertSame("tab_1 must alias operationLock for registry test compatibility", opLock, lock1)
            assertNotSame("tab_2 must have its own independent lock", lock1, lock2)

            // Hold tab_1's lock on main/test thread; tab_2 action must finish without waiting!
            val tab2Done = CountDownLatch(1)
            var tab2Result: BrowserToolResult? = null
            lock1.lock()
            try {
                val worker = Thread {
                    tab2Result = session.execute(
                        context,
                        JSONObject().put("action", "get_downloads").put("tab_id", "tab_2"),
                        "run-parallel",
                        "call-tab2",
                    )
                    tab2Done.countDown()
                }.apply { start() }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L)
                while (tab2Done.count > 0 && System.nanoTime() < deadline) {
                    shadowOf(Looper.getMainLooper()).idle()
                    Thread.sleep(5L)
                }
                assertTrue("tab_2 action must NOT block while tab_1 lock is held", tab2Done.await(1L, TimeUnit.SECONDS))
                worker.join(1_000L)
                val json = JSONObject(tab2Result!!.content)
                assertTrue(json.getBoolean("ok"))
                assertEquals("tab_2", json.getString("tab_id"))
            } finally {
                lock1.unlock()
            }
        } finally {
            session.resetFromUser()
        }
    }

    @Test
    fun agentOnCreateWindowOpensManagedTabAndRespectsMaxTabsCap() {
        val session = AgentBrowserSession()
        session.initialize(context)
        val view = WebView(context)
        AgentBrowserSession::class.java.getDeclaredField("webView").apply { isAccessible = true }.set(session, view)
        val chromeType = AgentBrowserSession::class.java.declaredClasses.single { it.simpleName == "BrowserChrome" }
        val chrome = chromeType.getDeclaredConstructor(AgentBrowserSession::class.java, WebView::class.java)
            .apply { isAccessible = true }.newInstance(session, view) as WebChromeClient
        try {
            val transport = view.WebViewTransport()
            val msg = Message.obtain(android.os.Handler(Looper.getMainLooper())).apply { obj = transport }
            assertTrue(chrome.onCreateWindow(view, false, false, msg))
            assertNotNull("Agent target=_blank must attach new WebView to transport", transport.webView)
            assertEquals(2, session.snapshots.value.tabs.size)
            assertEquals("tab_2", session.snapshots.value.activeTabId)

            // Fill remaining tabs up to MAX_TABS; next onCreateWindow must cleanly return false.
            repeat(AgentBrowserSession.MAX_TABS - 2) {
                val extraTransport = view.WebViewTransport()
                val extraMsg = Message.obtain(android.os.Handler(Looper.getMainLooper())).apply { obj = extraTransport }
                assertTrue(chrome.onCreateWindow(view, false, false, extraMsg))
            }
            assertEquals(AgentBrowserSession.MAX_TABS, session.snapshots.value.tabs.size)

            val overflowTransport = view.WebViewTransport()
            val overflowMsg = Message.obtain(android.os.Handler(Looper.getMainLooper())).apply { obj = overflowTransport }
            assertFalse(chrome.onCreateWindow(view, false, false, overflowMsg))
            assertEquals(AgentBrowserSession.MAX_TABS, session.snapshots.value.tabs.size)
        } finally {
            session.resetFromUser()
        }
    }

    @Test
    fun networkBodyCaptureRedactsSecretsFiltersByPatternAndPreservesDomTreeWithin24KbCap() {
        val collector = BrowserDevToolsCollector()
        collector.configureBodyCapture(enabled = true, urlPattern = "/api/v1/", maxBodyChars = 4096)
        assertTrue(collector.captureBodiesEnabled)
        assertEquals("/api/v1/", collector.captureUrlPattern)

        val sensitiveBody = """{"user":"alice","access_token":"tok_secret_999","password":"myPassword123","auth":"Bearer superSecretTokenXYZ","jwt":"eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3OCJ9.sigValueHere999","items":[1,2,3]}"""
        val jsPayload = JSONObject().put(
            "network",
            JSONArray()
                .put(
                    JSONObject()
                        .put("seq", 10)
                        .put("method", "GET")
                        .put("url", "https://shop.example/api/v1/orders")
                        .put("resourceType", "fetch")
                        .put("status", 200)
                        .put("ok", true)
                        .put("contentType", "application/json")
                        .put("responseBody", sensitiveBody)
                        .put("ts", 2000L),
                )
                .put(
                    JSONObject()
                        .put("seq", 11)
                        .put("method", "GET")
                        .put("url", "https://shop.example/static/logo.png")
                        .put("resourceType", "fetch")
                        .put("status", 200)
                        .put("ok", true)
                        .put("ts", 2001L),
                ),
        )
        assertEquals(2, collector.drainJsEvents(jsPayload))

        val filtered = collector.networkToJson(includeBodies = true, urlPattern = "/api/v1/orders")
        assertEquals(1, filtered.length())
        val body = filtered.getJSONObject(0).getString("response_body")
        assertTrue("Benign data must stay intact", body.contains("alice") && body.contains("[1,2,3]"))
        assertFalse("access_token must be redacted", body.contains("tok_secret_999"))
        assertFalse("password must be redacted", body.contains("myPassword123"))
        assertFalse("Bearer token must be redacted", body.contains("superSecretTokenXYZ"))
        assertFalse("JWT must be redacted", body.contains("sigValueHere999"))
        assertTrue(body.contains("[REDACTED]"))
        assertTrue(body.contains("[REDACTED_JWT]"))

        val found = collector.findMatchingResponse("/api/v1/orders", sinceId = 0L)
        assertNotNull(found)
        assertEquals(200, found!!.status)

        // Payload limiter default ceiling is 24 KB so real SPA inspect envelopes retain dom_tree.
        assertEquals(24 * 1024, BrowserPayloadLimiter.MAX_BYTES)
        val mediumTree = JSONObject()
            .put("root", JSONObject().put("tag", "body").put("text", "SPA Content".repeat(300)).put("children", JSONArray()))
            .put("node_count", 45)
        val mediumEnvelope = JSONObject()
            .put("ok", true)
            .put("action", "inspect")
            .put("dom_tree", mediumTree)
            .put("interactive_elements", JSONObject().put("count", 10).put("elements", JSONArray()))
        BrowserDevToolsCollector.trimInspectEnvelope(mediumEnvelope)
        assertNotNull("dom_tree.root should survive on 15KB SPA payloads", mediumEnvelope.getJSONObject("dom_tree").optJSONObject("root"))
    }

    @Test
    fun cancellationDuringNavigationPropagatesAndReleasesTabLock() {
        val session = AgentBrowserSession()
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val task = Thread {
            try {
                session.execute(
                    context,
                    JSONObject().put("action", "navigate").put("url", "https://example.org/"),
                    "cancelled-run",
                    "call",
                    checkCancellation = {
                        if (cancelled.get()) throw java.util.concurrent.CancellationException("run cancelled")
                    },
                )
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        task.start()
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
            while (!session.snapshots.value.isLoading && task.isAlive && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertTrue("navigation must reach loading state", session.snapshots.value.isLoading)
            cancelled.set(true)
            while (task.isAlive && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertFalse("navigation must stop promptly", task.isAlive)
            assertTrue(failure.get() is java.util.concurrent.CancellationException)
            assertTrue(session.lockForTab("tab_1").tryLock())
            session.lockForTab("tab_1").unlock()
        } finally {
            cancelled.set(true)
            task.interrupt()
            task.join(1_000L)
            session.resetFromUser()
        }
    }

    @Test
    fun visualStateWaitCompletesOnCallbackAndPropagatesCancellation() {
        val session = AgentBrowserSession()
        val tab = BrowserTabState("visual-test").apply { activeOperationEpoch = 1L }
        val requested = CountDownLatch(1)
        val callback = java.util.concurrent.atomic.AtomicReference<WebView.VisualStateCallback>()
        val view = object : WebView(context) {
            override fun postVisualStateCallback(requestId: Long, result: VisualStateCallback) {
                callback.set(result)
                requested.countDown()
            }
        }
        val method = AgentBrowserSession::class.java.getDeclaredMethod(
            "waitForVisualState", BrowserTabState::class.java, WebView::class.java,
        ).apply { isAccessible = true }
        val task = FutureTask { method.invoke(session, tab, view) }
        val worker = Thread(task).apply { start() }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L)
            while (requested.count > 0 && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
            assertTrue(requested.await(1L, TimeUnit.SECONDS))
            assertFalse(task.isDone)
            callback.get().onComplete(1L)
            task.get(1L, TimeUnit.SECONDS)

            tab.interrupted.set(true)
            val failure = try {
                method.invoke(session, tab, view)
                null
            } catch (error: java.lang.reflect.InvocationTargetException) {
                error.cause
            }
            assertEquals("CANCELLED", (failure as BrowserSessionFailure).code)
        } finally {
            worker.interrupt()
            worker.join(1_000L)
            view.destroy()
        }
    }

    @Test
    fun visualStateWaitHasBoundedFallbackForDetachedWebView() {
        val session = AgentBrowserSession()
        val tab = BrowserTabState("visual-offscreen").apply { activeOperationEpoch = 1L }
        val view = object : WebView(context) {
            override fun postVisualStateCallback(requestId: Long, result: VisualStateCallback) = Unit
        }
        val method = AgentBrowserSession::class.java.getDeclaredMethod(
            "waitForVisualState", BrowserTabState::class.java, WebView::class.java,
        ).apply { isAccessible = true }
        try {
            runOnWorker { method.invoke(session, tab, view) }
        } finally {
            view.destroy()
        }
    }

    private fun <T> runOnWorker(block: () -> T): T {
        val task = FutureTask(block)
        val worker = Thread(task).apply { start() }
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
            while (!task.isDone && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5L)
            }
            return task.get(1L, TimeUnit.SECONDS)
        } finally {
            worker.interrupt()
            worker.join(1_000L)
        }
    }
}
