package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

object AgentProjectToolCatalog {
    val names = setOf("project_workspace_status", "project_workspace_publish", "project_git")
    fun appendTo(tools: JSONArray) {
        tools.put(AgentToolSchema.function("project_workspace_status", "查看本次运行绑定的项目工作副本、原目录只读状态、文件变更与发布指纹。首次使用按授权目录建立副本；文件和终端均使用该副本。",
            JSONObject().put("type", "object").put("properties", JSONObject()
                .put("offset", JSONObject().put("type", "integer").put("minimum", 0))
                .put("limit", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 100)))
                .put("additionalProperties", false)))
        tools.put(AgentToolSchema.function("project_workspace_publish", "将明确选择的工作副本文件写回原项目。先读 project_workspace_status，提供其 change_fingerprint。必须本机确认；原文件已变化则拒绝。不会删除原文件，不自动重放未确认发布。",
            JSONObject().put("type", "object").put("properties", JSONObject()
                .put("paths", JSONObject().put("type", "array").put("minItems", 1).put("maxItems", 32).put("uniqueItems", true)
                    .put("items", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 2048)))
                .put("change_fingerprint", JSONObject().put("type", "string").put("minLength", 64).put("maxLength", 64)))
                .put("required", JSONArray(listOf("paths", "change_fingerprint"))).put("additionalProperties", false)))
        val actions = listOf("status", "branches", "diff", "stat", "init", "clone", "snapshot",
            "restore_snapshot", "checkout", "stage", "commit", "pull", "push", "create_pull_request")
        val properties = JSONObject().put("action", JSONObject().put("type", "string").put("enum", JSONArray(actions)))
        for (name in listOf("url", "branch", "message", "snapshot_id", "title", "body")) {
            properties.put(name, JSONObject().put("type", "string").put("maxLength", if (name == "body") 65536 else 2048))
        }
        tools.put(AgentToolSchema.function("project_git",
            "仅对当前会话绑定的项目副本操作。clone 需空的项目副本和公开格式的 HTTPS GitHub URL，禁止传入令牌。已有文件可用 init。stage 暂存全部变更，先检查 diff 和 stat，再根据改动生成简短 message 提交。restore_snapshot 默认恢复最近快照，新增文件保留。push 与建 PR 需逐次确认。",
            JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray(listOf("action"))).put("additionalProperties", false)))
    }
}
