package io.github.mangi.nexo.agent.cli

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.mcp.McpServerManager
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Registers all P0-① host AI, hardware, connector bus, clipboard, share, and schedule CLI namespaces.
 */
internal object NexoCliHostSuperpowers {
    fun registerAll(
        context: Context,
        registry: CliBridgeRegistry = NexoCliBridgeRegistryImpl.shared,
        artifactBus: ArtifactBus = NexoArtifactBus.shared,
    ) {
        val app = context.applicationContext
        if (registry.resolve("llm") == null) registry.register(LlmCliBridgeHandler(context = app))
        if (registry.resolve("embed") == null) registry.register(EmbedCliBridgeHandler(context = app))
        if (registry.resolve("speech") == null) registry.register(SpeechCliBridgeHandler(context = app, artifactBus = artifactBus))
        if (registry.resolve("vision") == null) registry.register(VisionCliBridgeHandler(context = app))
        if (registry.resolve("bus") == null) registry.register(BusCliBridgeHandler(context = app))
        if (registry.resolve("device") == null) registry.register(DeviceCliBridgeHandler(context = app))
        if (registry.resolve("clipboard") == null) registry.register(ClipboardCliBridgeHandler(context = app))
        if (registry.resolve("share") == null) registry.register(ShareCliBridgeHandler(context = app, artifactBus = artifactBus))
        if (registry.resolve("schedule") == null) registry.register(ScheduleCliBridgeHandler(context = app))
        if (registry.resolve("app") == null) registry.register(AppCliBridgeHandler(context = app))
        if (registry.resolve("intent") == null) registry.register(IntentCliBridgeHandler(context = app))
        NexoCliExpandedHandlers.registerAll(context = app, registry = registry)
    }

    fun wrapMcpHandlerWithCall(
        context: Context,
        baseMcpHandler: CliBridgeHandler,
    ): CliBridgeHandler = McpWithCallCliBridgeHandler(
        delegate = baseMcpHandler,
        mcpCaller = { serverId, toolName, args ->
            McpServerManager.callTool(serverId, toolName, args)
        },
    )
}

internal class DeviceCliBridgeHandler(
    private val context: Context? = null,
    private val statusProvider: (() -> JSONObject)? = null,
    private val networkProvider: (() -> JSONObject)? = null,
    private val batteryProvider: (() -> JSONObject)? = null,
    private val structuredRunner: (suspend (toolName: String, args: JSONObject) -> JSONObject)? = null,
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

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = runCatching {
        when (request.action) {
            "status" -> CliBridgeResponse.ok((statusProvider?.invoke() ?: readStatus()).toString())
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
    }.getOrElse { err ->
        CliBridgeResponse.error("DEVICE_INFO_FAILED", err.message ?: "Device info unavailable")
    }

    private suspend fun runStructured(toolName: String, args: JSONObject, runId: String?): CliBridgeResponse {
        val payload = structuredRunner?.invoke(toolName, args)
            ?: CliStructuredDeviceHost.execute(requireNotNull(context) { "Device context unavailable" }, toolName, args, runId)
        return CliStructuredDeviceHost.toCliResponse(payload, "DEVICE_ACTION_FAILED")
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
        val sticky = runCatching { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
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

internal class ClipboardCliBridgeHandler(
    private val context: Context? = null,
    private val reader: (() -> String?)? = null,
    private val writer: ((String) -> Boolean)? = null,
) : CliBridgeHandler {
    override val namespace: String = "clipboard"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand(
            namespace = "clipboard",
            action = "get",
            summary = "Read Android system clipboard text (PRIVATE_READ_ONLY; Option B RL4 tracked)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ),
        CliBridgeCommand(
            namespace = "clipboard",
            action = "set",
            summary = "Write text to Android system clipboard",
            effectClass = EffectClass.REVERSIBLE_WRITE,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "get" -> runCatching {
            val text = if (reader != null) reader.invoke() else readHostClipboard()
            val payload = JSONObject()
                .put("has_text", !text.isNullOrEmpty())
                .put("text", text.orEmpty())
                .put("data_sensitivity", DataSensitivity.PRIVATE_READ_ONLY.wireValue)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("CLIPBOARD_READ_FAILED", err.message ?: "Clipboard read unavailable")
        }

        "set" -> {
            val text = (request.args["text"] ?: request.positional.joinToString(" ").ifBlank { request.args["stdin"].orEmpty() })
            if (text.isEmpty()) {
                return CliBridgeResponse.error("MISSING_TEXT", "Usage: nexo clipboard set <text>")
            }
            if (text.length > MAX_CLIPBOARD_CHARS) {
                return CliBridgeResponse.error("CLIPBOARD_TOO_LARGE", "Clipboard text exceeds 256 KiB limit")
            }
            runCatching {
                val ok = writer?.invoke(text) ?: writeHostClipboard(text)
                if (!ok) return CliBridgeResponse.error("CLIPBOARD_WRITE_FAILED", "Unable to write system clipboard")
                CliBridgeResponse.ok(JSONObject().put("written", true).put("length", text.length).toString())
            }.getOrElse { err ->
                CliBridgeResponse.error("CLIPBOARD_WRITE_FAILED", err.message ?: "Clipboard write failed")
            }
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported clipboard action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private fun readHostClipboard(): String? = runOnMainSync {
        val ctx = requireNotNull(context) { "Clipboard context unavailable" }
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runOnMainSync null
        val clip = cm.primaryClip ?: return@runOnMainSync null
        if (clip.itemCount <= 0) return@runOnMainSync null
        clip.getItemAt(0).coerceToText(ctx)?.toString()
    }

    private fun writeHostClipboard(text: String): Boolean = runOnMainSync {
        val ctx = requireNotNull(context) { "Clipboard context unavailable" }
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runOnMainSync false
        cm.setPrimaryClip(ClipData.newPlainText("Nexo CLI", text))
        true
    } ?: false

    private fun <T> runOnMainSync(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val ref = AtomicReference<Result<T>>()
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            ref.set(runCatching(block))
            latch.countDown()
        }
        check(latch.await(2, TimeUnit.SECONDS)) { "Clipboard main thread timed out" }
        return ref.get()?.getOrThrow()
    }

    private companion object {
        const val MAX_CLIPBOARD_CHARS = 256 * 1024
    }
}

internal class ShareCliBridgeHandler(
    private val context: Context? = null,
    private val artifactBus: ArtifactBus = NexoArtifactBus.shared,
    private val shareExecutor: ((target: String, label: String?, launchIntent: Boolean, runId: String?) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "share"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("share", "send", "Deliver a workspace file or text into NexoArtifactBus and optional Android share sheet", EffectClass.REVERSIBLE_WRITE),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        if (request.action != "send") {
            return CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported share action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
        val target = (request.args["path"] ?: request.args["text"] ?: request.positional.joinToString(" ").ifBlank { request.args["stdin"].orEmpty() }).trim()
        if (target.isBlank()) {
            return CliBridgeResponse.error("MISSING_TARGET", "Usage: nexo share <workspace-file-or-text> [--label <name>] [--intent]")
        }
        val label = request.args["label"]?.trim()?.takeIf(String::isNotEmpty)
        val launchIntent = request.args["intent"].equals("true", ignoreCase = true)
        return runCatching {
            val payload = shareExecutor?.invoke(target, label, launchIntent, request.runId)
                ?: executeHostShare(target, label, launchIntent, request.runId)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("SHARE_FAILED", err.message ?: "Share delivery failed")
        }
    }

    private fun executeHostShare(target: String, label: String?, launchIntent: Boolean, runId: String?): JSONObject {
        val ctx = requireNotNull(context) { "Share context unavailable" }
        val existingFile = NexoCliWorkspacePathResolver.resolveExistingWorkspaceFile(ctx, target)
        if (existingFile != null) {
            val effectiveLabel = label ?: existingFile.name
            val mime = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(existingFile.extension.lowercase(Locale.ROOT))
                ?: "application/octet-stream"
            val guestPath = NexoCliWorkspacePathResolver.toGuestPath(ctx, existingFile) ?: target
            val handle = ArtifactBusEndpointBridges.registerWorkspaceFile(
                bus = artifactBus,
                hostPath = existingFile.absolutePath,
                guestPath = guestPath,
                label = effectiveLabel,
                runId = runId,
                mimeType = mime,
                sizeBytes = existingFile.length(),
                metadata = mapOf("source" to "nexo_cli_share"),
                workspaceRoot = NexoCliWorkspacePathResolver.workspaceRoot(ctx).absolutePath,
            )
            val contentUri = runCatching {
                FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", existingFile)
            }.getOrNull()
            var intentLaunched = false
            if (launchIntent && contentUri != null) {
                intentLaunched = runCatching {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, contentUri)
                        putExtra(Intent.EXTRA_TITLE, effectiveLabel)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    ctx.startActivity(Intent.createChooser(send, effectiveLabel).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }.getOrDefault(false)
            }
            return JSONObject()
                .put("kind", "file")
                .put("handle_id", handle.id)
                .put("label", effectiveLabel)
                .put("guest_path", guestPath)
                .put("host_path", existingFile.absolutePath)
                .put("mime_type", mime)
                .put("bytes", existingFile.length())
                .put("content_uri", contentUri?.toString() ?: JSONObject.NULL)
                .put("shared_via_intent", intentLaunched)
        }

        val sharedDir = File(NexoCliWorkspacePathResolver.workspaceRoot(ctx), "shared").apply { mkdirs() }
        val fileName = (label?.replace(Regex("[^A-Za-z0-9._-]"), "_")?.take(48)?.ifBlank { null }
            ?: "share-${System.currentTimeMillis()}") + ".txt"
        val outFile = File(sharedDir, fileName)
        outFile.writeText(target, Charsets.UTF_8)
        val guestPath = NexoCliWorkspacePathResolver.toGuestPath(ctx, outFile) ?: "/workspace/shared/$fileName"
        val handle = ArtifactBusEndpointBridges.registerWorkspaceFile(
            bus = artifactBus,
            hostPath = outFile.absolutePath,
            guestPath = guestPath,
            label = label ?: fileName,
            runId = runId,
            mimeType = "text/plain",
            sizeBytes = outFile.length(),
            metadata = mapOf("source" to "nexo_cli_share_text"),
            workspaceRoot = NexoCliWorkspacePathResolver.workspaceRoot(ctx).absolutePath,
        )
        var intentLaunched = false
        if (launchIntent) {
            intentLaunched = runCatching {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, target)
                    label?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
                }
                ctx.startActivity(Intent.createChooser(send, label ?: "Nexo Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
        }
        return JSONObject()
            .put("kind", "text")
            .put("handle_id", handle.id)
            .put("label", label ?: fileName)
            .put("guest_path", guestPath)
            .put("text_length", target.length)
            .put("shared_via_intent", intentLaunched)
    }
}

internal class ScheduleCliBridgeHandler(
    private val context: Context? = null,
    private val lister: (suspend (activeOnly: Boolean) -> JSONArray)? = null,
) : CliBridgeHandler {
    override val namespace: String = "schedule"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("schedule", "list", "List scheduled automation tasks configured in Nexo", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        if (request.action != "list") {
            return CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported schedule action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
        val activeOnly = request.args["active_only"].equals("true", ignoreCase = true) ||
            request.args["active-only"].equals("true", ignoreCase = true)
        return runCatching {
            val rows = lister?.invoke(activeOnly) ?: loadSchedules(activeOnly)
            CliBridgeResponse.ok(JSONObject().put("count", rows.length()).put("schedules", rows).toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("SCHEDULE_LIST_FAILED", err.message ?: "Schedule repository unavailable")
        }
    }

    private suspend fun loadSchedules(activeOnly: Boolean): JSONArray = withContext(Dispatchers.IO) {
        val ctx = requireNotNull(context) { "Schedule context unavailable" }
        val dao = AgentTaskDatabase.get(ctx).agentTaskDao()
        val definitions = dao.definitionsNow().associateBy { it.id }
        val schedules = dao.schedulesNow().filter { !activeOnly || !it.paused }
        JSONArray().apply {
            schedules.forEach { schedule ->
                put(
                    JSONObject()
                        .put("schedule_id", schedule.id)
                        .put("definition_id", schedule.definitionId)
                        .put("title", definitions[schedule.definitionId]?.title.orEmpty())
                        .put("kind", schedule.kind.name)
                        .put("paused", schedule.paused)
                        .put("next_run_at", schedule.nextRunAt ?: JSONObject.NULL),
                )
            }
        }
    }
}
