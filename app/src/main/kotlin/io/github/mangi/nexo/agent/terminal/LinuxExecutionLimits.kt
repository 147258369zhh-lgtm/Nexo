package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.agent.control.*
import org.json.JSONObject

internal object LinuxResourceControlProvider : NexoControlProvider {
    override val providerId = "linux-resources"
    override fun capabilities() = listOf(NexoControlRegistration(NexoControlCapabilityInfo("settings.linux.resources", "Linux 资源限制", "工具与设备",
        "配置 Agent Linux 的单进程 CPU 上限、内存策略阈值与每个执行器的活动 Shell 上限", NexoControlDanger.WRITE,
        JSONObject().put("type", "object").put("properties", JSONObject()
            .put("cpu_seconds", number(1, 3600)).put("memory_mb", number(256, 16384)).put("max_shells", number(1, 8)))
            .put("required", org.json.JSONArray(listOf("cpu_seconds", "memory_mb", "max_shells"))).put("additionalProperties", false), true),
        read = { LinuxExecutionSettings.read(it).json() }, snapshot = { context, _ -> LinuxExecutionSettings.read(context).json() },
        rollback = { context, before -> LinuxExecutionSettings.save(context, before); JSONObject() },
        execute = { context, parameters -> LinuxExecutionSettings.save(context, parameters); JSONObject() }))
    private fun number(minimum: Int, maximum: Int) = JSONObject().put("type", "integer").put("minimum", minimum).put("maximum", maximum)
}
