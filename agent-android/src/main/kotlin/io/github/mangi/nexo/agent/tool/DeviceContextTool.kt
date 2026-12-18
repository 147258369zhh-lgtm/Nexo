package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.device.DeviceLocationProvider
import java.time.DateTimeException
import java.time.ZoneId
import java.time.Clock
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.round
import kotlin.math.roundToInt
import org.json.JSONObject

/** 按需提供手机当前采用的时间环境与最近系统位置。 */
object DeviceContextTool {
    fun current(
        context: Context,
        args: JSONObject,
    ): String = resolve(args, Clock.systemDefaultZone()) { DeviceLocationProvider.latest(context) }

    internal fun resolve(args: JSONObject, clock: Clock, location: () -> DeviceLocationProvider.Result): String {
        val requestedZone = args.opt("time_zone")
        val effective = try {
            if (requestedZone == null) clock else clock.withZone(ZoneId.of(requestedZone as? String ?: ""))
        } catch (_: DateTimeException) {
            return JSONObject().put("ok", false).put("code", "INVALID_TIME_ZONE").toString()
        }
        return current(effective, if (args.opt("include_location") == true) location() else null)
    }

    internal fun current(
        clock: Clock,
        location: DeviceLocationProvider.Result?,
    ): String {
        val localTime = ZonedDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS)
        return JSONObject()
            .put("datetime", localTime.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            .put("timezone", localTime.zone.id)
            .put(
                "weekday",
                localTime.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.SIMPLIFIED_CHINESE),
            )
            .also { if (location != null) it.put("location", location.toJson()) }
            .toString()
    }

    private fun DeviceLocationProvider.Result.toJson(): JSONObject = when (this) {
        is DeviceLocationProvider.Result.Available -> {
            if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) {
                JSONObject().put("status", "unavailable")
            } else {
                JSONObject()
                    .put("latitude", latitude.roundCoordinate())
                    .put("longitude", longitude.roundCoordinate())
                    .put("accuracy_m", accuracyMeters?.takeIf { it.isFinite() && it >= 0f }?.roundToInt())
                    .put("age_s", ageMillis / 1_000L)
            }
        }

        is DeviceLocationProvider.Result.Unavailable -> JSONObject().put("status", status)
    }

    private fun Double.roundCoordinate(): Double =
        round(this * COORDINATE_SCALE) / COORDINATE_SCALE

    private const val COORDINATE_SCALE = 100_000.0
}
