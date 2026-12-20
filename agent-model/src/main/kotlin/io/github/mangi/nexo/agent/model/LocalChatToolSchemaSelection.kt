package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.mangi.nexo.agent.prompt.PromptStage
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import org.json.JSONArray
import org.json.JSONObject

/** Filters already-authorized tool schemas without granting or activating additional tools. */
object LocalChatToolSchemaSelection {
    private val identifiers = Regex("[A-Za-z][A-Za-z0-9_-]*")
    private val requests = listOf(
        Regex("周报|报告|文档|文件|目录|[./]workspace|file|folder|report", RegexOption.IGNORE_CASE) to
            listOf("list_directory", "read_file"),
        Regex("周报|保存|导出|写入|生成.{0,8}(?:文档|报告|文件|表格)|发给我|发我|交付|附件|\\.(?:md|txt|csv|xlsx)\\b|write|save|export|deliver", RegexOption.IGNORE_CASE) to
            listOf("write_file", "read_file", "stat_file", "deliver_file"),
        Regex("Excel|xlsx|工作簿|电子表格|表格去重|工单去重", RegexOption.IGNORE_CASE) to
            listOf("read_file", "terminal", "stat_file", "deliver_file"),
        Regex("软件管家|应用管家|Nexo.{0,5}诊断|nexo_control", RegexOption.IGNORE_CASE) to listOf("nexo_control"),
        Regex("浏览器|打开网页|browser", RegexOption.IGNORE_CASE) to listOf("browser_use"),
        Regex("修改文件|编辑文件|edit file", RegexOption.IGNORE_CASE) to listOf("edit_file"),
        Regex("周报|网页|链接|https?://|website|web page", RegexOption.IGNORE_CASE) to listOf("fetch_url"),
        Regex("搜[索一下]|查询|新闻|调研|检索|search|research", RegexOption.IGNORE_CASE) to listOf("web_search"),
        Regex("现在|时间|几[点号]|日期|天气|today|time|weather", RegexOption.IGNORE_CASE) to listOf("get_current_context"),
        Regex("知识库|本地资料|knowledge", RegexOption.IGNORE_CASE) to listOf("knowledge_search", "knowledge_read_section"),
        Regex("屏幕|点击|点按|滑动|screen|tap", RegexOption.IGNORE_CASE) to listOf("observe_screen", "tap_element"),
        Regex("打开应用|启动应用|打开软件|launch", RegexOption.IGNORE_CASE) to listOf("search_apps", "launch_app"),
        Regex("记住|记忆|memory|remember", RegexOption.IGNORE_CASE) to listOf("memory_get", "memory_write"),
        Regex("终端|命令|脚本|shell|linux|terminal", RegexOption.IGNORE_CASE) to listOf("terminal"),
        Regex("电量|设备状态|内存|存储|电池|网络|device|battery|network", RegexOption.IGNORE_CASE) to listOf("device_status", "network_info"),
        Regex("笔记|便签|记事|note", RegexOption.IGNORE_CASE) to listOf("read_note", "search_notes", "notepad_manage"),
        Regex("日程|日历|会议安排|calendar|schedule", RegexOption.IGNORE_CASE) to listOf("list_calendars", "search_calendar_events", "schedule_list"),
        Regex("步骤|清单|计划|规划|plan", RegexOption.IGNORE_CASE) to listOf("plan_manage"),
        Regex("持久目标|持续执行|直到完成|持续跟进|goal", RegexOption.IGNORE_CASE) to listOf("goal_manage"),
    )

    fun enabled(
        config: ModelConfig, mode: RunMode?, scope: PromptRunScope, simple: Boolean,
        preference: (String) -> Boolean,
    ): Boolean = config.isEmbeddedLocalTextModel() && config.supportsTools && !simple &&
        (mode == null || mode == RunMode.CHAT) && scope.effectiveStage == PromptStage.NORMAL &&
        scope.meetingRoomId.isEmpty() && scope.subagentName.isEmpty() && scope.automationId.isEmpty() &&
        preference(config.model)

    fun recentlyUsed(messages: JSONArray, transcript: JSONArray): Set<String> = buildSet {
        fun scanArray(array: JSONArray, maxTail: Int) {
            val start = (array.length() - maxTail).coerceAtLeast(0)
            for (i in start until array.length()) {
                val msg = array.optJSONObject(i) ?: continue
                if (msg.optString("role") == "tool") {
                    msg.optString("name").takeIf(String::isNotBlank)?.let(::add)
                }
                val calls = msg.optJSONArray("tool_calls") ?: continue
                for (j in 0 until calls.length()) {
                    calls.optJSONObject(j)?.optJSONObject("function")?.optString("name")
                        ?.takeIf(String::isNotBlank)?.let(::add)
                }
            }
        }
        scanArray(messages, 20)
        scanArray(transcript, 16)
    }

    fun select(
        authorized: JSONArray,
        input: String,
        recommended: List<String>,
        active: Set<String>,
        selectedSkill: Boolean,
    ): JSONArray {
        val byName = (0 until authorized.length()).mapNotNull(authorized::optJSONObject)
            .associateBy { it.optJSONObject("function")?.optString("name").orEmpty() }
        val selected = linkedSetOf<String>()
        identifiers.findAll(input).forEach { match ->
            byName.keys.firstOrNull { it.equals(match.value, ignoreCase = true) }?.let(selected::add)
        }
        selected += recommended
        selected += active
        if (selectedSkill) selected += "skills_read"
        requests.forEach { (pattern, names) -> if (pattern.containsMatchIn(input)) selected += names }
        selected += listOf("tool_search", "tool_describe", "tool_activate")
        return JSONArray(selected.mapNotNull { name ->
            val tool = byName[name] ?: return@mapNotNull null
            val copy = JSONObject(tool.toString())
            val function = copy.getJSONObject("function")
            function.put("description", function.optString("description").replace(Regex("\\s+"), " ").take(240))
            // Parameter names, types, required/optional, alternatives, limits and defaults are kept.
            copy
        })
    }
}
