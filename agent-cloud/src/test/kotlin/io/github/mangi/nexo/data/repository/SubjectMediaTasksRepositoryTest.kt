package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.repository.SubjectMediaTasksRepository.Entry.Status
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class SubjectMediaTasksRepositoryTest {
    private fun task(id: String, state: String, until: Long = 100, saved: Boolean = false) =
        JSONObject().put("task_id", id).put("task_status", state).put("kind", "video")
            .put("expires_at", until).put("files_saved", 1).put("all_outputs_saved", saved)

    @Test fun settledStatesOutliveExpiryAndPartialSuccessRemainsQueryable() {
        val tasks = listOf(
            task("saved", "SUCCEEDED", 50, true), task("failed", "FAILED", 50),
            task("cancelled", "CANCELED", 50), task("old", "PENDING", 50), task("partial", "SUCCEEDED"),
        )
        assertEquals(
            listOf(Status.READY, Status.SAVED, Status.FAILED, Status.CANCELED, Status.EXPIRED),
            SubjectMediaTasksRepository.project(tasks, 50).map { it.status },
        )
    }

    @Test fun queryableEntriesArePrioritizedBeforeCappingTheResult() {
        val tasks = List(9) { task(it.toString(), "FAILED") } + task("active", "RUNNING")
        assertEquals(
            listOf("active", "0", "1", "2", "3", "4", "5", "6"),
            SubjectMediaTasksRepository.project(tasks, 50).map { it.id },
        )
    }
}
