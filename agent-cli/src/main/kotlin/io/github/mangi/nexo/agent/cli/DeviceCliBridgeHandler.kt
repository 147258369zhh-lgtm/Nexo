package io.github.mangi.nexo.agent.cli

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

class DeviceCliBridgeHandler(
    private val context: Context? = null,
    private val statusProvider: (() -> JSONObject)? = null,
    private val networkProvider: (() -> JSONObject)? = null,
    private val batteryProvider: (() -> JSONObject)? = null,
    private val virtualDisplayStatus: ((String?) -> JSONObject)? = null,
    private val structuredRunner: suspend (toolName: String, args: JSONObject, runId: String?) -> JSONObject =
        { _, _, _ -> error("Device context unavailable") },
) : CliBridgeHandler {
    override val namespace: String = "device"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("device", "status", "Inspect Android device model, OS, memory, storage, and battery", EffectClass.READ),
        CliBridgeCommand("device", "network", "Inspect Android network connectivity and active transports", EffectClass.READ),
        CliBridgeCommand("device", "battery", "Inspect Android battery percentage, charging state, and health", EffectClass.READ),
        CliBridgeCommand("device", "env", "Inspect screen lock, ringer mode, DND filter, audio outputs, and displays", EffectClass.READ),
        CliBridgeCommand("device", "memory-apps", "Inspect top memory-consuming Android apps", EffectClass.READ),
        CliBridgeCommand("device", "storage-apps", "Inspect top storage-consuming Android apps", EffectClass.READ),
        CliBridgeCommand("device", "alarms", "List configured alarms on the device", EffectClass.READ),
        CliBridgeCommand("device", "display", "Inspect display brightness and screen timeout settings", EffectClass.READ),
        CliBridgeCommand("device", "sound", "Inspect audio stream volumes, ringer, and DND state", EffectClass.READ),
        CliBridgeCommand("device", "flashlight", "Inspect current flashlight state", EffectClass.READ),
        CliBridgeCommand("device", "inspect-app", "Inspect package version, permissions, and install source for an installed app", EffectClass.READ),
        CliBridgeCommand(
            namespace = "device",
            action = "logcat",
            summary = "Query recent Android logcat entries (PRIVATE_READ_ONLY; RL4 tracked)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ),
        CliBridgeCommand("device", "set-flashlight", "Turn device flashlight on or off", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand("device", "set-volume", "Adjust device audio stream volume", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand("device", "set-brightness", "Adjust screen brightness or adaptive brightness", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand("device", "set-dnd", "Enable or disable Do Not Disturb mode", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand("device", "set-alarm", "Set a device alarm clock", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand("device", "set-timer", "Start a device countdown timer", EffectClass.REVERSIBLE_WRITE),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = cliResult {
        when (request.action) {
            "status" -> {
                val status = statusProvider?.invoke() ?: readStatus()
                virtualDisplayStatus?.let { status.put("virtual_display", it(request.runId)) }
                CliBridgeResponse.ok(status.toString())
            }
            "network" -> CliBridgeResponse.ok((networkProvider?.invoke() ?: readNetwork()).toString())
            "battery" -> CliBridgeResponse.ok((batteryProvider?.invoke() ?: readBattery()).toString())
            "env" -> runStructured("get_device_environment", JSONObject(), request.runId)
            "memory-apps" -> {
                val args = JSONObject().put("limit", request.args["limit"]?.toIntOrNull()?.coerceIn(1, 50) ?: 10)
                runStructured("top_memory_apps", args, request.runId)
            }
            "storage-apps" -> {
                val args = JSONObject().put("limit", request.args["limit"]?.toIntOrNull()?.coerceIn(1, 50) ?: 10)
                runStructured("top_storage_apps", args, request.runId)
            }
            "alarms" -> runStructured("list_alarms", JSONObject(), request.runId)
            "display" -> runStructured("get_display_state", JSONObject(), request.runId)
            "sound" -> runStructured("get_sound_state", JSONObject(), request.runId)
            "flashlight" -> runStructured("get_flashlight", JSONObject(), request.runId)
            "inspect-app" -> {
                val pkg = (request.args["package"] ?: request.args["package_name"] ?: request.positional.firstOrNull().orEmpty()).trim()
                if (pkg.isBlank()) {
                    return CliBridgeResponse.error("MISSING_PACKAGE", "Usage: nexo device inspect-app <package_name>")
                }
                runStructured("inspect_app", JSONObject().put("package_name", pkg), request.runId)
            }
            "logcat" -> {
                val args = JSONObject()
                request.args["tag"]?.takeIf(String::isNotBlank)?.let { args.put("tag", it) }
                request.args["query"]?.takeIf(String::isNotBlank)?.let { args.put("query", it) }
                request.args["lines"]?.toIntOrNull()?.let { args.put("lines", it.coerceIn(1, 500)) }
                request.args["level"]?.takeIf(String::isNotBlank)?.let { args.put("level", it) }
                runStructured("get_logcat", args, request.runId)
            }
            "set-flashlight" -> {
                val raw = (request.args["enabled"] ?: request.positional.firstOrNull().orEmpty()).trim().lowercase(Locale.ROOT)
                val enabled = when (raw) {
                    "true", "on", "1", "yes" -> true
                    "false", "off", "0", "no" -> false
                    else -> return CliBridgeResponse.error("INVALID_ENABLED", "Usage: nexo device set-flashlight <on|off>")
                }
                runStructured("set_flashlight", JSONObject().put("enabled", enabled), request.runId)
            }
            "set-volume" -> {
                val stream = (request.args["stream"] ?: request.positional.getOrNull(0) ?: "media").trim()
                val level = (request.args["level"] ?: request.args["percent"] ?: request.positional.getOrNull(1))?.toIntOrNull()
                    ?: return CliBridgeResponse.error("MISSING_LEVEL", "Usage: nexo device set-volume --stream <media|ring|alarm|notification> --level <0-100>")
                val args = JSONObject()
                    .put("stream", stream)
                    .put("percent", level.coerceIn(0, 100))
                    .put("level", level.coerceIn(0, 100))
                runStructured("set_volume", args, request.runId)
            }
            "set-brightness" -> {
                val args = JSONObject()
                val level = (request.args["level"] ?: request.args["percent"] ?: request.positional.firstOrNull())?.toIntOrNull()
                val autoRaw = request.args["auto"]?.trim()?.lowercase(Locale.ROOT)
                if (level == null && autoRaw == null) {
                    return CliBridgeResponse.error("MISSING_BRIGHTNESS", "Usage: nexo device set-brightness --level <0-100> [--auto true|false]")
                }
                level?.let { args.put("percent", it.coerceIn(0, 100)).put("level", it.coerceIn(0, 100)) }
                if (autoRaw != null) args.put("auto", autoRaw in setOf("true", "on", "1"))
                runStructured("set_brightness", args, request.runId)
            }
            "set-dnd" -> {
                val raw = (request.args["mode"] ?: request.args["enabled"] ?: request.positional.firstOrNull().orEmpty()).trim().lowercase(Locale.ROOT)
                if (raw.isBlank()) {
                    return CliBridgeResponse.error("MISSING_DND_MODE", "Usage: nexo device set-dnd <on|off|alarms|priority|none>")
                }
                val args = JSONObject()
                when (raw) {
                    "on", "true", "1" -> args.put("enabled", true).put("mode", "priority")
                    "off", "false", "0" -> args.put("enabled", false).put("mode", "off")
                    else -> args.put("mode", raw).put("enabled", raw != "off")
                }
                runStructured("set_do_not_disturb", args, request.runId)
            }
            "set-alarm" -> {
                val hour = request.args["hour"]?.toIntOrNull()
                val minute = request.args["minute"]?.toIntOrNull()
                if (hour == null || minute == null) {
                    return CliBridgeResponse.error("MISSING_TIME", "Usage: nexo device set-alarm --hour <0-23> --minute <0-59> [--label <text>]")
                }
                val args = JSONObject().put("hour", hour.coerceIn(0, 23)).put("minute", minute.coerceIn(0, 59))
                request.args["label"]?.takeIf(String::isNotBlank)?.let { args.put("label", it) }
                runStructured("set_alarm", args, request.runId)
            }
            "set-timer" -> {
                val seconds = (request.args["seconds"] ?: request.positional.firstOrNull())?.toIntOrNull()
                if (seconds == null || seconds <= 0) {
                    return CliBridgeResponse.error("MISSING_SECONDS", "Usage: nexo device set-timer --seconds <N> [--label <text>]")
                }
                val args = JSONObject().put("seconds", seconds)
                request.args["label"]?.takeIf(String::isNotBlank)?.let { args.put("label", it) }
                runStructured("set_timer", args, request.runId)
            }
            else -> CliBridgeResponse.error(
                "UNKNOWN_ACTION",
                "Unsupported device action: ${request.action}",
                CliBridgeResponse.EXIT_NOT_FOUND,
            )
        }
    }.getOrElse {
        CliBridgeResponse.error("DEVICE_INFO_FAILED", "Device info unavailable")
    }

    private suspend fun runStructured(toolName: String, args: JSONObject, runId: String?): CliBridgeResponse {
        val payload = structuredRunner(toolName, args, runId)
        return CliDeviceResponse.toCliResponse(payload, "DEVICE_ACTION_FAILED")
    }

    private fun readStatus(): JSONObject {
        val ctx = requireNotNull(context) { "Device context unavailable" }
        val battery = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val activity = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also(activity::getMemoryInfo)
        val storage = StatFs(Environment.getDataDirectory().absolutePath)
        return JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("android_version", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("security_patch", Build.VERSION.SECURITY_PATCH)
            .put("uptime_ms", SystemClock.elapsedRealtime())
            .put("battery_percent", battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            .put("charging", battery.isCharging)
            .put("memory_available_bytes", mem.availMem)
            .put("memory_total_bytes", mem.totalMem)
            .put("storage_available_bytes", storage.availableBytes)
            .put("storage_total_bytes", storage.totalBytes)
    }

    @Suppress("DEPRECATION")
    private fun readNetwork(): JSONObject {
        val ctx = requireNotNull(context) { "Device context unavailable" }
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.activeNetwork?.let(cm::getNetworkCapabilities)
        val transports = JSONArray().apply {
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) put("wifi")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) put("cellular")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) put("ethernet")
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) put("vpn")
        }
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        return JSONObject()
            .put("connected", caps != null)
            .put("validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            .put("metered", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true)
            .put("transports", transports)
            .put("wifi_enabled", wifi?.isWifiEnabled ?: false)
    }

    private fun readBattery(): JSONObject {
        val ctx = requireNotNull(context) { "Device context unavailable" }
        val battery = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val sticky = cliResult { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val percent = if (level >= 0 && scale > 0) (level * 100) / scale else battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val tempTenths = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val voltageMv = sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val plugged = sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        return JSONObject()
            .put("percent", percent)
            .put("charging", battery.isCharging)
            .put("plugged", plugged != 0)
            .apply {
                if (tempTenths != Int.MIN_VALUE) put("temperature_c", tempTenths / 10.0)
                if (voltageMv > 0) put("voltage_mv", voltageMv)
            }
    }
}
