package io.github.mangi.nexo.agent.runtime

import org.json.JSONObject

internal object PhoneMacroDirectCommand {
    data class Outcome(val text: String, val fallbackPrompt: String? = null)

    fun parse(prompt: String): String? {
        val match = Regex("^(?:/phone-macro|回放手机宏)[ \\t]+([^\\r\\n]+)$").matchEntire(prompt.trim()) ?: return null
        return match.groupValues[1].trim().takeIf { it.isNotEmpty() && it.length <= 80 }
    }

    fun outcome(content: String): Outcome {
        val receipt = try {
            JSONObject(content)
        } catch (_: org.json.JSONException) {
            return Outcome("手机宏执行结果无法确认，请检查手机当前状态后再操作。")
        }
        val executed = receipt.optInt("executed_steps", -1)
        val total = receipt.optInt("total_steps", -1)
        if (receipt.opt("ok") == true && executed >= 0 && total > 0 && executed == total) {
            return Outcome("手机宏已完成，共执行 $executed 步。")
        }
        val code = receipt.optString("code")
        if (receipt.opt("ok") == false && receipt.opt("fallback_to_model") == true &&
            code in setOf("TARGET_NOT_FOUND", "AMBIGUOUS_TARGET") && executed >= 0 && total > executed
        ) {
            return Outcome("", "手机宏在第 ${executed + 1} 步因界面目标失配停止，已执行 $executed / $total 步。" +
                "已执行的步骤不可安全重放。先观察当前界面，只从当前状态继续，禁止重新执行整个宏。")
        }
        return Outcome("手机宏未完成（${code.ifBlank { "结果未知" }}）。请检查手机当前状态后再操作。")
    }
}
