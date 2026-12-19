package io.github.mangi.nexo.agent.tool

import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import android.view.KeyEvent
import io.github.mangi.nexo.agent.context.IndexedPersonalSearch
import io.github.mangi.nexo.agent.context.PersonalContextQueryService
import io.github.mangi.nexo.agent.context.PersonalSearchTools
import io.github.mangi.nexo.agent.context.RootDmpQueryTransport
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.DeviceToolContract
import io.github.mangi.nexo.agent.device.FlashlightController
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.mangi.nexo.agent.phone.PhoneAppTools
import io.github.mangi.nexo.agent.phone.PhoneOperation
import io.github.mangi.nexo.agent.phone.PhoneOperationFailure
import io.github.mangi.nexo.core.AgentLogger
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** 常用设备能力的执行路由；Root 脚本由对应执行器固定生成。 */
class AgentStructuredDeviceTools(
    private val context: Context,
    logger: AgentLogger,
    private val root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean,
    colorOs: () -> Boolean,
    foregroundAction: (String, () -> JSONObject) -> JSONObject,
    private val runIdProvider: () -> String,
    private val otpVault: OtpPlaceholderVault,
    private val smsQueryRunner: (String) -> BoundedRootCommandExecutor.Result,
    notificationHistory: DeviceNotificationAccess,
) {
    private val chatImages = ChatImageSearchTools(root)
    private val colorOsMemoryTools = AgentColorOsMemoryTools(context, root)
    private val personalContextTools = AgentPersonalContextTools(context, notificationHistory)
    private val indexedPersonalContext by lazy {
        PersonalContextQueryService(
            RootDmpQueryTransport(root, DeviceToolContract.appUserId(context))
        )
    }
    private val personalSearch by lazy { IndexedPersonalSearch(indexedPersonalContext) }
    private val phoneApps = PhoneAppTools(context, root, rootAvailable, colorOs)
    private val displaySound =
        DisplaySoundControls(context) { root.execute(it, maxOutputBytes = 32 * 1024) }
    private val systemStates =
        SystemStateControls(context) { root.execute(it, maxOutputBytes = 32 * 1024) }
    private val privateDatabaseTools = AgentPrivateDatabaseTools(context, root)
    private val notifications = DeviceNotificationTools(root, rootAvailable, colorOs, colorOsMemoryTools, notificationHistory)
    private val clock = DeviceClockActions(context, logger, foregroundAction)
    private val diagnostics = DeviceDiagnostics(context, root, rootAvailable)
    private val appInspection = AppInspectionTool(context)
    private val stateMutations =
        DeviceStateMutations(context) { root.execute(it, maxOutputBytes = 32 * 1024) }
    private val logcatQuery = LogcatQuery { root.execute(it, maxOutputBytes = 512 * 1024) }

    fun execute(name: String, args: JSONObject): AgentToolProtocol.ToolResult? {
        val canonical = PersonalSearchTools.canonical(name)
        return try {
            personalSearch.execute(canonical, args)?.let {
                return sensitive(it.toString())
            }
            phoneApps.execute(canonical, args)?.let { native ->
                if (
                    canonical == "search_notes" &&
                        !native.optBoolean("ok") &&
                        native.optString("code") in
                            setOf("PERSONAL_DATA_UNAVAILABLE", "PHONE_PROVIDER_UNAVAILABLE") &&
                        !PhoneOperation.boolean(args, "current_only", false)
                ) {
                    personalSearch.execute(canonical, args, fallback = true)?.let { indexed ->
                        return sensitive(
                            indexed
                                .put("fallback_reason", native.optString("code"))
                                .put("notice", "原始便签来源暂不可读，返回历史索引，不能据此确认最新状态")
                                .toString()
                        )
                    }
                }
                return if (canonical in NORMAL_DEVICE_CONTROL_TOOLS) {
                    text(native.toString())
                } else {
                    sensitive(native.toString())
                }
            }
            personalContextTools.execute(canonical, args)
                ?: privateDatabaseTools.execute(canonical, args)
                ?: chatImages.execute(canonical, args)
                ?: when (canonical) {
                    "get_flashlight" ->
                        text(FlashlightController.get(context).state().toString())
                    "set_flashlight" ->
                        text(
                            FlashlightController.get(context)
                                .set(
                                    PhoneOperation.boolean(args, "enabled"),
                                    DeviceToolContract.appUserId(context),
                                )
                                .toString()
                        )
                    "get_display_state" -> text(displaySound.display().toString())
                    "set_brightness" -> text(displaySound.brightness(args).toString())
                    "set_screen_timeout" -> text(displaySound.timeout(args).toString())
                    "get_sound_state" -> text(displaySound.sound().toString())
                    "set_do_not_disturb" -> text(displaySound.dnd(args).toString())
                    "get_device_state" -> {
                        val target = args.optString("target")
                        if (target in setOf("mobile_data", "night_light"))
                            return text(
                                phoneApps
                                    .execute("get_$target", JSONObject())!!
                                    .put("tool", canonical)
                                    .put("target", target)
                                    .toString()
                            )
                        val state =
                            if (target in setOf("wifi", "bluetooth"))
                                stateMutations.readDeviceState(target)
                            else systemStates.read(target)
                        text(
                            JSONObject()
                                .put("ok", state != null)
                                .put("target", target)
                                .put("enabled", state ?: JSONObject.NULL)
                                .also {
                                    if (state == null)
                                        it.put("code", "STATE_UNAVAILABLE")
                                            .put("message", "无法确认当前开关状态")
                                }
                                .toString()
                        )
                    }
                    "search_system_memories" -> colorOsMemoryTools.search(args)
                    "search_saved_places" -> colorOsMemoryTools.searchSavedPlaces(args)
                    "search_personal_orders" -> notifications.searchPersonalOrders(args)
                    "set_alarm" -> text(clock.setAlarm(args))
                    "set_timer" -> text(clock.setTimer(args))
                    "inspect_app" -> text(appInspection.inspect(args).toString())
                    "device_status" -> text(diagnostics.deviceStatus())
                    "network_info" -> text(diagnostics.networkInfo())
                    "top_memory_apps" -> text(diagnostics.topMemoryApps(args))
                    "top_storage_apps" -> text(diagnostics.topStorageApps(args))
                    "media_control" -> text(mediaControl(args))
                    "set_volume" -> text(stateMutations.setVolume(args))
                    "get_setting" -> sensitive(getSetting(args))
                    "wifi_credentials" -> sensitive(wifiCredentials(args))
                    "recent_notifications" -> sensitive(notifications.recentNotifications(args))
                    "read_sms_code" -> sensitive(readSmsCode(args))
                    "get_logcat" -> text(logcatQuery.execute(args).toString())
                    "set_setting" -> sensitive(stateMutations.setSetting(args))
                    "set_device_state" ->
                        if (args.optString("target") in setOf("mobile_data", "night_light"))
                            text(
                                phoneApps
                                    .execute(
                                        "set_${args.optString("target")}",
                                        JSONObject()
                                            .put("enabled", PhoneOperation.boolean(args, "enabled")),
                                    )!!
                                    .toString()
                            )
                        else text(stateMutations.setDeviceState(args))
                    "app_state_control" -> text(stateMutations.appStateControl(args))
                    else -> null
                }
        } catch (failure: PhoneOperationFailure) {
            val payload = PhoneOperation.failure(failure.code, failure.message ?: "参数无效").toString()
            if (canonical in NORMAL_DEVICE_CONTROL_TOOLS) text(payload) else sensitive(payload)
        }
    }

    private fun mediaControl(args: JSONObject): String {
        val keyCode =
            when (args.getString("action").lowercase(Locale.ROOT)) {
                "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
                "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
                "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
                else -> return PhoneOperation.failure("INVALID_ARGUMENT", "不支持的媒体动作").toString()
            }
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return PhoneOperation.ok("media_control").put("action", args.getString("action")).toString()
    }

    private fun getSetting(args: JSONObject): String {
        val userId = DeviceToolContract.appUserId(context)
        DeviceToolContract.userScopeError(args, userId)?.let {
            return it.toString()
        }
        val namespace = args.getString("namespace").lowercase(Locale.ROOT)
        val key = args.getString("key")
        if (!DeviceToolContract.validSetting(namespace, key))
            return PhoneOperation.failure("INVALID_ARGUMENT", "设置命名空间或键格式无效").toString()
        var publicReadFailure: String? = null
        val publicValue =
            try {
                when (namespace) {
                    "system" -> Settings.System.getString(context.contentResolver, key)
                    "secure" -> Settings.Secure.getString(context.contentResolver, key)
                    "global" -> Settings.Global.getString(context.contentResolver, key)
                    else -> null
                }
            } catch (_: SecurityException) {
                publicReadFailure = "SETTING_ACCESS_DENIED"
                null
            } catch (_: RuntimeException) {
                publicReadFailure = "SETTING_READ_FAILED"
                null
            }
        if (publicReadFailure != null && !rootAvailable()) {
            return PhoneOperation.failure(publicReadFailure, "系统不允许读取此设置，或设置服务暂不可用").toString()
        }
        val rootValue =
            if (publicValue == null && rootAvailable())
                root.execute(
                    "settings --user $userId get ${DeviceToolContract.quote(namespace)} ${DeviceToolContract.quote(key)}"
                )
            else null
        if (publicReadFailure != null && rootValue?.ok != true) {
            return PhoneOperation.failure(publicReadFailure, "系统不允许读取此设置，或设置服务暂不可用").toString()
        }
        if (rootValue != null && !rootValue.ok) return deviceRootError(rootValue)
        if (rootValue?.truncated == true)
            return PhoneOperation.failure("SETTING_VALUE_TRUNCATED", "设置值超过读取上限，无法返回完整值").toString()
        val value =
            publicValue
                ?: rootValue
                    ?.takeIf { it.ok }
                    ?.stdout
                    ?.removeSuffix("\n")
                    ?.takeUnless { it == "null" }
        return PhoneOperation.ok("get_setting")
            .put("user_id", userId)
            .put("scope", if (namespace == "global") "device" else "app_user")
            .put("namespace", namespace)
            .put("key", key)
            .put("value", value ?: JSONObject.NULL)
            .toString()
    }

    private fun wifiCredentials(args: JSONObject): String {
        val requestedSsid = args.optString("ssid").trim().trim('"')
        val result =
            root.execute(
                "cat /data/misc/apexdata/com.android.wifi/WifiConfigStore.xml",
                maxOutputBytes = 2 * 1024 * 1024,
            )
        if (!result.ok) return deviceRootError(result)
        val networks =
            NETWORK_BLOCK.findAll(result.stdout)
                .mapNotNull { match ->
                    val block = match.value
                    val ssid =
                        XML_SSID.find(block)?.groupValues?.get(1)?.decodeXml()?.trim('"')
                            ?: return@mapNotNull null
                    val password =
                        XML_PSK.find(block)
                            ?.groupValues
                            ?.get(1)
                            ?.decodeXml()
                            ?.trim('"')
                            ?.takeUnless { it == "null" }
                    JSONObject().put("ssid", ssid).put("password", password ?: JSONObject.NULL)
                }
                .filter {
                    requestedSsid.isBlank() ||
                        it.optString("ssid").equals(requestedSsid, ignoreCase = true)
                }
                .distinctBy {
                    it.optString("ssid").lowercase(Locale.ROOT)
                }
                .take(args.optInt("limit", 20).coerceIn(1, 50))
                .toList()
        return PhoneOperation.ok("wifi_credentials")
            .put("items", JSONArray(networks))
            .put("count", networks.size)
            .toString()
    }

    private fun readSmsCode(args: JSONObject): String {
        val maxAgeMinutes = args.optInt("max_age_minutes", 10).coerceIn(1, 1_440)
        val displayToUser = args.optBoolean("display_to_user", false)
        val runId = SmsCodeResult.runKey(runIdProvider())
        val result = smsQueryRunner(
            "content query --uri content://sms/inbox --projection address:body:date --sort 'date DESC'",
        )
        if (!result.ok) return deviceRootError(result)
        return SmsCodeResult.encode(result.stdout, runId, displayToUser, maxAgeMinutes, otpVault)
    }

    private fun String.decodeXml(): String =
        replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")

    private fun text(content: String) = AgentToolProtocol.ToolResult(content)

    private fun sensitive(content: String) =
        AgentToolProtocol.ToolResult(content = content, sensitive = true)

    private companion object {
        val NORMAL_DEVICE_CONTROL_TOOLS = setOf(
            "get_flashlight",
            "set_flashlight",
            "get_display_state",
            "set_brightness",
            "set_screen_timeout",
            "get_sound_state",
            "set_sound_mode",
            "set_do_not_disturb",
            "get_device_state",
            "set_device_state",
            "get_mobile_data",
            "set_mobile_data",
            "get_night_light",
            "set_night_light",
            "get_hotspot",
            "set_hotspot",
            "get_logcat",
        )
        val NETWORK_BLOCK = Regex("<Network>.*?</Network>", setOf(RegexOption.DOT_MATCHES_ALL))
        val XML_SSID = Regex("""<string name="SSID">(.*?)</string>""")
        val XML_PSK = Regex("""<string name="PreSharedKey">(.*?)</string>""")
    }
}

internal fun deviceRootError(result: BoundedRootCommandExecutor.Result): String {
    val code =
        when {
            result.errorCode.isNotBlank() -> result.errorCode
            result.timedOut -> "ROOT_COMMAND_TIMEOUT"
            else -> "ROOT_COMMAND_FAILED"
        }
    return PhoneOperation.failure(code, "Root 系统接口执行失败（exit=${result.exitCode}）").toString()
}
