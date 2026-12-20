package io.github.mangi.nexo.agent.model

import org.json.JSONObject
import org.json.JSONArray

/** Shared model call and receipt format. A parsed call still requires runtime authorization. */
object AgentToolProtocol {
    fun interface ToolExecutor {
        suspend fun execute(toolCall: ToolCall): ToolResult
    }

    data class ToolCall(
        val id: String,
        val name: String,
        val argumentsJson: String,
        val round: Int = 1,
        val invalidArgumentShape: Boolean = false,
    )

    data class ToolResult(
        val content: String,
        val images: List<ModelImage> = emptyList(),
        /**
         * 敏感结果仍会供当前 Agent loop 使用，但工具参数与原始结果不会进入持久会话。
         * 最终 assistant 自己组织的答复不受此标记影响。
         */
        val sensitive: Boolean = false,
        /** Overrides source-based egress classification, for data-free denial receipts. */
        val boundarySensitive: Boolean? = null,
        val command: String? = null,
        val files: List<ToolFile> = emptyList(),
        /** Verified locally captured receipts, separate from untrusted remote result JSON. */
        val artifacts: List<io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference> = emptyList(),
        /** Supplied only by the built-in anonymous transport, never decoded from the page. */
        val publicDocument: Boolean = false,
    )
    data class ToolFile(val name: String, val mediaType: String, val bytes: ByteArray)

    /** 图片引用：入口侧可为本地 URI/路径，进入模型协议前必须解析为远程 URL 或 data URL。 */
    data class ModelImage(
        val reference: String,
        val mimeType: String,
        val bytes: Int,
        val width: Int? = null,
        val height: Int? = null,
        val source: String = "unknown",
        /** 截图已具有可上传编码，跨进程物化时保留字节，不走附件转码。 */
        val preserveOriginal: Boolean = false,
    )

    fun parseToolCalls(message: JSONObject, preserveInvalidShape: Boolean = false): List<ToolCall> {
        val rawCalls = message.optJSONArray("tool_calls") ?: return emptyList()
        val usedIds = mutableSetOf<String>()
        return buildList {
            for (index in 0 until rawCalls.length()) {
                val rawCall = rawCalls.optJSONObject(index) ?: JSONObject()
                val function = rawCall.optJSONObject("function")
                val arguments = function?.opt("arguments")
                val name = function?.optString("name")?.trim().orEmpty().ifBlank { "unknown_tool" }
                val candidateId = rawCall.optString("id").ifBlank { "tool_call_$index" }
                val stableId = if (usedIds.add(candidateId)) {
                    candidateId
                } else {
                    generateSequence(1) { it + 1 }
                        .map { suffix -> "${candidateId}_$suffix" }
                        .first(usedIds::add)
                }
                add(
                    ToolCall(
                        id = stableId,
                        name = name,
                        argumentsJson = when (arguments) {
                            is JSONObject -> arguments.toString()
                            is String -> arguments.ifBlank { "{}" }
                            is JSONArray -> if (name == "plan_manage") arguments.toString() else "{}"
                            else -> "{}"
                        },
                        invalidArgumentShape = preserveInvalidShape && arguments != null &&
                            arguments != JSONObject.NULL && arguments !is String && arguments !is JSONObject &&
                            !(name == "plan_manage" && arguments is JSONArray),
                    )
                )
            }
        }
    }
}
