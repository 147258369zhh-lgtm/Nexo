package io.github.mangi.nexo.agent.tool

/** The same refusal code used by catalog projection, paired with a non-executing recovery path. */
data class ToolCapabilityDenial(val code: String, val layer: String, val settingAction: String?, val guidance: String) {
    fun toJson(): org.json.JSONObject = org.json.JSONObject().put("ok", false).put("code", code)
        .put("permission_layer", layer).put("executed", false).put("message", guidance)
        .put("settings_action", settingAction ?: org.json.JSONObject.NULL)

    companion object {
        fun from(code: String): ToolCapabilityDenial {
            val (layer, action, text) = when {
                code.startsWith("ANDROID_PERMISSION_REQUIRED:") || code in setOf("CALENDAR_PERMISSION_REQUIRED", "LOCATION_PERMISSION_REQUIRED") ->
                    Triple("android_runtime", android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "Android 未授予所需权限。请到 Nexo 的应用权限页核对，本次未执行。")
                code == "ACCESSIBILITY_UNAVAILABLE" -> Triple("android_special", android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS, "无障碍服务未连接。本次未执行。")
                code == "NOTIFICATION_ACCESS_REQUIRED" -> Triple("android_special", android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, "Android 尚未允许读取通知。本次未执行。")
                code == "APP_USAGE_ACCESS_REQUIRED" -> Triple("android_special", android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS, "Android 尚未允许读取应用使用情况。本次未执行。")
                code == "NOTIFICATION_POLICY_ACCESS_REQUIRED" -> Triple("android_special", android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, "Android 尚未授予勿扰模式控制权限。本次未执行。")
                code == "GLOBAL_TOOL_BOUNDARY_DENIED" -> Triple("nexo_boundary", null, "Nexo 的全局工具边界已关闭此工具。Android 授权不会改变这个设置；本次未执行。")
                code == "ROOT_REQUIRED" || code == "LSPOSED_REQUIRED" -> Triple("device", null, "设备未提供此工具所需的增强能力；普通 Android 授权不能替代。本次未执行。")
                else -> Triple("device", null, "该工具在当前设备或配置中不可用。本次未执行。")
            }
            return ToolCapabilityDenial(code, layer, action, text)
        }
    }
}
