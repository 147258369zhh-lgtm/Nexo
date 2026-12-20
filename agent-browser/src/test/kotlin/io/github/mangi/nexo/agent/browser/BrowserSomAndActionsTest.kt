package io.github.mangi.nexo.agent.browser

import android.app.Application
import android.os.Looper
import android.util.Base64
import android.webkit.WebChromeClient
import android.webkit.WebView
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BrowserSomAndActionsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun somRefAndTargetParsingAcceptsRefsSelectorsAndCoordsAndRejectsMalformedRefs() {
        assertEquals("e12", BrowserDomInspectScripts.parseRef(JSONObject().put("ref", " [E12] ")))
        assertEquals("e1", BrowserDomInspectScripts.parseTarget(JSONObject().put("ref", "e1")).ref)
        assertNull(BrowserDomInspectScripts.parseRef(JSONObject()))

        listOf("e0", "x12", "e-1", "button").forEach { bad ->
            val failure = assertThrows(BrowserSessionFailure::class.java) {
                BrowserDomInspectScripts.parseRef(JSONObject().put("ref", bad))
            }
            assertEquals("INVALID_ARGUMENT", failure.code)
        }

        val optionalEmpty = BrowserDomInspectScripts.parseTarget(JSONObject(), required = false)
        assertNull(optionalEmpty.ref)
        assertNull(optionalEmpty.selector)
        assertNull(optionalEmpty.x)
    }

    @Test
    fun somOverlayShadowDomAndIframeScriptsGenerateCleanlyWithoutForbiddenTextApis() {
        val readableWrapped = BrowserDomScripts.wrap(BrowserDomScripts.readable(0, 8_000))
        assertTrue(readableWrapped.contains("shadowRoot"))
        assertTrue(readableWrapped.contains("pierceQuerySelectorAll"))
        assertTrue(readableWrapped.contains("window.__nexoRefs"))
        assertTrue(readableWrapped.contains("activeDoc()"))
        assertFalse("wrap+readable must never reference innerText", readableWrapped.contains("innerText"))
        assertFalse("wrap+readable must never reference textContent", readableWrapped.contains("textContent"))

        val showOverlay = BrowserDomScripts.wrap(BrowserSomScripts.showSomOverlays())
        assertTrue(showOverlay.contains("__nexo_som_overlay"))
        assertTrue(showOverlay.contains("createTextNode('[' + refKey + ']')"))
        assertFalse(showOverlay.contains("textContent"))

        val hideOverlay = BrowserDomScripts.wrap(BrowserSomScripts.hideSomOverlays())
        assertTrue(hideOverlay.contains("__nexo_som_overlay"))

        val listFrames = BrowserDomScripts.wrap(BrowserSomScripts.listFrames())
        assertTrue(listFrames.contains("iframe,frame"))
        assertTrue(listFrames.contains("same_origin"))

        val switchTop = BrowserDomScripts.wrap(BrowserSomScripts.switchFrame("top"))
        assertTrue(switchTop.contains("window.__nexoActiveFrameElement = null"))
        val switchIdx = BrowserDomScripts.wrap(BrowserSomScripts.switchFrame("0"))
        assertTrue(switchIdx.contains("FRAME_CROSS_ORIGIN"))

        val domTreeScript = BrowserDomScripts.wrap(BrowserDomInspectScripts.domTree("#app", 6, 150, offset = 10))
        assertTrue(domTreeScript.contains("el.shadowRoot"))
        assertTrue(domTreeScript.contains("skipOffset = 10"))
        assertTrue(domTreeScript.contains("shadowHost:"))

        val interactiveScript = BrowserDomScripts.wrap(BrowserDomInspectScripts.interactiveElements(limit = 35, offset = 15))
        assertTrue(interactiveScript.contains("var offset = 15"))
        assertTrue(interactiveScript.contains("assignSomRef(el)"))
        assertTrue(interactiveScript.contains("in_shadow_dom"))
        assertTrue(interactiveScript.contains("has_more"))
    }

    @Test
    fun coreInteractionAndSmartWaitScriptsIncludeAllExpectedPrimitives() {
        val selectScript = BrowserDomScripts.wrap(
            BrowserInteractionScripts.selectOption("e4", null, null, null, "cn", null, null, null),
        )
        assertTrue(selectScript.contains("resolveTarget(\"e4\""))
        assertTrue(selectScript.contains("TARGET_NOT_SELECTABLE"))
        assertTrue(selectScript.contains("OPTION_NOT_FOUND"))

        val hoverScript = BrowserDomScripts.wrap(BrowserInteractionScripts.hover("e2", null, null, null))
        assertTrue(hoverScript.contains("pointerover"))
        assertTrue(hoverScript.contains("mouseover"))

        val keyScript = BrowserDomScripts.wrap(
            BrowserInteractionScripts.pressKey("Enter", "e3", null, null, null, ctrl = true, meta = false, shift = true, alt = false),
        )
        assertTrue(keyScript.contains("ctrlKey: true"))
        assertTrue(keyScript.contains("shiftKey: true"))
        assertTrue(keyScript.contains("KeyboardEvent('keydown'"))

        val dragScript = BrowserDomScripts.wrap(
            BrowserInteractionScripts.dragAndDrop("e1", null, null, null, "e9", null, null, null),
        )
        assertTrue(dragScript.contains("dragstart"))
        assertTrue(dragScript.contains("drop"))
        assertTrue(dragScript.contains("dragend"))

        val horizScroll = BrowserDomScripts.wrap(BrowserDomScripts.scroll(null, "right", 400, ref = "e5"))
        assertTrue(horizScroll.contains("var horizontal = true;"))
        assertTrue(horizScroll.contains("var delta = 400;"))

        val appendType = BrowserDomScripts.wrap(
            BrowserDomScripts.type(null, null, null, "extra", false, ref = "e6", clear = false),
        )
        assertTrue(appendType.contains("var shouldClear = false;"))
        assertTrue(appendType.contains("execCommand('insertText'"))

        val evalScript = BrowserDomScripts.wrap(BrowserInteractionScripts.evalJs("document.title"))
        assertTrue(evalScript.contains("result_type"))
        assertTrue(evalScript.contains("[Circular]"))

        val hiddenState = BrowserDomScripts.wrap(BrowserDomScripts.selectorState(".spinner", "hidden"))
        assertTrue(hiddenState.contains("var wantState = \"hidden\";"))
        assertTrue(hiddenState.contains("attached:"))

        val waitText = BrowserDomScripts.wrap(BrowserInteractionScripts.waitTextState("Order Confirmed", caseSensitive = false))
        assertTrue(waitText.contains("order confirmed"))

        val waitIdle = BrowserDomScripts.wrap(BrowserInteractionScripts.waitNetworkIdleState(600L))
        assertTrue(waitIdle.contains("inFlight <= 0"))
        assertTrue(waitIdle.contains("quietMs >= 600"))
    }

    @Test
    fun urlValidatorEnforcesHttpHttpsAndRejectsDangerousSchemesInSessionNavigateAndTabNew() {
        assertTrue(BrowserUrlValidator.validateNavigationUrl("https://example.com/path?q=1").isSuccess)
        assertTrue(BrowserUrlValidator.validateNavigationUrl("http://127.0.0.1:8080/app").isSuccess)
        assertTrue(BrowserUrlValidator.validateNavigationUrl("https://workspace.preview.nexo.local/tok123/index.html").isSuccess)

        val rejected = listOf(
            "javascript:alert(1)",
            "file:///etc/passwd",
            "content://io.github.zhh_lgtm.nexo.files/secret.txt",
            "data:text/html,<script>alert(1)</script>",
            "intent://pay#Intent;end",
            "blob:https://example.com/1234",
            "about:blank",
        )
        rejected.forEach { badUrl ->
            val err = BrowserUrlValidator.validateNavigationUrl(badUrl).exceptionOrNull() as? BrowserSessionFailure
            assertNotNull("Expected rejection for $badUrl", err)
            assertEquals(badUrl, "UNSUPPORTED_URL_SCHEME", err!!.code)
        }

        val forbidden = BrowserUrlValidator.validateNavigationUrl("https://auth.plugin.nexo.local/login").exceptionOrNull() as? BrowserSessionFailure
        assertEquals("FORBIDDEN_HOST", forbidden?.code)

        // End-to-end check on AgentBrowserSession.execute for navigate & tab_new.
        val session = AgentBrowserSession()
        session.initialize(context)
        try {
            val navRes = runOnWorker {
                session.execute(context, JSONObject().put("action", "navigate").put("url", "javascript:alert(1)"), "run-sec", "call-1")
            }
            val navJson = JSONObject(navRes.content)
            assertFalse(navJson.getBoolean("ok"))
            assertEquals("UNSUPPORTED_URL_SCHEME", navJson.getString("code"))

            val tabRes = runOnWorker {
                session.execute(context, JSONObject().put("action", "tab_new").put("url", "file:///data/data/secret"), "run-sec", "call-2")
            }
            val tabJson = JSONObject(tabRes.content)
            assertFalse(tabJson.getBoolean("ok"))
            assertEquals("UNSUPPORTED_URL_SCHEME", tabJson.getString("code"))
            assertEquals(1, session.snapshots.value.tabs.size)
        } finally {
            session.resetFromUser()
        }
    }

    @Test
    fun dialogManagerQueuesHandlesPromptAutoDismissesAndIntegratesWithSession() {
        val acceptedPrompt = AtomicReference<String?>(null)
        val dismissedSecond = AtomicBoolean(false)
        val scheduledActions = mutableListOf<() -> Unit>()
        val manager = BrowserDialogManager(autoDismissMs = 15_000L)

        val d1 = manager.enqueue(
            type = "prompt",
            url = "https://example.com/form",
            message = "Enter code",
            defaultPrompt = "default",
            onAccept = { acceptedPrompt.set(it) },
            onDismiss = {},
            scheduleAutoDismiss = { _, action -> scheduledActions += action; {} },
        )
        val d2 = manager.enqueue(
            type = "confirm",
            url = "https://example.com/form",
            message = "Delete draft?",
            onAccept = {},
            onDismiss = { dismissedSecond.set(true) },
            scheduleAutoDismiss = { _, action -> scheduledActions += action; {} },
        )
        assertEquals(2, manager.pendingList().size)

        val handled1 = manager.handle(accept = true, promptText = "42", dialogId = d1.dialogId)
        assertEquals(d1.dialogId, handled1?.dialogId)
        assertEquals("42", acceptedPrompt.get())
        assertEquals(1, manager.pendingList().size)

        // Trigger auto-dismiss timeout callback for second dialog.
        scheduledActions[1].invoke()
        assertTrue(dismissedSecond.get())
        assertFalse(manager.hasPending())

        // Verify BrowserChrome JS dialog override queues in agent mode without hanging.
        val session = AgentBrowserSession()
        session.initialize(context)
        val view = WebView(context)
        AgentBrowserSession::class.java.getDeclaredField("webView").apply { isAccessible = true }.set(session, view)
        val chromeType = AgentBrowserSession::class.java.declaredClasses.single { it.simpleName == "BrowserChrome" }
        val chrome = chromeType.getDeclaredConstructor(AgentBrowserSession::class.java, WebView::class.java)
            .apply { isAccessible = true }.newInstance(session, view) as WebChromeClient
        try {
            assertTrue(chrome.onJsAlert(view, "https://example.com", "Hello Alert", null))
            assertTrue(chrome.onJsPrompt(view, "https://example.com", "Name?", "alice", null))
            val handled = runOnWorker {
                session.execute(context, JSONObject().put("action", "handle_dialog").put("accept", true), "run-dlg", "call-dlg")
            }
            val json = JSONObject(handled.content)
            assertTrue(json.getBoolean("ok"))
            assertTrue(json.getBoolean("handled"))
            assertEquals("Hello Alert", json.getJSONObject("dialog").getString("message"))
            assertEquals(1, json.getJSONArray("remaining_dialogs").length())

            val handled2 = runOnWorker {
                session.execute(
                    context,
                    JSONObject().put("action", "handle_dialog").put("accept", true).put("prompt_text", "bob"),
                    "run-dlg",
                    "call-dlg2",
                )
            }
            val json2 = JSONObject(handled2.content)
            assertTrue(json2.getBoolean("ok"))
            assertEquals("prompt", json2.getJSONObject("dialog").getString("type"))
            assertEquals(0, json2.getJSONArray("remaining_dialogs").length())
        } finally {
            session.resetFromUser()
        }
    }

    @Test
    fun blobAndDataDownloadsSaveToWorkspaceAndTriggerArtifactCallback() {
        val downloadsDir = tempFolder.newFolder("downloads")
        val bridge = BrowserFileTransferBridge()
        bridge.setDownloadRootDir(downloadsDir)
        val completed = mutableListOf<BrowserDownloadRecord>()
        bridge.setOnDownloadCompletedListener { completed += it }

        // 1. data: URL download (base64 CSV).
        val csvBytes = "name,score\nnexo,99\n".toByteArray(Charsets.UTF_8)
        val b64 = Base64.encodeToString(csvBytes, Base64.NO_WRAP)
        val dataRec = bridge.captureDataUrlDownloadSync("data:text/csv;base64,$b64", suggestedFileName = "scores.csv")
        assertEquals("completed", dataRec.status)
        assertEquals("scores.csv", dataRec.fileName)
        assertEquals("name,score\nnexo,99\n", File(dataRec.filePath).readText())

        // 2. blob: bridge enforces one-shot nonce reqId.
        val blobBridge = BrowserBlobDownloadBridge(bridge) { downloadsDir }
        blobBridge.deliverChunk("forged-id", b64, true)
        assertEquals("Forged reqId must be ignored", 1, completed.size)

        val validReq = blobBridge.mintRequest("export.json", "application/json", "blob:https://example.com/uuid-1")
        val jsonB64 = Base64.encodeToString("""{"ok":true}""".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        blobBridge.deliverChunk(validReq, jsonB64, true)
        assertEquals(2, completed.size)
        assertEquals("export.json", completed.last().fileName)
        assertEquals("""{"ok":true}""", File(completed.last().filePath).readText())

        // Replay of same reqId is ignored.
        blobBridge.deliverChunk(validReq, jsonB64, true)
        assertEquals(2, completed.size)

        // 3. UA stealth stripping removes "; wv)" cleanly.
        val rawAndroidWebViewUa =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9 Build/AP3A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/134.0.0.0 Mobile Safari/537.36"
        val stealthUa = BrowserTabManager.stripWebViewUaToken(rawAndroidWebViewUa)
        assertFalse(stealthUa.contains("; wv)"))
        assertFalse(stealthUa.contains("Version/4.0"))
        assertTrue(stealthUa.contains("Chrome/134.0.0.0"))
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
