package io.github.mangi.nexo.agent.tool

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.phone.PhoneOperation
import org.json.JSONArray
import org.json.JSONObject

internal class DeviceDiagnostics(
    private val context: Context,
    private val root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean,
) {
    fun deviceStatus(): String {
        val battery = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val activity = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(activity::getMemoryInfo)
        val storage = StatFs(Environment.getDataDirectory().absolutePath)
        return JSONObject()
            .put("ok", true)
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("android_version", Build.VERSION.RELEASE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("security_patch", Build.VERSION.SECURITY_PATCH)
            .put("uptime_ms", SystemClock.elapsedRealtime())
            .put(
                "battery_percent",
                battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
            )
            .put("charging", battery.isCharging)
            .put("memory_available_bytes", memory.availMem)
            .put("memory_total_bytes", memory.totalMem)
            .put("storage_available_bytes", storage.availableBytes)
            .put("storage_total_bytes", storage.totalBytes)
            .toString()
    }

    @Suppress("DEPRECATION")
    fun networkInfo(): String {
        val connectivity =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.activeNetwork
        val capabilities = network?.let(connectivity::getNetworkCapabilities)
        val transports =
            JSONArray().also { array ->
                if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true)
                    array.put("wifi")
                if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true)
                    array.put("cellular")
                if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true)
                    array.put("ethernet")
                if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
                    array.put("vpn")
            }
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val info = runCatching { wifi.connectionInfo }.getOrNull()
        val rootWifiStatus =
            if (rootAvailable())
                root
                    .execute("cmd wifi status", maxOutputBytes = 32 * 1024)
                    .takeIf { it.ok }
                    ?.stdout
                    .orEmpty()
            else ""
        val fallbackSsid =
            WIFI_STATUS_SSID.find(rootWifiStatus)?.groupValues?.get(1)?.trim()?.trim('"')
        val fallbackRssi = WIFI_STATUS_RSSI.find(rootWifiStatus)?.groupValues?.get(1)?.toIntOrNull()
        return JSONObject()
            .put("ok", true)
            .put("connected", capabilities != null)
            .put(
                "validated",
                capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            )
            .put(
                "metered",
                capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true,
            )
            .put("transports", transports)
            .put("wifi_enabled", wifi.isWifiEnabled)
            .also { result ->
                val ssid =
                    info?.ssid?.takeUnless { it == WifiManager.UNKNOWN_SSID }?.trim('"')
                        ?: fallbackSsid
                val rssi = info?.rssi?.takeUnless { it == -127 } ?: fallbackRssi
                ssid?.let { result.put("ssid", it) }
                rssi?.let { result.put("rssi_dbm", it) }
            }
            .toString()
    }

    fun topMemoryApps(args: JSONObject): String {
        val limit = args.optInt("limit", 10).coerceIn(1, 30)
        val result = root.execute("ps -A -o PID,RSS,NAME", maxOutputBytes = 512 * 1024)
        if (!result.ok) return deviceRootError(result)
        val items =
            result.stdout
                .lineSequence()
                .mapNotNull { line ->
                    val parts = line.trim().split(Regex("\\s+"), limit = 3)
                    if (parts.size != 3) return@mapNotNull null
                    val pid = parts[0].toIntOrNull() ?: return@mapNotNull null
                    val rssKb = parts[1].toLongOrNull() ?: return@mapNotNull null
                    ProcessUsage(pid, rssKb, parts[2])
                }
                .sortedByDescending(ProcessUsage::rssKb)
                .take(limit)
                .toList()
        return PhoneOperation.ok("top_memory_apps")
            .put(
                "items",
                JSONArray().also { array ->
                    items.forEach {
                        array.put(
                            JSONObject()
                                .put("pid", it.pid)
                                .put("process", it.name)
                                .put("rss_bytes", it.rssKb * 1024L)
                        )
                    }
                },
            )
            .put("truncated", result.truncated)
            .toString()
    }

    fun topStorageApps(args: JSONObject): String {
        val limit = args.optInt("limit", 10).coerceIn(1, 30)
        val result =
            root.execute(
                "dumpsys diskstats",
                timeoutMillis = 20_000L,
                maxOutputBytes = 2 * 1024 * 1024,
            )
        if (!result.ok) return deviceRootError(result)
        val packages = parseJsonArrayLine(result.stdout, "Package Names:")
        val appSizes = parseLongArrayLine(result.stdout, "App Sizes:")
        val dataSizes = parseLongArrayLine(result.stdout, "App Data Sizes:")
        val cacheSizes = parseLongArrayLine(result.stdout, "Cache Sizes:")
        if (packages == null || appSizes == null || dataSizes == null || cacheSizes == null) {
            return PhoneOperation.failure("STORAGE_STATS_UNAVAILABLE", "系统未返回可解析的应用存储统计").toString()
        }
        val items =
            (0 until packages.length())
                .mapNotNull { index ->
                    val packageName =
                        packages.optString(index).takeIf(String::isNotBlank)
                            ?: return@mapNotNull null
                    StorageUsage(
                        packageName = packageName,
                        appBytes = appSizes.getOrElse(index) { 0L },
                        dataBytes = dataSizes.getOrElse(index) { 0L },
                        cacheBytes = cacheSizes.getOrElse(index) { 0L },
                    )
                }
                .sortedByDescending(StorageUsage::totalBytes)
                .take(limit)
        return PhoneOperation.ok("top_storage_apps")
            .put(
                "items",
                JSONArray().also { array ->
                    items.forEach {
                        array.put(
                            JSONObject()
                                .put("package_name", it.packageName)
                                .put("total_bytes", it.totalBytes)
                                .put("app_bytes", it.appBytes)
                                .put("data_bytes", it.dataBytes)
                                .put("cache_bytes", it.cacheBytes)
                        )
                    }
                },
            )
            .toString()
    }

    private fun parseJsonArrayLine(source: String, prefix: String): JSONArray? =
        source
            .lineSequence()
            .firstOrNull { it.startsWith(prefix) }
            ?.substringAfter(prefix)
            ?.trim()
            ?.let { runCatching { JSONArray(it) }.getOrNull() }

    private fun parseLongArrayLine(source: String, prefix: String): List<Long>? {
        val array = parseJsonArrayLine(source, prefix) ?: return null
        return (0 until array.length()).map { array.optLong(it) }
    }

    private data class ProcessUsage(val pid: Int, val rssKb: Long, val name: String)

    private data class StorageUsage(
        val packageName: String,
        val appBytes: Long,
        val dataBytes: Long,
        val cacheBytes: Long,
    ) {
        val totalBytes: Long
            get() = appBytes + dataBytes + cacheBytes
    }

    private companion object {
        val WIFI_STATUS_SSID = Regex("""\bSSID:\s*([^,\r\n]+)""")
        val WIFI_STATUS_RSSI = Regex("""\bRSSI:\s*(-?\d+)""")
    }
}
