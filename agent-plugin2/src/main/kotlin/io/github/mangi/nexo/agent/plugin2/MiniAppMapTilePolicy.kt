package io.github.mangi.nexo.agent.plugin2

import java.net.URI
import java.util.Locale
import org.json.JSONObject

internal object MiniAppMapTilePolicy {
    private val MAP_TILE_HOST_SUFFIXES = listOf(
        ".is.autonavi.com",
        ".tile.openstreetmap.org",
        ".basemaps.cartocdn.com",
        ".map.bdimg.com",
        ".map.gtimg.com",
        ".tianditu.gov.cn",
    )
    private val MAP_TILE_EXACT_HOSTS = setOf(
        "tile.openstreetmap.org",
        "tile.opentopomap.org",
        "mt0.google.com", "mt1.google.com", "mt2.google.com", "mt3.google.com",
    )
    private val SLIPPY_TILE_PATH = Regex("""(?:/\d{1,2}/\d+/\d+\.(?:png|jpe?g|webp|pbf|mvt)|/appmaptile\b|/vt/lyrs=)""", RegexOption.IGNORE_CASE)
    private val LOCATION_QUERY_KEY_REGEX = Regex("""(?:^|[?&])(?:lat|lng|lon|latitude|longitude|location|coords|coord|gps)=""", RegexOption.IGNORE_CASE)

    /**
     * Allows declared map tile GETs to load cleanly after `location.get()` without spamming
     * RL4 popups when the request does NOT carry any body or raw GPS/GCJ-02 coordinates.
     */
    fun isBenignMapTileGet(
        record: Plugin2Record,
        uri: URI,
        httpMethod: String,
        params: JSONObject,
        lastLocation: MiniAppLocationSnapshot?,
    ): Boolean {
        if (httpMethod !in setOf("GET", "HEAD")) return false
        if (params.has("body") && !params.isNull("body") && params.optString("body").isNotBlank()) return false
        val host = uri.host?.lowercase(Locale.ROOT)?.trim().orEmpty()
        if (host.isEmpty()) return false
        if (Plugin2RuntimeFenceEnforcer.matchedDeclaredDomainPattern(record, host) == null) return false

        val isKnownTileHost = host in MAP_TILE_EXACT_HOSTS || MAP_TILE_HOST_SUFFIXES.any { host.endsWith(it) }
        val rawPathAndQuery = buildString {
            append(uri.rawPath.orEmpty())
            uri.rawQuery?.takeIf(String::isNotBlank)?.let { append('?').append(it) }
        }
        val looksLikeTilePath = SLIPPY_TILE_PATH.containsMatchIn(rawPathAndQuery)
        if (!isKnownTileHost && !looksLikeTilePath) return false

        val query = uri.rawQuery.orEmpty()
        if (query.isNotEmpty() && LOCATION_QUERY_KEY_REGEX.containsMatchIn(query)) return false

        val headerText = params.optJSONObject("headers")?.toString().orEmpty()
        val haystack = "$rawPathAndQuery $headerText"
        if (lastLocation != null && containsCoordinateFingerprint(haystack, lastLocation)) {
            return false
        }
        return true
    }

    private fun containsCoordinateFingerprint(haystack: String, loc: MiniAppLocationSnapshot): Boolean {
        val tokens = listOf(loc.lat, loc.lng, loc.gcj02Lat, loc.gcj02Lng)
            .map { String.format(Locale.US, "%.3f", it) }
            .distinct()
        return tokens.any { token -> token.length >= 5 && haystack.contains(token) }
    }
}
