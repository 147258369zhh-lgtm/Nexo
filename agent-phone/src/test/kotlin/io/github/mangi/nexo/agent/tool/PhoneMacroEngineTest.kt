package io.github.mangi.nexo.agent.tool

import android.graphics.Rect
import io.github.mangi.nexo.agent.device.RootShellDeviceController.ElementObservation
import io.github.mangi.nexo.agent.device.RootShellDeviceController.ElementSource
import io.github.mangi.nexo.agent.device.RootShellDeviceController.UiNode
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PhoneMacroEngineTest {
    private fun engine() = PhoneMacroEngine(RuntimeEnvironment.getApplication(), UUID.randomUUID().toString())
    private fun node(index: Int = 1, id: String = "app:id/button", editable: Boolean = false) = UiNode(
        index, "private text", "private description", "Button", "app", id, Rect(0, 0, 20, 20),
        true, false, false, false, editable, false, true,
    )
    private fun frame(vararg nodes: UiNode) = ElementObservation("observation", ElementSource.UIAUTOMATOR,
        "app", null, nodes.toList(), 120, false)
    private fun args() = JSONObject().put("action", "tap_element").put("observation_id", "observation").put("index", 1)

    @Test fun replayUsesFreshIndexAndObservation() = runBlocking {
        val engine = engine()
        assertTrue(engine.start("test").getBoolean("ok"))
        engine.record(args(), frame(node()), true)
        assertTrue(engine.stop().getBoolean("ok"))
        var tapped: JSONObject? = null
        val result = engine.replay("test", { frame(node(index = 7)).copy(id = "fresh") }, {
            tapped = it
            JSONObject().put("ok", true)
        })
        assertTrue(result.getBoolean("ok"))
        assertEquals(7, tapped!!.getInt("index"))
        assertEquals("fresh", tapped!!.getString("observation_id"))
    }

    @Test fun incompleteRecordingDoesNotOverwriteAndAmbiguityFallsBack() = runBlocking {
        val engine = engine()
        engine.start("test")
        engine.record(args(), frame(node()), true)
        assertTrue(engine.stop().getBoolean("ok"))
        engine.start("test")
        engine.record(args(), frame(node(editable = true)), true)
        assertFalse(engine.stop().getBoolean("ok"))
        val result = engine.replay("test", { frame(node(), node(index = 2)) }, {
            fail("ambiguous target must not be tapped")
            JSONObject()
        })
        assertEquals("AMBIGUOUS_TARGET", result.getString("code"))
        assertTrue(result.getBoolean("fallback_to_model"))
        assertEquals(0, result.getInt("executed_steps"))
    }

    @Test fun classChangeCanHealButUnknownActionResultsCannotBeRepeated() = runBlocking {
        val engine = engine()
        engine.start("test")
        engine.record(args(), frame(node()), true)
        assertTrue(engine.stop().getBoolean("ok"))
        val changed = node(index = 8).copy(className = "MaterialButton")
        val result = engine.replay("test", { frame(changed) }, {
            assertEquals(8, it.getInt("index"))
            JSONObject().put("ok", true).put("after_observation_error", "DISPLAY_SESSION_CHANGED")
        })
        assertFalse(result.getBoolean("ok"))
        assertFalse(result.getBoolean("fallback_to_model"))
        assertEquals(1, result.getInt("executed_steps"))
        val denied = engine.replay("test", { frame(node()) }, { JSONObject().put("ok", false) })
        assertFalse(denied.getBoolean("fallback_to_model"))
        val mismatch = engine.replay("test", { frame(changed.copy(text = "changed")) }, { error("unsafe") })
        assertTrue(mismatch.getBoolean("fallback_to_model"))
    }

    @Test fun cancellationPropagates() = runBlocking {
        val engine = engine()
        engine.start("test")
        engine.record(args(), frame(node()), true)
        engine.stop()
        try {
            engine.replay("test", { frame(node()) }, { throw CancellationException("cancel") })
            fail("cancellation must propagate")
        } catch (expected: CancellationException) {
            assertEquals("cancel", expected.message)
        }
    }

    @Test fun interruptedRecordingCannotReplaceSavedMacro() = runBlocking {
        val engine = engine()
        engine.start("test")
        engine.record(args(), frame(node()), true)
        assertTrue(engine.stop("test").getBoolean("ok"))
        engine.start("test")
        engine.record(args(), frame(node()), true)
        engine.invalidateRecording()
        assertEquals("RECORDING_NAME_MISMATCH", engine.stop("other").getString("code"))
        assertEquals("INCOMPLETE_RECORDING", engine.stop("test").getString("code"))
        val result = engine.replay("test", { frame(node()) }, { JSONObject().put("ok", true) })
        assertTrue(result.getBoolean("ok"))
    }

    @Test fun replayWhileRecordingDoesNotExecute() = runBlocking {
        val engine = engine()
        engine.start("test")
        val result = engine.replay("test", { fail("must not observe"); null }, {
            fail("must not tap")
            JSONObject()
        })
        assertEquals("RECORDING_IN_PROGRESS", result.getString("code"))
    }
}
