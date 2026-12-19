package io.github.mangi.nexo.config

import io.github.mangi.nexo.agent.model.ModelConfig

/** 所有功能开关 key。默认值按功能风险独立定义。 */
object NexoPreferenceKeys {
    const val POWER_KEY_ASSISTANT_TARGET = "power_key_assistant_target"
    const val ASSISTANT_SELECTION_REQUEST = "assistant_selection_request"
    // 兼容旧版布尔协议；新 UI 不再写入，缺少三态配置时 true 仍表示 Gemini。
    const val POWER_KEY_TAKEOVER = "power_key_takeover"
    const val ASSISTANT_AUTO_CONFIG = "assistant_auto_config"
    const val HOTWORD_SELF_HEAL = "hotword_self_heal"
    const val GESTURE_BAR_CIRCLE_TO_SEARCH = "gesture_bar_circle_to_search"
    const val DOUBLE_FINGER_CIRCLE_TO_SEARCH = "double_finger_circle_to_search"
    const val LOCKSCREEN_VOICE_COMMAND = "lockscreen_voice_command"
    const val SCREEN_ON_VOICE_COMMAND = "screen_on_voice_command"
    const val AGENT_CUSTOM_MODEL = "agent_custom_model"
    const val AGENT_REQUIRE_PREFIX = "agent_require_prefix"
    const val AGENT_TERMINAL_TOOLS = "agent_terminal_tools"
    const val AGENT_BROWSER_TOOLS = "agent_browser_tools"
    const val AGENT_DEVICE_DIRECT_TOOLS = "agent_device_direct_tools"
    const val AGENT_DEVICE_SENSITIVE_READ_TOOLS = "agent_device_sensitive_read_tools"
    const val AGENT_DEVICE_SENSITIVE_ACTION_TOOLS = "agent_device_sensitive_action_tools"
    const val AGENT_THINKING_ENABLED = "agent_thinking_enabled"
    const val AGENT_AUTO_COMPACTION_ENABLED = "agent_auto_compaction_enabled"
    const val AGENT_SUBAGENT_ENABLED = "agent_subagent_enabled"
    const val AGENT_VIRTUAL_DISPLAY_ENABLED = "agent_virtual_display_enabled"
    const val AGENT_MAIN_RESOURCE_LIMIT = "agent_main_resource_limit"
    const val AGENT_CHILD_RESOURCE_LIMIT = "agent_child_resource_limit"
    const val AGENT_BACKGROUND_RESOURCE_LIMIT = "agent_background_resource_limit"
    const val AGENT_RUNTIME_CONFIG_JSON = "agent_runtime_config_json"

    /** 全部布尔开关及其默认值。 */
    val BOOLEAN_DEFAULTS: Map<String, Boolean> = mapOf(
        POWER_KEY_TAKEOVER to false,
        ASSISTANT_AUTO_CONFIG to false,
        HOTWORD_SELF_HEAL to false,
        GESTURE_BAR_CIRCLE_TO_SEARCH to true,
        DOUBLE_FINGER_CIRCLE_TO_SEARCH to false,
        LOCKSCREEN_VOICE_COMMAND to false,
        SCREEN_ON_VOICE_COMMAND to false,
        AGENT_CUSTOM_MODEL to true,
        AGENT_REQUIRE_PREFIX to false,
        AGENT_TERMINAL_TOOLS to true,
        AGENT_BROWSER_TOOLS to true,
        AGENT_DEVICE_DIRECT_TOOLS to true,
        AGENT_DEVICE_SENSITIVE_READ_TOOLS to true,
        AGENT_DEVICE_SENSITIVE_ACTION_TOOLS to true,
        AGENT_THINKING_ENABLED to true,
        AGENT_AUTO_COMPACTION_ENABLED to ModelConfig.DEFAULT_AUTO_COMPACTION,
        AGENT_SUBAGENT_ENABLED to ModelConfig.DEFAULT_SUBAGENT_TOOLS,
        AGENT_VIRTUAL_DISPLAY_ENABLED to true,
        AGENT_MAIN_RESOURCE_LIMIT to false,
        AGENT_CHILD_RESOURCE_LIMIT to false,
        AGENT_BACKGROUND_RESOURCE_LIMIT to false,
    )

    /** 由 Nexo Runtime 最终裁决、不要求 Xposed 框架在线的开关。 */
    val LOCAL_AGENT_KEYS: Set<String> = setOf(
        AGENT_TERMINAL_TOOLS,
        AGENT_BROWSER_TOOLS,
        AGENT_DEVICE_DIRECT_TOOLS,
        AGENT_DEVICE_SENSITIVE_READ_TOOLS,
        AGENT_DEVICE_SENSITIVE_ACTION_TOOLS,
        AGENT_THINKING_ENABLED,
        AGENT_AUTO_COMPACTION_ENABLED,
        AGENT_SUBAGENT_ENABLED,
        AGENT_VIRTUAL_DISPLAY_ENABLED,
        AGENT_MAIN_RESOURCE_LIMIT,
        AGENT_CHILD_RESOURCE_LIMIT,
        AGENT_BACKGROUND_RESOURCE_LIMIT,
    )
}
