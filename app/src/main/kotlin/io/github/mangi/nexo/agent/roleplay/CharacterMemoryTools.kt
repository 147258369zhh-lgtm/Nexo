package io.github.mangi.nexo.agent.roleplay

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentToolSchema
import io.github.mangi.nexo.data.repository.AgentMemoryException
import io.github.mangi.nexo.data.repository.AgentMemoryMutation
import io.github.mangi.nexo.data.repository.AgentMemoryWriteResult
import io.github.mangi.nexo.data.repository.CharacterMemoryRepository
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryDocument
import io.github.zhh_lgtm.nexo.memory.MemoryLayer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 角色作用域由 Runtime 绑定，模型参数不能选择其他角色或现实记忆。 */
internal class CharacterMemoryTools(
    private val context: Context,
    private val characterId: String,
    private val enabled: suspend () -> Boolean,
) {
    suspend fun execute(call: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
        if (!enabled()) return result(error("MEMORY_DISABLED", "记忆已在设置中关闭"))
        return try {
            val args = JSONObject(call.argumentsJson.ifBlank { "{}" })
            val value = when (call.name) {
                GET -> executeRead(args)
                WRITE -> executeWrite(args)
                else -> error("UNKNOWN_TOOL", "未知角色记忆工具")
            }
            result(value)
        } catch (failure: AgentMemoryException) {
            result(error(failure.code, failure.message ?: "角色记忆操作失败"))
        } catch (failure: IllegalArgumentException) {
            result(error("INVALID_TOOL_ARGUMENTS", failure.message ?: "角色记忆工具参数无效"))
        } catch (_: JSONException) {
            result(error("INVALID_TOOL_ARGUMENTS", "角色记忆工具参数无效"))
        }
    }

    private fun executeRead(args: JSONObject): JSONObject {
        val read = CharacterMemoryRepository.read(
            context = context,
            characterId = characterId,
            query = args.optString("query").takeIf(String::isNotBlank),
            startLine = args.optInt("start_line", 1).coerceAtLeast(1),
            maxChars = args.optInt("max_chars", 12_000),
        )
        return JSONObject()
            .put("ok", true)
            .put("revision", read.snapshot.revision)
            .put("bytes", read.snapshot.byteSize)
            .put("line_count", read.snapshot.lineCount)
            .put("start_line", read.startLine ?: JSONObject.NULL)
            .put("end_line", read.endLine ?: JSONObject.NULL)
            .put("matched_lines", read.matchedLines)
            .put("has_more", read.hasMore)
            .put("content", read.content)
    }

    private fun executeWrite(args: JSONObject): JSONObject {
        val current = CharacterMemoryRepository.snapshot(context, characterId)
        val revision = args.optString("revision").trim().ifBlank { current.revision }
        val mode = args.optString("mode").trim().lowercase()
        val layerArg = args.optString("layer").trim().takeIf { it.isNotBlank() }
        val sectionArg = args.optString("section").trim().takeIf { it.isNotBlank() }

        val written: AgentMemoryWriteResult = when (mode) {
            "append" -> {
                val content = requireContent(args)
                val targetKey = layerArg ?: sectionArg
                if (targetKey == null) {
                    CharacterMemoryRepository.mutate(context, characterId, AgentMemoryMutation.Append(revision, content))
                } else {
                    val target = parseMemoryLayer(targetKey)
                    val parsed = LayeredMemoryDocument.fromLegacy(current.content)
                    val merged = listOf(parsed.sections[target].orEmpty().trim(), content.trim())
                        .filter { it.isNotBlank() }
                        .joinToString("\n\n")
                    val next = parsed.copy(sections = parsed.sections + (target to merged)).render()
                    CharacterMemoryRepository.replaceAllIfRevision(context, characterId, revision, next)
                }
            }
            "replace_all" -> {
                val content = requireContent(args)
                CharacterMemoryRepository.replaceAllIfRevision(context, characterId, revision, content)
            }
            "replace_section" -> {
                val content = requireContent(args)
                val target = (layerArg ?: sectionArg)?.let(::parseMemoryLayer) ?: MemoryLayer.CORE
                val parsed = LayeredMemoryDocument.fromLegacy(current.content)
                val nextSections = if (content.isBlank()) {
                    parsed.sections - target
                } else {
                    parsed.sections + (target to content.trim())
                }
                val next = parsed.copy(sections = nextSections).render()
                CharacterMemoryRepository.replaceAllIfRevision(context, characterId, revision, next)
            }
            "replace_range" -> {
                if (!args.has("start_line") || !args.has("end_line")) {
                    return error("INVALID_TOOL_ARGUMENTS", "replace_range 模式必须提供 start_line 和 end_line")
                }
                val startLine = args.getInt("start_line")
                val endLine = args.getInt("end_line")
                val content = requireContent(args)
                CharacterMemoryRepository.mutate(
                    context,
                    characterId,
                    AgentMemoryMutation.ReplaceRange(revision, startLine, endLine, content),
                )
            }
            "clear" -> CharacterMemoryRepository.mutate(context, characterId, AgentMemoryMutation.Clear(revision))
            else -> return error(
                "INVALID_MEMORY_MODE",
                "角色记忆写入模式无效，请使用 append、replace_all、replace_section、replace_range 或 clear",
            )
        }
        return when (written) {
            is AgentMemoryWriteResult.Success -> JSONObject()
                .put("ok", true)
                .put("revision", written.snapshot.revision)
                .put("bytes", written.snapshot.byteSize)
                .put("line_count", written.snapshot.lineCount)
            is AgentMemoryWriteResult.Conflict -> error(
                "MEMORY_CONFLICT",
                "剧情记忆已发生变化，请先调用 character_memory_get 获取最新内容",
            ).put("revision", written.snapshot.revision)
        }
    }

    private fun requireContent(args: JSONObject): String {
        if (!args.has("content") || args.isNull("content")) {
            throw IllegalArgumentException("缺少 content 参数")
        }
        return args.getString("content")
    }

    private fun result(value: JSONObject) = AgentToolProtocol.ToolResult(value.toString(), sensitive = true)

    private fun error(code: String, message: String) =
        JSONObject().put("ok", false).put("code", code).put("message", message)

    companion object {
        const val GET = "character_memory_get"
        const val WRITE = "character_memory_write"
        val NAMES = setOf(GET, WRITE)

        internal fun parseMemoryLayer(value: String): MemoryLayer {
            val normalized = value.trim().removePrefix("#").trim().lowercase()
            return when (normalized) {
                "core", "核心记忆" -> MemoryLayer.CORE
                "project", "项目记忆" -> MemoryLayer.PROJECT
                "task", "任务记忆" -> MemoryLayer.TASK
                "long_term", "long-term", "长期记忆" -> MemoryLayer.LONG_TERM
                "working", "工作记忆" -> MemoryLayer.WORKING
                "other", "其他记忆" -> MemoryLayer.OTHER
                else -> throw IllegalArgumentException("未知记忆层：$value")
            }
        }

        fun appendSchemas(tools: JSONArray) {
            val readProps = JSONObject()
                .put(
                    "query",
                    JSONObject()
                        .put("type", "string")
                        .put("maxLength", 500)
                        .put("description", "Optional keyword to search matching lines in story memory."),
                )
                .put(
                    "start_line",
                    JSONObject()
                        .put("type", "integer")
                        .put("minimum", 1)
                        .put("description", "1-based starting line number when reading sequentially."),
                )
                .put(
                    "max_chars",
                    JSONObject()
                        .put("type", "integer")
                        .put("minimum", 1000)
                        .put("maximum", 16000)
                        .put("description", "Maximum characters to return (default 12000)."),
                )
            tools.put(
                AgentToolSchema.function(
                    name = GET,
                    description = "Read this character's persistent story memory containing fictional events, relationships, and scene continuity. Use query or start_line for bounded reads. Does not access real-world MEMORY.md.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put("properties", readProps),
                ),
            )

            val writeProps = JSONObject()
                .put(
                    "mode",
                    JSONObject()
                        .put("type", "string")
                        .put("enum", JSONArray(listOf("append", "replace_all", "replace_section", "replace_range", "clear")))
                        .put(
                            "description",
                            "Write mode: 'append' adds new notes (optionally into a layer), 'replace_all' overwrites the entire story memory, 'replace_section' replaces one layer section (default 'core'), 'replace_range' replaces 1-based [start_line, end_line], 'clear' empties story memory.",
                        ),
                )
                .put(
                    "content",
                    JSONObject()
                        .put("type", "string")
                        .put("maxLength", 32000)
                        .put("description", "Markdown content to write or append. Required for all modes except 'clear'."),
                )
                .put(
                    "revision",
                    JSONObject()
                        .put("type", "string")
                        .put("maxLength", 128)
                        .put(
                            "description",
                            "Optional SHA-256 revision from character_memory_get or the run-start character_memory_revision for conflict detection. Defaults to the latest revision if omitted.",
                        ),
                )
                .put(
                    "layer",
                    JSONObject()
                        .put("type", "string")
                        .put("enum", JSONArray(listOf("core", "project", "task", "long_term", "working", "other")))
                        .put(
                            "description",
                            "Optional target memory layer for 'append' or 'replace_section' (defaults to 'core' for 'replace_section').",
                        ),
                )
                .put(
                    "section",
                    JSONObject()
                        .put("type", "string")
                        .put("maxLength", 100)
                        .put("description", "Optional section heading or layer alias for 'replace_section' (e.g., 'core', 'long_term', '# 核心记忆')."),
                )
                .put(
                    "start_line",
                    JSONObject()
                        .put("type", "integer")
                        .put("minimum", 1)
                        .put("description", "1-based inclusive start line, required only when mode='replace_range'."),
                )
                .put(
                    "end_line",
                    JSONObject()
                        .put("type", "integer")
                        .put("minimum", 1)
                        .put("description", "1-based inclusive end line, required only when mode='replace_range'."),
                )
            tools.put(
                AgentToolSchema.function(
                    name = WRITE,
                    description = "Atomically update this character's persistent story memory with fictional events, relationships, and scene continuity. Keep '# 核心记忆' concise and update stale facts instead of duplicating them. Never put story facts in real-world MEMORY.md.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put("properties", writeProps)
                        .put("required", JSONArray(listOf("mode"))),
                ),
            )
        }
    }
}
