package io.github.mangi.nexo.agent.plugin2

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

data class MiniAppLocationSnapshot(
    val lat: Double,
    val lng: Double,
    val accuracyMeters: Float,
    val provider: String,
    val timestampMs: Long,
    val gcj02Lat: Double,
    val gcj02Lng: Double,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("lat", lat)
        .put("lng", lng)
        .put("accuracyMeters", accuracyMeters.toDouble())
        .put("provider", provider)
        .put("timestampMs", timestampMs)
        .put("gcj02Lat", gcj02Lat)
        .put("gcj02Lng", gcj02Lng)
}

/**
 * Tracks per-plugin session privacy taint (geolocation & clipboard) for Option B Hard Red Line #4:
 * once a plugin reads precise device location or clipboard locally, subsequent external egress calls
 * (`network.fetch`, `bus.call`, etc.) are evaluated with [DataSensitivity.PRIVATE_READ_ONLY].
 */
class MiniAppLocationTaintTracker {
    private val taintedAtByPlugin = ConcurrentHashMap<String, Long>()
    private val lastSnapshotByPlugin = ConcurrentHashMap<String, MiniAppLocationSnapshot>()
    private val sensitiveSourcesByPlugin = ConcurrentHashMap<String, MutableSet<String>>()

    fun markLocationRead(
        pluginId: String,
        nowMs: Long = System.currentTimeMillis(),
        snapshot: MiniAppLocationSnapshot? = null,
    ) {
        taintedAtByPlugin[pluginId] = nowMs
        if (snapshot != null) {
            lastSnapshotByPlugin[pluginId] = snapshot
        }
    }

    fun markSensitiveRead(pluginId: String, source: String, nowMs: Long = System.currentTimeMillis()) {
        taintedAtByPlugin[pluginId] = nowMs
        sensitiveSourcesByPlugin.computeIfAbsent(pluginId) { ConcurrentHashMap.newKeySet() }.add(source)
    }

    fun isTainted(pluginId: String): Boolean = taintedAtByPlugin.containsKey(pluginId)

    fun isClipboardOrOtherSensitiveTainted(pluginId: String): Boolean =
        sensitiveSourcesByPlugin[pluginId]?.isNotEmpty() == true

    fun lastLocation(pluginId: String): MiniAppLocationSnapshot? = lastSnapshotByPlugin[pluginId]

    fun clear(pluginId: String) {
        taintedAtByPlugin.remove(pluginId)
        lastSnapshotByPlugin.remove(pluginId)
        sensitiveSourcesByPlugin.remove(pluginId)
    }

    fun clearAll() {
        taintedAtByPlugin.clear()
        lastSnapshotByPlugin.clear()
        sensitiveSourcesByPlugin.clear()
    }
}

/**
 * Foreground-only device location provider for Plugin 2.0 Mini Apps.
 *
 * - Accepts foreground [Manifest.permission.ACCESS_FINE_LOCATION] or
 *   [Manifest.permission.ACCESS_COARSE_LOCATION] and NEVER requires `ACCESS_BACKGROUND_LOCATION`.
 * - Uses [LocationManager.getCurrentLocation] on API 30+ (preferring fused/GPS/network with
 *   bounded timeout) and falls back gracefully to the freshest [LocationManager.getLastKnownLocation].
 * - Computes pure-math WGS-84 <-> GCJ-02 coordinates so Chinese slippy-tile maps align cleanly.
 */
class MiniAppLocationProvider(
    private val appContext: Context,
    private val customFetcher: (suspend (timeoutMs: Long, highAccuracy: Boolean) -> MiniAppLocationSnapshot?)? = null,
) {

    suspend fun getCurrentLocation(params: JSONObject = JSONObject()): MiniAppLocationSnapshot {
        if (!hasForegroundLocationPermission(appContext)) {
            throw Plugin2InvocationDenied(
                "应用尚未获得系统前台定位权限（精细或粗略位置），请先授予系统定位权限",
                "PLUGIN2_ANDROID_PERMISSION_REQUIRED",
            )
        }
        val timeoutMs = params.optLong("timeoutMs", DEFAULT_TIMEOUT_MS).coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val highAccuracy = params.optBoolean("highAccuracy", true)
        val maxAgeMs = params.optLong("maxAgeMs", DEFAULT_MAX_AGE_MS).coerceIn(0L, MAX_ALLOWED_AGE_MS)

        customFetcher?.let { fetcher ->
            return fetcher(timeoutMs, highAccuracy)
                ?: throw Plugin2InvocationDenied("当前无法获取设备定位，请确认定位服务已开启", "PLUGIN2_LOCATION_UNAVAILABLE")
        }

        val snapshot = withContext(Dispatchers.IO) {
            val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                ?: return@withContext null
            val hasFine = hasFineLocationPermission(appContext)
            val providers = preferredProviders(lm, highAccuracy && hasFine)

            val freshLast = bestLastKnownLocation(lm, providers)?.takeIf { loc ->
                maxAgeMs > 0L && (System.currentTimeMillis() - loc.time).coerceAtLeast(0L) <= maxAgeMs
            }
            if (freshLast != null) {
                return@withContext fromAndroidLocation(freshLast)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val perProviderTimeout = (timeoutMs / providers.size.coerceAtLeast(1)).coerceAtLeast(1_500L)
                for (provider in providers) {
                    if (!runCatching { lm.isProviderEnabled(provider) }.getOrDefault(false)) continue
                    val current = requestCurrentFromProvider(lm, provider, perProviderTimeout)
                    if (current != null) {
                        return@withContext fromAndroidLocation(current)
                    }
                }
            }

            val fallback = bestLastKnownLocation(lm, providers + LocationManager.PASSIVE_PROVIDER)
            fallback?.let(::fromAndroidLocation)
        }

        return snapshot
            ?: throw Plugin2InvocationDenied("当前无法获取设备定位，请确认系统定位服务已开启", "PLUGIN2_LOCATION_UNAVAILABLE")
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestCurrentFromProvider(
        lm: LocationManager,
        provider: String,
        timeoutMs: Long,
    ): Location? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val signal = CancellationSignal()
        return try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    cont.invokeOnCancellation { runCatching { signal.cancel() } }
                    val executor: Executor = Executor { runnable -> runnable.run() }
                    runCatching {
                        lm.getCurrentLocation(provider, signal, executor) { location ->
                            if (cont.isActive) cont.resume(location)
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        } finally {
            runCatching { signal.cancel() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun bestLastKnownLocation(lm: LocationManager, providers: List<String>): Location? {
        var best: Location? = null
        for (provider in providers.distinct()) {
            val candidate = runCatching { lm.getLastKnownLocation(provider) }.getOrNull() ?: continue
            if (best == null || isBetterFix(candidate, best)) {
                best = candidate
            }
        }
        return best
    }

    private fun isBetterFix(candidate: Location, current: Location): Boolean {
        val timeDelta = candidate.time - current.time
        if (timeDelta > TWO_MINUTES_MS) return true
        if (timeDelta < -TWO_MINUTES_MS) return false
        val accuracyDelta = candidate.accuracy - current.accuracy
        return accuracyDelta < 0f || (timeDelta > 0 && accuracyDelta <= 100f)
    }

    private fun preferredProviders(lm: LocationManager, preferFine: Boolean): List<String> = buildList {
        val all = runCatching { lm.allProviders }.getOrDefault(emptyList()).toSet()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && LocationManager.FUSED_PROVIDER in all) {
            add(LocationManager.FUSED_PROVIDER)
        }
        if (preferFine && LocationManager.GPS_PROVIDER in all) {
            add(LocationManager.GPS_PROVIDER)
        }
        if (LocationManager.NETWORK_PROVIDER in all) {
            add(LocationManager.NETWORK_PROVIDER)
        }
        if (!preferFine && LocationManager.GPS_PROVIDER in all) {
            add(LocationManager.GPS_PROVIDER)
        }
    }

    companion object {
        private const val MIN_TIMEOUT_MS = 1_000L
        private const val DEFAULT_TIMEOUT_MS = 8_000L
        private const val MAX_TIMEOUT_MS = 20_000L
        private const val DEFAULT_MAX_AGE_MS = 15_000L
        private const val MAX_ALLOWED_AGE_MS = 10 * 60_000L
        private const val TWO_MINUTES_MS = 2 * 60_000L

        private const val EARTH_A = 6378245.0
        private const val EARTH_EE = 0.00669342162296594323

        fun hasFineLocationPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        fun hasCoarseLocationPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        /** Foreground-only check (fine OR coarse). Never checks ACCESS_BACKGROUND_LOCATION. */
        fun hasForegroundLocationPermission(context: Context): Boolean =
            hasFineLocationPermission(context) || hasCoarseLocationPermission(context)

        fun fromAndroidLocation(location: Location): MiniAppLocationSnapshot =
            fromCoordinates(
                lat = location.latitude,
                lng = location.longitude,
                accuracyMeters = if (location.hasAccuracy()) location.accuracy else 0f,
                provider = location.provider.orEmpty().ifBlank { "unknown" },
                timestampMs = location.time.takeIf { it > 0L } ?: System.currentTimeMillis(),
            )

        fun fromCoordinates(
            lat: Double,
            lng: Double,
            accuracyMeters: Float = 0f,
            provider: String = "fused",
            timestampMs: Long = System.currentTimeMillis(),
        ): MiniAppLocationSnapshot {
            val (gcjLat, gcjLng) = wgs84ToGcj02(lat, lng)
            return MiniAppLocationSnapshot(
                lat = lat,
                lng = lng,
                accuracyMeters = accuracyMeters,
                provider = provider,
                timestampMs = timestampMs,
                gcj02Lat = gcjLat,
                gcj02Lng = gcjLng,
            )
        }

        fun isInChinaBBox(lat: Double, lng: Double): Boolean =
            lng in 72.004..137.8347 && lat in 0.8293..55.8271

        fun wgs84ToGcj02(lat: Double, lng: Double): Pair<Double, Double> {
            if (!isInChinaBBox(lat, lng)) return lat to lng
            val (dLat, dLng) = gcjDelta(lat, lng)
            return (lat + dLat) to (lng + dLng)
        }

        fun gcj02ToWgs84(lat: Double, lng: Double): Pair<Double, Double> {
            if (!isInChinaBBox(lat, lng)) return lat to lng
            var wgsLat = lat
            var wgsLng = lng
            repeat(3) {
                val (mappedLat, mappedLng) = wgs84ToGcj02(wgsLat, wgsLng)
                wgsLat += lat - mappedLat
                wgsLng += lng - mappedLng
            }
            return wgsLat to wgsLng
        }

        private fun gcjDelta(lat: Double, lng: Double): Pair<Double, Double> {
            val x = lng - 105.0
            val y = lat - 35.0
            var dLat = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
            dLat += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
            dLat += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
            dLat += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0

            var dLng = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
            dLng += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
            dLng += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
            dLng += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0

            val radLat = lat / 180.0 * PI
            var magic = sin(radLat)
            magic = 1.0 - EARTH_EE * magic * magic
            val sqrtMagic = sqrt(magic)
            val adjLat = (dLat * 180.0) / ((EARTH_A * (1.0 - EARTH_EE)) / (magic * sqrtMagic) * PI)
            val adjLng = (dLng * 180.0) / (EARTH_A / sqrtMagic * cos(radLat) * PI)
            return adjLat to adjLng
        }
    }
}
