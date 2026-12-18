package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.AgentRunPauseException
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal object NexoAppControlTool {
    fun settingsReceipt(arguments: String, result: String): String? = runCatching {
        val args = JSONObject(arguments)
        val setting = args.optString("id").trim()
        if (!args.optString("action").trim().equals("execute", ignoreCase = true) || !setting.startsWith("settings.")) {
            return@runCatching null
        }
        val response = JSONObject(result)
        response.optString("auditId").takeIf {
            it.length == 36 && response.optBoolean("ok") && response.optString("id") == setting
        }
    }.getOrNull()

    suspend fun execute(context: Context, args: JSONObject): String = try {
        executeSuspend(context, args)
    } catch (suspended: RunSuspendedForApprovalException) {
        throw suspended
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cancelled: AgentRunCancelledException) {
        throw cancelled
    } catch (paused: AgentRunPauseException) {
        throw paused
    } catch (error: NexoControlException) {
        errorJson(error.code, error.message)
    } catch (error: org.json.JSONException) {
        errorJson("INVALID_ARGUMENT", error.message ?: "参数格式无效")
    } catch (error: IllegalArgumentException) {
        errorJson("INVALID_ARGUMENT", error.message ?: "参数无效")
    } catch (error: Throwable) {
        errorJson("CAPABILITY_FAILED", error.message ?: error.javaClass.simpleName)
    }

    suspend fun executeSuspend(context: Context, args: JSONObject): String {
        val action = args.optString("action").trim().lowercase()
        val identity = RuntimeInvocationScope.controller?.executionIdentity
        val actor = if (identity?.source in setOf(RunSource.A2A_INBOUND, RunSource.A2A_OUTBOUND))
            SettingsActorKind.REMOTE_AGENT else SettingsActorKind.LOCAL_AGENT
        val settings = NexoSettingsControlPlane.get(context)
        return when (action) {
            "list" -> {
                val category = args.optString("category")
                NexoAppControlRegistry.list(category).toJson().toString()
            }
            "search" -> {
                val query = args.optString("query").trim()
                require(query.isNotEmpty()) { "search 需要 query" }
                NexoAppControlRegistry.search(query).toJson().toString()
            }
            "get" -> {
                val id = args.optString("id").trim()
                require(id.isNotEmpty()) { "get 需要 id" }
                if (id.startsWith("settings.")) settings.readJson(id, actor).toString()
                else NexoAppControlRegistry.get(context, id).toString()
            }
            "execute" -> {
                val id = args.optString("id").trim()
                require(id.isNotEmpty()) { "execute 需要 id" }
                if (id.startsWith("settings.")) settings.applyJson(id,
                    args.optJSONObject("parameters") ?: JSONObject(), actor, "agent", identity?.runId).toString()
                else NexoAppControlRegistry.execute(
                    context = context,
                    id = id,
                    parameters = args.optJSONObject("parameters") ?: JSONObject(),
                ).toString()
            }
            "audit" -> {
                NexoAppControlRegistry.audit(context, args.optInt("limit", 50)).toString()
            }
            "undo" -> settings.rollbackJson(args.getString("auditId"), actor, "agent", identity?.runId).toString()
            else -> error("不支持的 nexo_control 操作：${action.ifBlank { "(empty)" }}")
        }
    }

    private fun List<NexoControlCapabilityInfo>.toJson(): String = JSONObject()
        .put("ok", true)
        .put(
            "capabilities",
            JSONArray().also { array ->
                forEach { capability -> array.put(capability.toJson()) }
            },
        )
        .toString()

    private fun NexoControlCapabilityInfo.toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("category", category)
        .put("summary", summary)
        .put("danger", danger.name)
        .put("parameters", parameters)
        .put("canRead", canRead)

    private fun errorJson(code: String, message: String): String = JSONObject()
        .put("ok", false)
        .put("code", code)
        .put("message", message)
        .toString()
}
