package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.toolpermissions.RootRequirement

/** Single source of truth for file & phone tool names and permission metadata shared across model, subagent, and app catalogs. */
object AgentFileToolNames {
    val deliveryNames = setOf("deliver_file", "download_media")
    val writeNames = setOf("write_file", "edit_file", "make_directory", "copy_file", "move_file", "delete_file") + deliveryNames
    val names = setOf("read_file", "file_sha256", "stat_file", "list_directory", "glob_files", "grep_files") + writeNames
}

data class AgentPhoneToolEntry(
    val name: String,
    val title: String,
    val description: String,
    val write: Boolean,
    val root: RootRequirement,
    val colorOs: Boolean = false,
    val personal: Boolean = false,
    val direct: Boolean = false,
)

object AgentPhoneToolMetadata {
    val stateTargets =
        listOf(
            "wifi",
            "bluetooth",
            "mobile_data",
            "airplane_mode",
            "location",
            "nfc",
            "battery_saver",
            "auto_rotate",
            "auto_brightness",
            "dark_mode",
            "night_light",
        )

    val entries: List<AgentPhoneToolEntry> = listOf(
        AgentPhoneToolEntry("get_flashlight", "手电筒状态", "查询手电筒实际状态及是否被相机占用。", false, RootRequirement.NONE, direct = true),
        AgentPhoneToolEntry("set_flashlight", "设置手电筒", "开启或关闭手电筒并通过系统回调验证；已处于目标状态时不重复切换。", true, RootRequirement.NONE, direct = true),
        AgentPhoneToolEntry("get_device_state", "查询系统开关", "查询指定系统开关，不用 GUI。", false, RootRequirement.REQUIRED, direct = true),
        AgentPhoneToolEntry("get_display_state", "显示状态", "查询亮度、自动亮度、旋转和息屏时间。", false, RootRequirement.REQUIRED, direct = true),
        AgentPhoneToolEntry("set_brightness", "设置亮度", "按系统亮度滑块百分比设置并读回验证；不支持可靠百分比接口时明确失败。", true, RootRequirement.REQUIRED, direct = true),
        AgentPhoneToolEntry("set_screen_timeout", "设置息屏时间", "设置无操作后的自动息屏秒数，并读回验证。", true, RootRequirement.REQUIRED, direct = true),
        AgentPhoneToolEntry("get_sound_state", "声音状态", "读取各类音量、响铃及勿扰状态。", false, RootRequirement.NONE, direct = true),
        AgentPhoneToolEntry("set_sound_mode", "设置响铃模式", "设置正常、静音或振动模式并验证；普通身份可能需要勿扰访问权限。", true, RootRequirement.PARTIAL),
        AgentPhoneToolEntry("set_do_not_disturb", "设置勿扰模式", "直接设置勿扰策略并读回验证。", true, RootRequirement.REQUIRED),
        AgentPhoneToolEntry("get_hotspot", "热点状态", "查询互联网共享热点是否开启；需要系统提供兼容接口。", false, RootRequirement.REQUIRED, direct = true),
        AgentPhoneToolEntry("set_hotspot", "设置个人热点", "使用现有热点配置开启或关闭网络共享，不更改名称和密码。", true, RootRequirement.REQUIRED),
        AgentPhoneToolEntry("list_calendars", "可用日历", "列出当前用户可写的日历 ID 和名称；创建时必须选择真实日历，不能猜 calendar_id。", false, RootRequirement.PARTIAL, personal = true),
        AgentPhoneToolEntry("read_calendar_event", "日程详情", "按原始 event_id 读取实时事件与提醒；不得使用 DMP 文档 ID。", false, RootRequirement.PARTIAL, personal = true),
        AgentPhoneToolEntry("create_calendar_event", "创建日程", "直接创建日程和提醒，事务完成后读回确认。一次性日程使用起止时间；全天事件使用 UTC 零点和排他的结束零点。超时后先查询，不要重复创建。", true, RootRequirement.PARTIAL),
        AgentPhoneToolEntry("create_calendar_events", "批量创建日程", "一次创建同一日历中的多条日程和提醒；先校验全部参数，再在同一事务中写入并逐条核对。最多 30 条，结果未确认时先查询，不要重复创建。", true, RootRequirement.PARTIAL),
        AgentPhoneToolEntry("update_calendar_event", "修改日程", "按原始 event_id 修改日程字段和提醒，并读回确认；修改时间须同时给出起止时间。当前不修改重复事件。", true, RootRequirement.PARTIAL),
        AgentPhoneToolEntry("delete_calendar_event", "删除日程", "删除精确原始 event_id；重复事件必须明确 scope=series，不能把索引 ID 当作事件 ID。", true, RootRequirement.PARTIAL),
        AgentPhoneToolEntry("update_alarm_time", "修改闹钟时间", "按 alarm_id 修改小时和分钟，保留原启用状态并验证。", true, RootRequirement.REQUIRED, true),
        AgentPhoneToolEntry("set_alarm_enabled", "闹钟开关", "启用或关闭精确 alarm_id，读回验证；不按模糊时间匹配多个闹钟。", true, RootRequirement.REQUIRED, true),
        AgentPhoneToolEntry("delete_alarm", "删除闹钟", "删除精确 alarm_id 后核对；不得使用 DMP 索引 ID。", true, RootRequirement.REQUIRED, true),
        AgentPhoneToolEntry("create_note", "创建便签", "直接创建系统便签，解析实际结果 UUID 并读回；返回未确认时不能重复创建。", true, RootRequirement.REQUIRED, true),
        AgentPhoneToolEntry("read_note", "便签详情", "按原始 note_id UUID 读取便签正文；不能使用 DMP 文档 ID。", false, RootRequirement.REQUIRED, true, true),
        AgentPhoneToolEntry("delete_note", "回收便签", "按原始 note_id UUID 将便签移入回收站并验证，不是永久删除。", true, RootRequirement.REQUIRED, true),
    )
    val names: Set<String> = entries.mapTo(linkedSetOf()) { it.name }
    val direct: Set<String> = entries.filter { it.direct }.mapTo(linkedSetOf()) { it.name }
    val reads: Set<String> = entries.filter { !it.write && !it.direct }.mapTo(linkedSetOf()) { it.name }
    val writes: Set<String> = entries.filter { it.write && !it.direct }.mapTo(linkedSetOf()) { it.name }
}
