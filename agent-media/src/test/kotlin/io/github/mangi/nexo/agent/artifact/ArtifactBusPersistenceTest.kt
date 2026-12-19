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
