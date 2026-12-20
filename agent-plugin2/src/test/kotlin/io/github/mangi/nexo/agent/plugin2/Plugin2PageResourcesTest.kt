package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import android.net.Uri
import android.webkit.WebResourceRequest
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2PageResourcesTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = RuntimeEnvironment.getApplication()
    private val policy = Plugin2PageBridgePolicy("dev.fixture", Plugin2PageBridgePolicy.originForApp("dev.fixture"))

    private fun request(path: String, main: Boolean = true, verb: String = "GET") = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(policy.pageUrl(path))
        override fun isForMainFrame() = main
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = verb
        override fun getRequestHeaders() = mutableMapOf<String, String>()
    }

    private fun record(root: File): Plugin2Record {
        val manifest = Plugin2ManifestParser.parse(
            """{"manifestVersion":1,"id":"dev.fixture","name":"Fixture","version":"1.0.0",
              "appType":"mini_app","contributes":{},"miniApp":{"entry":"index.html","spaFallback":true}}""",
        )
        return Plugin2Record(
            id = manifest.id, version = manifest.version, enabled = true, approved = true,
            sourceKind = "dev", sourcePath = root.path, installDir = root.path,
            installedAt = 0, updatedAt = 0, manifest = manifest,
        )
    }

    @Test fun inspectionUsesTheDraftDirectoryAndRejectsFallbackOutsideItsRoot() {
        val draft = temp.newFolder("draft").canonicalFile
        val installed = temp.newFolder("installed").canonicalFile
        File(draft, "index.html").writeText("draft")
        File(installed, "index.html").writeText("installed")
        val target = Plugin2InspectTarget(
            "dev.fixture", draft, "index.html", true, "index.html", "draft_readonly", record(installed), false,
        )
        val permissions = MiniAppPermissionStore(context)
        val response = interceptPluginPageRequest(context, target, permissions, policy, request("route"), "")
        assertEquals(200, response.statusCode)
        assertEquals("draft", response.data.bufferedReader().use { it.readText() })
        val denied = interceptPluginPageRequest(
            context, target.copy(fallbackEntry = "../installed/index.html"), permissions, policy, request("route"), "",
        )
        assertEquals(403, denied.statusCode)
        assertEquals("RESOURCE_NOT_ALLOWED", denied.responseHeaders[Plugin2PageAssetServer.ERROR_CODE_HEADER])
    }

    @Test fun onlyExtensionlessMainFrameGetCanUseTheInstalledFallback() {
        val root = temp.newFolder("live")
        File(root, "index.html").writeText("live")
        val current = record(root)
        val permissions = MiniAppPermissionStore(context)
        fun intercept(request: WebResourceRequest?) =
            interceptPluginPageRequest(context, current, permissions, policy, request, "") { _, _ -> error("external") }
        assertEquals(403, intercept(null).statusCode)
        assertEquals(403, intercept(request("route", verb = "POST")).statusCode)
        assertEquals(404, intercept(request("route", main = false)).statusCode)
        assertEquals(404, intercept(request("missing.js")).statusCode)
        val response = intercept(request("route"))
        assertEquals("live", response.data.bufferedReader().use { it.readText() })
        assertNotNull(response.responseHeaders["Content-Security-Policy"])
    }

    @Test fun controlPathValidationAndInventoryShapeStayDistinctFromToolListing() {
        val current = record(temp.newFolder("record"))
        val directory = Plugin2Directory(
            runtime = { error("unexpected runtime") },
            navigate = { error("unexpected navigation") },
            failure = { code, _ -> IllegalArgumentException(code) },
        )
        assertEquals("index.html", directory.resolveEntryPage(current, ""))
        assertEquals("sub/home", directory.resolveEntryPage(current, " /sub/home "))
        val failure = runCatching { directory.resolveEntryPage(current, "../outside") }.exceptionOrNull()
        assertEquals("INVALID_ARGUMENT", failure?.message)
        val tool = plugin2RecordSummary(current, false, includePrimaryPage = false)
        val control = plugin2RecordSummary(current, false, includePrimaryPage = true)
        assertFalse(tool.has("primary_page"))
        assertEquals("index.html", control.getString("primary_page"))
        control.remove("primary_page")
        assertEquals(tool.toString(), control.toString())
    }
}
