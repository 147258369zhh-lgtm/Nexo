package io.github.mangi.nexo.agent.artifact

import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandle
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtifactBusPersistenceTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun firstStorageAttachmentPersistsHandlesRegisteredDuringStartup() {
        val bus = NexoArtifactBus(persistDebounceMs = 0)
        val kind = ArtifactHandleKind.PLUGIN_PAGE
        val page = bus.register(ArtifactHandle(
            id = NexoArtifactBus.buildHandleId(kind, "startup"),
            kind = kind,
            label = "startup",
            uriOrPath = "/home",
        ))
        bus.attachStorage(temp.root)
        val restored = NexoArtifactBus().apply { attachStorage(temp.root) }
        assertEquals(page, restored.get(page.id))
    }

    @Test fun attachedWorkspaceUsesTheLegacyRootAndPersistsMappedHandles() {
        val legacy = File(temp.root, "terminal/workspace").apply { mkdirs() }
        val source = File(legacy, "demo.txt").apply { writeText("demo") }
        val bus = NexoArtifactBus()
        bus.attachStorage(temp.root)
        val handle = ArtifactBusEndpointBridges.registerWorkspaceFile(bus, source.absolutePath)
        assertEquals("/workspace/demo.txt", handle.guestPath)
        bus.flushPersistence()
        val restored = NexoArtifactBus().apply { attachStorage(temp.root) }
        assertEquals(handle, restored.get(handle.id))
    }

    @Test
    fun switchingBackingFileDoesNotCopyHandlesBetweenStores() {
        val first = File(temp.root, "first.json")
        val next = File(temp.root, "next.json")
        val bus = NexoArtifactBus(persistenceFileProvider = { first }, persistDebounceMs = 30_000)
        val kind = ArtifactHandleKind.PLUGIN_PAGE
        val page = bus.register(ArtifactHandle(
            id = NexoArtifactBus.buildHandleId(kind, "a"),
            kind = kind,
            label = "first",
            uriOrPath = "/home",
        ))
        bus.attachPersistenceFile(next)
        assertNull(bus.get(page.id))
        bus.flushPersistence()
        assertNull(NexoArtifactBus(persistenceFileProvider = { next }).get(page.id))
        assertEquals(page, NexoArtifactBus(persistenceFileProvider = { first }).get(page.id))
    }
}
