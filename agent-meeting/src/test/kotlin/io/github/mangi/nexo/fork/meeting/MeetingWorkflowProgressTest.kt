package io.github.mangi.nexo.fork.meeting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingWorkflowProgressTest {
    private val room = MeetingRoomEntity(
        "r", "Review", "host", MeetingRoomStatus.WAITING_FOR_USER, 1L, 2L,
        workflowSnapshotJson = MeetingWorkflowCatalog.all.first { it.id == "M01" }.encode(),
    )

    private fun event(id: Long, type: String, roomId: String = room.id) =
        MeetingEventEntity(id, roomId, type = type, payloadJson = "{", createdAt = id)

    private fun state(vararg events: MeetingEventEntity) =
        MeetingRoomSnapshot(room, emptyList(), emptyList(), emptyList(), events.toList()).toUiState()

    @Test fun latestRunUsesEventOrderAndFallsBackToTypeForMalformedPayloads() {
        val progress = requireNotNull(state(
            event(7, "workflow_checkpoint:new:discussion:1:blocked_dependency"),
            event(6, "workflow_checkpoint:new:ideas:1:skipped_not_needed"),
            event(5, "workflow_checkpoint:old:run:1:completed"),
            event(8, "workflow_round_reset", "elsewhere"),
        ).workflowProgress())
        assertEquals("discussion", progress.activeStage.id)
        assertEquals(setOf("ideas"), progress.completedStageIds)
        assertEquals(setOf("ideas"), progress.skippedStageIds)
        assertEquals(setOf("discussion"), progress.failedStageIds)
        assertTrue(progress.hasFailure)
        assertFalse(progress.workflowCompleted)
    }

    @Test fun resetsExcludeEarlierCheckpointsEvenWhenRunIdIsReused() {
        for (barrier in listOf("workflow_round_reset", "workflow_template_changed")) {
            val progress = requireNotNull(state(
                event(1, "workflow_checkpoint:current:ideas:1:failed"),
                event(2, barrier),
                event(3, "workflow_checkpoint:current:run:1:partial"),
            ).workflowProgress())
            assertFalse(progress.hasFailure)
            assertFalse(progress.allCompleted)
            assertTrue(progress.workflowCompleted)
        }
    }

    @Test fun invalidTemplateFallsBackToOrdinaryDiscussion() {
        assertNull(state().copy(room = room.copy(workflowSnapshotJson = "{")).workflowProgress())
    }
}
