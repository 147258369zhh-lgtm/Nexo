package io.github.mangi.nexo.agent.plugin2

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class MapLaunchCandidate(
    val target: String,
    val uri: String,
    val isWebFallback: Boolean = false,
)

data class MapLaunchResult(
    val opened: Boolean,
    val target: String,
    val uri: String? = null,
    val error: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("opened", opened)
        .put("target", target)
        .apply {
            if (uri != null) put("uri", uri)
            put("error", error ?: JSONObject.NULL)
        }
}

/**
 * First-class external map app handoff (`nexo.maps.open`) supporting installed native map apps
 * (`androidamap://`, `baidumap://`, `qqmap://`, `geo:`) with graceful browser web fallback
 * (`uri.amap.com` / `openstreetmap.org`). Never swallows [ActivityNotFoundException] as success.
 */
class MiniAppMapLauncher(
    private val appContext: Context,
    private val intentResolvable: ((Intent) -> Boolean)? = null,
    private val activityStarter: ((Intent) -> Unit)? = null,
) {

    suspend fun open(params: JSONObject): MapLaunchResult {
        val candidates = buildCandidates(params)
        var lastError: String? = null
        return withContext(Dispatchers.Main.immediate) {
            for (candidate in candidates) {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(candidate.uri))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val resolvable = intentResolvable?.invoke(intent)
                    ?: (appContext.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null)
                if (!resolvable && !candidate.isWebFallback) {
                    continue
                }
                try {
                    val starter = activityStarter
                    if (starter != null) {
                        starter(intent)
                    } else {
                        appContext.startActivity(intent)
                    }
                    return@withContext MapLaunchResult(
                        opened = true,
                        target = candidate.target,
                        uri = candidate.uri,
                        error = null,
                    )
                } catch (notFound: ActivityNotFoundException) {
                    lastError = notFound.message ?: "未找到可打开 ${candidate.target} 的应用"
                } catch (sec: SecurityException) {
                    lastError = sec.message ?: "无法拉起外部地图应用（${candidate.target}）"
                } catch (err: Throwable) {
                    lastError = err.message ?: err.javaClass.simpleName
                }
            }
            MapLaunchResult(
                opened = false,
                target = "none",
                uri = null,
                error = lastError ?: "未找到可用的地图或浏览器应用",
            )
        }
    }

    companion object {
        private const val MAX_LABEL_LEN = 120

        fun buildCandidates(params: JSONObject): List<MapLaunchCandidate> {
            val lat = params.optDouble("lat", Double.NaN)
            val lng = params.optDouble("lng", Double.NaN)
            require(lat.isFinite() && lat in -90.0..90.0) { "maps.open 需要有效纬度 lat (-90..90)" }
            require(lng.isFinite() && lng in -180.0..180.0) { "maps.open 需要有效经度 lng (-180..180)" }

            val rawLabel = params.optString("label", "")
                .replace(Regex("[\\r\\n\\t]+"), " ")
                .trim()
                .take(MAX_LABEL_LEN)
            val mode = params.optString("mode", "marker").trim().lowercase(Locale.ROOT).ifBlank { "marker" }
            val coordSystem = params.optString("coordSystem", "wgs84").trim().lowercase(Locale.ROOT).ifBlank { "wgs84" }
            val provider = params.optString("provider", "auto").trim().lowercase(Locale.ROOT).ifBlank { "auto" }

            val (wgsLat, wgsLng) = if (coordSystem == "gcj02") {
                MiniAppLocationProvider.gcj02ToWgs84(lat, lng)
            } else {
                lat to lng
            }
            val (gcjLat, gcjLng) = if (coordSystem == "gcj02") {
                lat to lng
            } else {
                MiniAppLocationProvider.wgs84ToGcj02(lat, lng)
            }

            val encLabel = urlEncode(rawLabel.ifBlank { "目标位置" })
            val isRoute = mode in setOf("drive", "driving", "walk", "walking", "transit", "bus", "ride", "cycling")

            val amapUri = if (isRoute) {
                val amapMode = when (mode) {
                    "walk", "walking" -> "2"
                    "transit", "bus" -> "1"
                    "ride", "cycling" -> "3"
                    else -> "0"
                }
                "androidamap://route/plan/?sourceApplication=Nexo&dlat=${fmt(gcjLat)}&dlon=${fmt(gcjLng)}&dname=$encLabel&dev=0&t=$amapMode"
            } else {
                "androidamap://viewMap?sourceApplication=Nexo&poiname=$encLabel&lat=${fmt(gcjLat)}&lon=${fmt(gcjLng)}&dev=0"
            }

            val baiduUri = if (isRoute) {
                val baiduMode = when (mode) {
                    "walk", "walking" -> "walking"
                    "transit", "bus" -> "transit"
                    "ride", "cycling" -> "riding"
                    else -> "driving"
                }
                "baidumap://map/direction?destination=name:$encLabel|latlng:${fmt(gcjLat)},${fmt(gcjLng)}&coord_type=gcj02&mode=$baiduMode&src=io.github.zhh_lgtm.nexo"
            } else {
                "baidumap://map/marker?location=${fmt(gcjLat)},${fmt(gcjLng)}&title=$encLabel&coord_type=gcj02&src=io.github.zhh_lgtm.nexo"
            }

            val qqUri = if (isRoute) {
                val qqType = when (mode) {
                    "walk", "walking" -> "walk"
                    "transit", "bus" -> "bus"
                    "ride", "cycling" -> "bike"
                    else -> "drive"
                }
                "qqmap://map/routeplan?type=$qqType&to=$encLabel&tocoord=${fmt(gcjLat)},${fmt(gcjLng)}&referer=Nexo"
            } else {
                "qqmap://map/marker?marker=coord:${fmt(gcjLat)},${fmt(gcjLng)};title:$encLabel&referer=Nexo"
            }

            val geoUri = if (rawLabel.isNotBlank()) {
                "geo:${fmt(wgsLat)},${fmt(wgsLng)}?q=${fmt(wgsLat)},${fmt(wgsLng)}($encLabel)"
            } else {
                "geo:${fmt(wgsLat)},${fmt(wgsLng)}?q=${fmt(wgsLat)},${fmt(wgsLng)}"
            }

            val inChina = MiniAppLocationProvider.isInChinaBBox(wgsLat, wgsLng)
            val webUri = if (inChina) {
                "https://uri.amap.com/marker?position=${fmt(gcjLng)},${fmt(gcjLat)}&name=$encLabel&src=Nexo&coordinate=gaode&callnative=0"
            } else {
                "https://www.openstreetmap.org/?mlat=${fmt(wgsLat)}&mlon=${fmt(wgsLng)}#map=16/${fmt(wgsLat)}/${fmt(wgsLng)}"
            }
            val webTarget = if (inChina) "web_amap" else "web_osm"

            val byKey = linkedMapOf(
                "amap" to MapLaunchCandidate("amap", amapUri),
                "baidu" to MapLaunchCandidate("baidu", baiduUri),
                "qqmap" to MapLaunchCandidate("qqmap", qqUri),
                "geo" to MapLaunchCandidate("geo", geoUri),
                "web" to MapLaunchCandidate(webTarget, webUri, isWebFallback = true),
            )
            if (provider == "web") {
                return listOf(byKey.getValue("web"))
            }
            val order = when (provider) {
                "amap" -> listOf("amap", "geo", "web")
                "baidu" -> listOf("baidu", "geo", "web")
                "qqmap" -> listOf("qqmap", "geo", "web")
                "geo" -> listOf("geo", "web")
                else -> if (inChina) {
                    listOf("amap", "baidu", "qqmap", "geo", "web")
                } else {
                    listOf("geo", "amap", "web")
                }
            }
            return order.mapNotNull(byKey::get)
        }

        private fun fmt(v: Double): String = String.format(Locale.US, "%.6f", v)

        private fun urlEncode(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
    }
}
