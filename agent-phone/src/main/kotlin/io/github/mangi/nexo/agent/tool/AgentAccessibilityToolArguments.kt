package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.AgentScreenObservationContract
import java.util.Locale
import org.json.JSONObject

/** Validates accessibility tool arguments before any GUI lease or device action is acquired. */
object AgentAccessibilityToolArguments {
    fun validate(name: String, args: JSONObject) {
        when (name) {
            "observe_screen" -> AgentScreenObservationContract.resolve(args)
            "tap", "long_press", "tap_area", "swipe" -> {
                val keys = if (name == "tap" || name == "long_press") listOf("x", "y") else listOf("x1", "y1", "x2", "y2")
                keys.forEach { args.getInt(it) }
                val space = args.optString("coordinate_space").trim().lowercase(Locale.ROOT)
                if (space !in setOf("normalized", "screen", "screenshot")) {
                    throw InvalidToolArgumentException("coordinate_space 必须是 normalized、screen 或 screenshot")
                }
                if (space == "normalized" && keys.any { args.getInt(it) !in 0..999 }) {
                    throw InvalidToolArgumentException("normalized 坐标必须在 0–999 范围内")
                }
            }
            "tap_element", "long_press_element", "scroll_element" -> {
                if (args.getInt("index") < 0) throw InvalidToolArgumentException("index 必须是有效节点序号")
            }
            "type_text", "input_text", "replace_text", "paste_text", "wait_for_text" -> args.requiredText("text")
            "wait_for_package" -> if (args.optString("package_name").isBlank()) throw InvalidToolArgumentException("package_name 不能为空")
            "press_key" -> if (args.optString("button").isBlank()) throw InvalidToolArgumentException("button 不能为空")
            "open_system_panel" -> if (args.optString("panel").isBlank()) throw InvalidToolArgumentException("panel 不能为空")
        }
        if (name == "type_text") {
            val mode = args.optString("mode", "replace").trim().lowercase(Locale.ROOT).ifBlank { "replace" }
            if (mode !in setOf("replace", "append") || (mode == "append" &&
                (args.requiredText("text").isEmpty() || args.optNullableIntForValidation("index") != null))) {
                throw InvalidToolArgumentException("mode 只能是 replace 或 append；append 不支持空 text 或指定 index")
            }
        }
    }

    private fun JSONObject.optNullableIntForValidation(name: String): Int? =
        if (has(name) && !isNull(name)) optInt(name) else null
}
