package io.github.mangi.nexo.agent.tool

import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AgentAccessibilityToolArgumentsTest {
    @Test
    fun normalizedCoordinatesKeepInclusiveRange() {
        AgentAccessibilityToolArguments.validate("tap", JSONObject("""{"x":0,"y":999,"coordinate_space":"normalized"}"""))
        val error = assertThrows(InvalidToolArgumentException::class.java) {
            AgentAccessibilityToolArguments.validate("tap", JSONObject("""{"x":1000,"y":1,"coordinate_space":"normalized"}"""))
        }
        assertEquals("normalized 坐标必须在 0–999 范围内", error.message)
    }

    @Test
    fun screenCoordinatesDoNotApplyNormalizedBounds() {
        AgentAccessibilityToolArguments.validate("swipe", JSONObject("""{"x1":-20,"y1":1200,"x2":0,"y2":0,"coordinate_space":"screen"}"""))
    }

    @Test
    fun screenshotCoordinatesReachObservationBoundedMapperForAllGestureTools() {
        for (name in listOf("tap", "long_press")) {
            AgentAccessibilityToolArguments.validate(name, JSONObject("""{"x":1200,"y":2400,"coordinate_space":" SCREENSHOT "}"""))
        }
        for (name in listOf("tap_area", "swipe")) {
            AgentAccessibilityToolArguments.validate(name, JSONObject("""{"x1":0,"y1":0,"x2":1200,"y2":2400,"coordinate_space":"screenshot"}"""))
        }
        assertThrows(InvalidToolArgumentException::class.java) {
            AgentAccessibilityToolArguments.validate("tap", JSONObject("""{"x":0,"y":0,"coordinate_space":"unknown"}"""))
        }
    }

    @Test
    fun elementActionsRejectNegativeIndexes() {
        val error = assertThrows(InvalidToolArgumentException::class.java) {
            AgentAccessibilityToolArguments.validate("tap_element", JSONObject("""{"index":-1}"""))
        }
        assertEquals("index 必须是有效节点序号", error.message)
        AgentAccessibilityToolArguments.validate("tap_element", JSONObject("""{"index":0}"""))
    }

    @Test
    fun textActionsRequireActualTextValues() {
        AgentAccessibilityToolArguments.validate("type_text", JSONObject("""{"text":""}"""))
        assertThrows(JSONException::class.java) {
            AgentAccessibilityToolArguments.validate("input_text", JSONObject("""{"text":null}"""))
        }
    }

    @Test
    fun appendRejectsEmptyTextOrExplicitElementIndex() {
        assertThrows(InvalidToolArgumentException::class.java) {
            AgentAccessibilityToolArguments.validate("type_text", JSONObject("""{"text":"","mode":"append"}"""))
        }
        assertThrows(InvalidToolArgumentException::class.java) {
            AgentAccessibilityToolArguments.validate("type_text", JSONObject("""{"text":"x","mode":"append","index":0}"""))
        }
        AgentAccessibilityToolArguments.validate("type_text", JSONObject("""{"text":"x","mode":"append"}"""))
    }

    @Test
    fun systemActionArgumentsCannotBeBlank() {
        assertThrows(InvalidToolArgumentException::class.java) {
            AgentAccessibilityToolArguments.validate("open_system_panel", JSONObject("""{"panel":" "}"""))
        }
        AgentAccessibilityToolArguments.validate("press_key", JSONObject("""{"button":"HOME"}"""))
    }
}
