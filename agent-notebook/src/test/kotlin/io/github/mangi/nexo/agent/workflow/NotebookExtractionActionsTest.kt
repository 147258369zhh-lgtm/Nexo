package io.github.mangi.nexo.agent.workflow

import android.app.Application
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NotebookExtractionActionsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val item = NotebookExtractedMemory("id", "project", "topic", "body")

    @Test fun projectFallbackKeepsClassificationAndRejectsUnapprovedWrites() {
        val proposals = mutableListOf<NotebookExtractionActions.MemoryProposal>()
        var searches = 0
        val actions = NotebookExtractionActions(
            projectFor = { _, text ->
                assertEquals("topic\nbody", text)
                if (++searches == 1) null else "p1"
            },
            propose = { _, proposal -> proposals.add(proposal); false },
            automation = { error("unexpected automation") },
            refreshNextDeadline = { error("unexpected refresh") },
        )
        for (entry in listOf(item, item.copy(sourceNoteId = "n"), item.copy(layer = "core"))) {
            assertThrows(IllegalStateException::class.java) { runBlocking { actions.commitMemory(app, entry) } }
        }
        assertEquals(2, searches)
        assertEquals(3, proposals.size)
        assertEquals(AgentMemoryScope.GLOBAL, proposals[0].scope)
        assertEquals(MemoryDomain.PROJECT.wire, proposals[0].explicitDomain)
        assertEquals(MemoryTier.L2_SPECIALIZED.wire, proposals[0].explicitTier)
        assertEquals("notebook:hub", proposals[0].source)
        assertEquals(AgentMemoryScope.project("p1"), proposals[1].scope)
        assertEquals("notebook:n", proposals[1].source)
        assertEquals("", proposals[2].explicitTier)
        assertEquals("", proposals[2].explicitDomain)
    }

    @Test fun cancellationBeforeReminderCreationNeverRefreshesTheDeadline() {
        val actions = NotebookExtractionActions(
            projectFor = { _, _ -> error("unexpected lookup") },
            propose = { _, _ -> error("unexpected proposal") },
            automation = { throw CancellationException("cancelled") },
            refreshNextDeadline = { error("unexpected refresh") },
        )
        assertThrows(CancellationException::class.java) {
            runBlocking { actions.commitReminder(app, NotebookExtractedReminder("id", "body", 42L)) }
        }
    }
}
