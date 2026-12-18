package io.github.mangi.nexo.agent.device

import android.Manifest
import android.app.Application
import android.location.LocationManager
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DeviceLocationProviderTest {
    @Test fun permissionChangesAndDisabledServiceAreObservedOnEachCall() {
        val app = RuntimeEnvironment.getApplication()
        val permissions = shadowOf(app)
        val manager = app.getSystemService(LocationManager::class.java)
        fun unavailable(reason: String) {
            assertEquals(DeviceLocationProvider.Result.Unavailable(reason), DeviceLocationProvider.latest(app))
        }

        unavailable("permission_required")
        permissions.grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        unavailable("background_permission_required")
        permissions.grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        shadowOf(manager).setLocationEnabled(false)
        unavailable("location_disabled")
        shadowOf(manager).setLocationEnabled(true)
        assertEquals(DeviceLocationProvider.AccessState.AVAILABLE, DeviceLocationProvider.accessState(app))
        permissions.denyPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        unavailable("background_permission_required")
    }
}
