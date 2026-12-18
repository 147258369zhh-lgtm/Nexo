package io.github.mangi.nexo.agent.tool

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import io.github.mangi.nexo.agent.device.DeviceLocationProvider
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DeviceContextToolTest {
    @Test fun invalidCoordinatesDoNotBreakTimeOrPublishALocation() {
        for ((lat, lon) in listOf(Double.NaN to 120.0, 91.0 to 120.0, 23.0 to 181.0)) {
            val result = JSONObject(DeviceContextTool.current(
                Clock.fixed(Instant.EPOCH, ZoneId.of("UTC")),
                DeviceLocationProvider.Result.Available(lat, lon, null, 0),
            ))
            assertEquals("UTC", result.getString("timezone"))
            assertEquals("unavailable", result.getJSONObject("location").getString("status"))
            assertFalse(result.getJSONObject("location").has("latitude"))
        }
    }

    @Test fun invalidAccuracyIsOmittedLikeMissingAccuracy() {
        val location = JSONObject(DeviceContextTool.current(
            Clock.fixed(Instant.EPOCH, ZoneId.of("UTC")),
            DeviceLocationProvider.Result.Available(1.0, 2.0, Float.NaN, 0),
        )).getJSONObject("location")
        assertFalse(location.has("accuracy_m"))
        assertEquals(1.0, location.getDouble("latitude"), 0.0)
    }

    @Test fun zoneConversionUsesNoLocationPermissionOrProvider() {
        val clock = Clock.fixed(Instant.parse("2026-07-10T04:05:06Z"), ZoneId.of("UTC"))
        val tokyo = JSONObject(DeviceContextTool.resolve(JSONObject().put("time_zone", "Asia/Tokyo"), clock) { error("unexpected location read") })
        assertEquals("2026-07-10T13:05:06+09:00", tokyo.getString("datetime"))
        assertFalse(tokyo.has("location"))
        val invalid = JSONObject(DeviceContextTool.resolve(JSONObject().put("time_zone", "Unknown/City"), clock) { error("unexpected location read") })
        assertEquals("INVALID_TIME_ZONE", invalid.getString("code"))
    }

    @Test
    fun returnsCompactTimeAndLocationContext() {
        val result = JSONObject(
            DeviceContextTool.current(
                clock = Clock.fixed(
                    Instant.parse("2026-07-10T04:05:06.789Z"),
                    ZoneId.of("Asia/Shanghai"),
                ),
                location = DeviceLocationProvider.Result.Available(
                    latitude = 31.230416,
                    longitude = 121.473701,
                    accuracyMeters = 18.6f,
                    ageMillis = 42_900L,
                ),
            )
        )

        assertEquals(4, result.length())
        assertEquals("2026-07-10T12:05:06+08:00", result.getString("datetime"))
        assertEquals("Asia/Shanghai", result.getString("timezone"))
        assertEquals("星期五", result.getString("weekday"))
        result.getJSONObject("location").run {
            assertEquals(31.23042, getDouble("latitude"), 0.0)
            assertEquals(121.4737, getDouble("longitude"), 0.0)
            assertEquals(19, getInt("accuracy_m"))
            assertEquals(42L, getLong("age_s"))
        }
    }

    @Test
    fun keepsTimeAvailableWhenLocationIsUnavailable() {
        val result = JSONObject(
            DeviceContextTool.current(
                clock = Clock.fixed(
                    Instant.parse("2026-01-01T00:00:00Z"),
                    ZoneId.of("Asia/Kathmandu"),
                ),
                location = DeviceLocationProvider.Result.Unavailable("permission_required"),
            )
        )

        assertEquals("2026-01-01T05:45:00+05:45", result.getString("datetime"))
        assertEquals("Asia/Kathmandu", result.getString("timezone"))
        result.getJSONObject("location").run {
            assertEquals("permission_required", getString("status"))
            assertFalse(has("latitude"))
        }
    }
}
