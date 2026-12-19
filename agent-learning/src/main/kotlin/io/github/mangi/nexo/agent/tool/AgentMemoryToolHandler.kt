package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.memory.StructuredMemoryTools
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Executes scoped structured-memory tools with the run's frozen read/write boundaries. */
class AgentMemoryToolHandler(
    private val operations: StructuredMemoryTools<*>,
    private val enabled: suspend () -> Boolean,
    private val writable: Boolean,
    private val memoryScope: AgentMemoryScope,
    private val allowGlobalScope: Boolean,
    private val writeSource: String,
    private val writeEvidence: String,
    private val projectScope: AgentMemoryScope?,
    private val runScope: AgentMemoryScope?,
) {
    suspend fun permissionError(toolName: String): AgentToolProtocol.ToolResult? {
        if (toolName == "memory_write" && !writable) {
            return AgentToolProtocol.ToolResult(
                content = errorResult("REAL_MEMORY_READ_ONLY", "角色会话的现实记忆只读；剧情请使用角色记忆工具"),
                sensitive = true,
            )
        }
        if (toolName !in MEMORY_TOOL_NAMES || enabled()) return null
        return AgentToolProtocol.ToolResult(
            content = errorResult("MEMORY_DISABLED", "记忆已在设置中关闭"),
            sensitive = true,
        )
    }

    suspend fun read(args: JSONObject): String = withContext(Dispatchers.IO) {
        permissionError("memory_get")?.let { return@withContext it.content }
        operations.read(resolveScope(args.optString("scope")), args).toString()
    }

    suspend fun write(args: JSONObject): String = withContext(Dispatchers.IO) {
        permissionError("memory_write")?.let { return@withContext it.content }
        val layer = args.optString("layer").trim().lowercase(java.util.Locale.ROOT)
        val domain = args.optString("domain").trim().lowercase(java.util.Locale.ROOT)
        val rawScope = args.optString("scope").trim()
        val wantsProject = layer == "project" || domain == "project"
        val scope = when {
            wantsProject && (rawScope.isEmpty() || rawScope.equals("global", ignoreCase = true)) -> "project"
            rawScope.isEmpty() -> "current"
            else -> rawScope
        }
        operations.write(resolveScope(scope), args, writeSource, writeEvidence).toString()
    }

    private fun resolveScope(value: String): AgentMemoryScope = when (value.trim().lowercase(java.util.Locale.ROOT)) {
        "" -> runScope?.takeUnless { it == AgentMemoryScope.GLOBAL } ?: resolveScope("global")
        "global" -> memoryScope.takeIf { allowGlobalScope }
            ?: throw InvalidToolArgumentException("当前运行不能访问个人记忆")
        "project" -> projectScope ?: throw InvalidToolArgumentException("当前运行没有可用项目记忆作用域")
        "current" -> runScope?.takeIf { it != AgentMemoryScope.GLOBAL }
            ?: throw InvalidToolArgumentException("当前运行没有可用的局部记忆作用域")
        "conversation", "meeting", "task" -> runScope?.takeIf {
            it.type.path == value.trim().lowercase(java.util.Locale.ROOT)
        } ?: throw InvalidToolArgumentException("当前运行没有对应类型的记忆作用域")
        else -> throw InvalidToolArgumentException("未知记忆作用域：$value")
    }

    private fun errorResult(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private companion object {
        val MEMORY_TOOL_NAMES = setOf("memory_get", "memory_write")
    }
}
