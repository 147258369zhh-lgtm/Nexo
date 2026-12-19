package io.github.mangi.nexo.agent.artifact

import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactFilter
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactInspectionMethod
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NexoArtifactBusTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun bridgesAllSixRuntimeEndpointsWithZeroCopyRoutesAndStructuredInspectionFirst() = runBlocking {
        val workspace = temporary.newFolder("workspace")
        val attachmentFile = File(workspace, "inputs/notes.md").apply { parentFile!!.mkdirs(); writeText("# hello") }
        val reportHtml = File(workspace, "out/report.html").apply { parentFile!!.mkdirs(); writeText("<h1>ok</h1>") }
        val downloadedCsv = File(workspace, "downloads/export.csv").apply { parentFile!!.mkdirs(); writeText("a,b\n1,2\n") }

        val bus = NexoArtifactBus(userWorkspaceProvider = { workspace.absolutePath })
        val initialRev = bus.observeChanges().first()

        // 1. ANDROID_ATTACHMENT -> /nexo-inputs/... zero-copy
        val attachment = ArtifactBusEndpointBridges.registerAndroidAttachment(
            bus = bus,
            hostPath = attachmentFile.absolutePath,
            displayName = "notes.md",
            runId = "run-1",
            userWorkspaceRoot = workspace.absolutePath,
        )
        assertEquals(ArtifactInspectionMethod.STRUCTURED_TEXT, attachment.preferredInspection)
        val attToLinux = bus.resolveForTarget(attachment.id, ArtifactHandleKind.WORKSPACE_FILE)
        requireNotNull(attToLinux)
        assertTrue(attToLinux.zeroCopy)
        assertEquals("/nexo-inputs/inputs/notes.md", attToLinux.targetUriOrPath)

        // 2. WORKSPACE_FILE <-> BROWSER_TAB preview_file
        val wsFile = ArtifactBusEndpointBridges.registerWorkspaceFile(
            bus = bus,
            hostPath = reportHtml.absolutePath,
            label = "report.html",
            runId = "run-1",
            workspaceRoot = workspace.absolutePath,
        )
        assertEquals("/workspace/out/report.html", wsFile.guestPath)
        val wsToBrowser = bus.resolveForTarget(wsFile.id, ArtifactHandleKind.BROWSER_TAB)
        requireNotNull(wsToBrowser)
        assertTrue(wsToBrowser.zeroCopy)
        assertTrue(wsToBrowser.actionHint.contains("preview_file"))

        // 3. LOCAL_PORT extracted from daemon logs -> BROWSER_TAB navigate
        val ports = ArtifactBusEndpointBridges.detectAndRegisterLocalPorts(
            bus = bus,
            text = "Serving HTTP on 0.0.0.0 port 8080 (http://0.0.0.0:8080/)\nVite ready at http://localhost:5173/app",
            taskId = "dm_123",
            runId = "run-1",
        )
        assertEquals(2, ports.size)
        val port8080 = ports.first { it.metadata["port"] == "8080" }
        assertEquals(ArtifactInspectionMethod.HTTP_PROBE, port8080.preferredInspection)
        val portToBrowser = bus.resolveForTarget(port8080.id, ArtifactHandleKind.BROWSER_TAB)
        requireNotNull(portToBrowser)
        assertTrue(portToBrowser.zeroCopy)
        assertTrue(portToBrowser.targetUriOrPath.startsWith("http://127.0.0.1:8080"))
        assertTrue(portToBrowser.actionHint.contains("navigate"))

        // 4. BROWSER_TAB + browser download -> WORKSPACE_FILE
        val tab = ArtifactBusEndpointBridges.registerBrowserTab(
            bus = bus,
            sessionKey = "conv-1",
            tabId = "tab_2",
            url = "http://127.0.0.1:8080/",
            title = "Local App",
            runId = "run-1",
        )
        assertEquals(ArtifactInspectionMethod.DOM_AND_CONSOLE, tab.preferredInspection)
        val download = ArtifactBusEndpointBridges.registerBrowserDownload(
            bus = bus,
            hostPath = downloadedCsv.absolutePath,
            fileName = "export.csv",
            sourceUrl = "http://127.0.0.1:8080/export.csv",
            runId = "run-1",
            workspaceRoot = workspace.absolutePath,
        )
        assertEquals("/workspace/downloads/export.csv", download.guestPath)

        // 5. PLUGIN_PAGE -> plugin(action=inspect)
        val pluginPage = ArtifactBusEndpointBridges.registerPluginPage(
            bus = bus,
            pluginId = "weather-miniapp",
            pageRoute = "/index.html",
            title = "Weather",
            runId = "run-1",
        )
        assertEquals(ArtifactInspectionMethod.PLUGIN_INSPECTOR, pluginPage.preferredInspection)
        val pluginRoute = bus.resolveForTarget(pluginPage.id, ArtifactHandleKind.PLUGIN_PAGE)
        requireNotNull(pluginRoute)
        assertTrue(pluginRoute.actionHint.contains("plugin(action=inspect"))

        // 6. VIRTUAL_DISPLAY -> observe_screen
        val vdHandle = projectActiveVirtualDisplay(
            bus = bus,
            snapshot = VirtualDisplaySnapshot(active = true, displayId = 7, appName = "Notes", packageName = "com.example.notes"),
        )
        requireNotNull(vdHandle)
        assertEquals(ArtifactInspectionMethod.ACCESSIBILITY_TREE, vdHandle.preferredInspection)
        val vdRoute = bus.resolveForTarget(vdHandle.id, ArtifactHandleKind.VIRTUAL_DISPLAY)
        requireNotNull(vdRoute)
        assertEquals("observe_screen", vdRoute.actionHint)

        // All 6 endpoints prefer structured inspection over screenshots.
        val all = bus.list(ArtifactFilter(limit = 20))
        assertTrue(all.size >= 7)
        assertTrue(all.all { it.preferredInspection.isStructuredFirst })
        assertTrue(bus.observeChanges().first() > initialRev)
    }

    @Test
    fun evictsOldestEntriesBeyondLruCapacity() {
        val bus = NexoArtifactBus(maxEntries = 3)
        val ids = (1..4).map { idx ->
            ArtifactBusEndpointBridges.registerPluginPage(bus, "p$idx", "/$idx", "P$idx").id
        }
        assertNull(bus.get(ids[0]))
        assertNotNull(bus.get(ids[1]))
        assertNotNull(bus.get(ids[2]))
        assertNotNull(bus.get(ids[3]))
    }

    @Test
    fun persistsHandlesAtomicallyReloadsOnStartupAndPrunesMissingFiles() {
        val workspace = temporary.newFolder("persist-ws")
        val keepFile = File(workspace, "keep.txt").apply { writeText("keep") }
        val vanishFile = File(workspace, "vanish.txt").apply { writeText("vanish") }
        val storeFile = File(temporary.root, NexoArtifactBus.PERSISTENCE_FILE_NAME)

        val firstBus = NexoArtifactBus(
            userWorkspaceProvider = { workspace.absolutePath },
            persistenceFileProvider = { storeFile },
            persistDebounceMs = 50L,
        )
        val keepHandle = ArtifactBusEndpointBridges.registerWorkspaceFile(
            bus = firstBus,
            hostPath = keepFile.absolutePath,
            label = "keep.txt",
            runId = "run-persist",
            metadata = mapOf("artifactId" to "artifact-keep-1"),
            workspaceRoot = workspace.absolutePath,
        )
        val vanishHandle = ArtifactBusEndpointBridges.registerAndroidAttachment(
            bus = firstBus,
            hostPath = vanishFile.absolutePath,
            displayName = "vanish.txt",
            runId = "run-persist",
            userWorkspaceRoot = workspace.absolutePath,
        )
        val pluginHandle = ArtifactBusEndpointBridges.registerPluginPage(
            bus = firstBus,
            pluginId = "demo-plugin",
            pageRoute = "/home",
            title = "Home",
            runId = "run-persist",
        )
        firstBus.flushPersistence()
        assertTrue(storeFile.isFile)

        // Delete vanishFile before restarting the bus.
        assertTrue(vanishFile.delete())

        val reloadedBus = NexoArtifactBus(
            userWorkspaceProvider = { workspace.absolutePath },
            persistenceFileProvider = { storeFile },
            persistDebounceMs = 0L,
        )
        assertNotNull(reloadedBus.get(keepHandle.id))
        assertNotNull(reloadedBus.get(pluginHandle.id))
        assertNull("Deleted host file handle must be pruned on startup reload", reloadedBus.get(vanishHandle.id))

        // Legacy artifactId lookup resolves via bus metadata cleanly.
        val resolvedLegacy = ArtifactBusEndpointBridges.resolveHandleByIdOrLegacyArtifactId(
            bus = reloadedBus,
            rawId = "artifact-keep-1",
        )
        assertEquals(keepHandle.id, resolvedLegacy?.id)

        // Live attachment helper registers paths and ignores content:// URIs.
        val registered = ArtifactBusEndpointBridges.registerRunAttachments(
            attachedPaths = listOf(keepFile.absolutePath, "content://provider/doc/1"),
            runId = "run-2",
            bus = reloadedBus,
            userWorkspaceRoot = workspace.absolutePath,
        )
        assertEquals(1, registered.size)
        assertEquals(ArtifactHandleKind.ANDROID_ATTACHMENT, registered.single().kind)
    }
}
