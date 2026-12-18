package io.github.zhh_lgtm.nexo.run.workflow

import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkflowStateFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun state(scope: String, version: Int = 1) = JSONObject()
        .put("version", version)
        .put("scope_id", scope)
        .put("mode", "PLAN")

    @Test fun abortedCommitRetainsLastStateAndRemovesOnlyItsTemporaryFile() {
        val store = WorkflowStateFiles(temporary.root)
        store.write("chat", state("chat"))
        store.write("next", state("next"))
        assertThrows(IOException::class.java) {
            store.write("chat", state("chat").put("mode", "GOAL")) { throw IOException("cancelled") }
        }
        val restarted = WorkflowStateFiles(temporary.root)
        assertEquals("PLAN", restarted.readForExecution("chat").getString("mode"))
        assertEquals("next", restarted.readForExecution("next").getString("scope_id"))
        assertEquals(2, temporary.root.resolve("workflow-state").listFiles()!!.size)
    }

    @Test fun executionRefusesUnknownVersionMismatchedScopeAndMalformedGoal() {
        val store = WorkflowStateFiles(temporary.root)
        for (bad in listOf(state("chat", 2), state("other"), state("chat").put("goal", "bad"))) {
            store.write("chat", bad)
            assertThrows(IllegalStateException::class.java) { store.readForExecution("chat") }
        }
    }

    @Test fun unreadableJsonIsEmptyOnlyForDisplay() {
        val store = WorkflowStateFiles(temporary.root)
        store.write("chat", state("chat"))
        val path = temporary.root.resolve("workflow-state").listFiles()!!.single()
        path.writeText("{")
        assertEquals(0, store.readForDisplay("chat").length())
        assertThrows(org.json.JSONException::class.java) { store.readForExecution("chat") }
        store.deleteScope("chat")
        assertTrue(!path.exists())
        assertEquals(0, store.readForExecution("chat").length())
    }
}
