package io.github.mangi.nexo.fork.a2a

import android.app.Application
import android.app.Notification
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class A2AInboundServiceTest {
    private lateinit var context: Application

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("nexo_a2a_inbound", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("nexo_a2a_secrets", Context.MODE_PRIVATE).edit().clear().commit()
        java.io.File(context.noBackupFilesDir ?: context.filesDir, "nexo_a2a_state").deleteRecursively()
        A2ADatabase.closeForTests()
        TestA2AInboundService.rejectForeground = false
    }

    @After
    fun tearDown() {
        TestA2AInboundService.rejectForeground = false
        A2ADatabase.closeForTests()
    }

    internal class TestA2AInboundService : A2AInboundService() {
        val requestLocks get() = requests
        val lifecycleEvents = mutableListOf<String>()

        override fun promoteForeground(notification: Notification) {
            if (rejectForeground) {
                throw IllegalStateException("ForegroundServiceStartNotAllowedException simulation")
            }
            super.promoteForeground(notification)
        }

        override fun demoteForeground() {
            lifecycleEvents += "stopForeground"
            super.demoteForeground()
        }

        override fun stopServiceForTimeout(startId: Int) {
            lifecycleEvents += "stopSelf:$startId"
            super.stopServiceForTimeout(startId)
        }

        companion object {
            var rejectForeground = false
        }
    }

    @Test
    fun manifestDeclaresSpecialUseOnlyAndRemovesUnusedFgsPermissions() {
        val component = ComponentName(context, A2AInboundService::class.java)
        val info = context.packageManager.getServiceInfo(component, 0)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, info.foregroundServiceType)
        assertEquals(0, info.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        val pkgInfo = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val requested = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertFalse("android.permission.FOREGROUND_SERVICE_CAMERA" in requested)
        assertFalse("android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" in requested)
        assertFalse("android.permission.FOREGROUND_SERVICE_HEALTH" in requested)
    }

    @Test
    fun onCreateUsesSpecialUseOnlyAndDoesNotAcquireIdleWakeLock() {
        val controller = Robolectric.buildService(TestA2AInboundService::class.java).create()
        val service = controller.get()
        try {
            assertNotNull(shadowOf(service).lastForegroundNotification)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
            }
            // No idle wake lock held on startup.
            assertFalse(service.requestLocks.isWakeLockHeld())

            // Bounded wake lock is acquired ONLY while actively serving a request and released immediately.
            var heldInsideRequest = false
            service.requestLocks.withRequestWakeLock(5_000L) {
                heldInsideRequest = service.requestLocks.isWakeLockHeld()
            }
            assertTrue(heldInsideRequest)
            assertFalse(service.requestLocks.isWakeLockHeld())

            // Overlapping requests keep wake lock until the final request exits, even on failure.
            service.requestLocks.acquireRequestWakeLock(5_000L)
            assertTrue(service.requestLocks.isWakeLockHeld())
            runCatching {
                service.requestLocks.withRequestWakeLock(5_000L) {
                    assertTrue(service.requestLocks.isWakeLockHeld())
                    throw IllegalStateException("request boom")
                }
            }
            assertTrue(service.requestLocks.isWakeLockHeld())
            service.requestLocks.releaseRequestWakeLock()
            assertFalse(service.requestLocks.isWakeLockHeld())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun onTimeoutCallsStopForegroundAndStopSelfSynchronously() {
        val controller = Robolectric.buildService(TestA2AInboundService::class.java).create()
        val service = controller.get()
        try {
            service.requestLocks.acquireRequestWakeLock(5_000L)
            assertTrue(service.requestLocks.isWakeLockHeld())

            service.onTimeout(startId = 42, fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

            assertTrue(shadowOf(service).isStoppedBySelf)
            assertFalse(service.requestLocks.isWakeLockHeld())
            service.requestLocks.acquireRequestWakeLock(5_000L)
            assertFalse(service.requestLocks.isWakeLockHeld())
            assertEquals(
                listOf("stopForeground", "stopSelf:42"),
                service.lifecycleEvents.take(2),
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun onCreateCatchesForegroundDenialAndOnStartCommandReturnsNotSticky() {
        TestA2AInboundService.rejectForeground = true
        val controller = Robolectric.buildService(TestA2AInboundService::class.java).create()
        val service = controller.get()
        try {
            assertTrue(shadowOf(service).isStoppedBySelf)
            val result = service.onStartCommand(Intent(context, TestA2AInboundService::class.java), 0, 7)
            assertEquals(Service.START_NOT_STICKY, result)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun onStartCommandReturnsNotStickyWhenDisabledOrStopped() {
        val controller = Robolectric.buildService(TestA2AInboundService::class.java).create()
        val service = controller.get()
        try {
            val disabledResult = service.onStartCommand(Intent(context, TestA2AInboundService::class.java), 0, 1)
            assertEquals(Service.START_NOT_STICKY, disabledResult)

            val stopResult = service.onStartCommand(
                Intent(context, TestA2AInboundService::class.java).setAction(A2AInboundCommands.ACTION_STOP),
                0,
                2,
            )
            assertEquals(Service.START_NOT_STICKY, stopResult)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun startRestartAndStopGuardAgainstBackgroundRestrictions() {
        var stopServiceCalls = 0
        val backgroundBlockedContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent): ComponentName? =
                throw IllegalStateException("ForegroundServiceStartNotAllowedException")

            override fun startService(service: Intent): ComponentName? =
                throw IllegalStateException("Not allowed to start service in background")

            override fun stopService(name: Intent): Boolean {
                stopServiceCalls++
                return true
            }
        }

        assertFalse(A2AInboundService.start(backgroundBlockedContext))
        assertFalse(A2AInboundService.restart(backgroundBlockedContext))
        assertTrue(A2AInboundService.stop(backgroundBlockedContext))
        assertEquals(1, stopServiceCalls)
    }

    @Test
    fun a2aDatabaseSetsExplicitBusyTimeoutPragma() {
        val db = A2ADatabase.get(context)
        val timeout = db.openHelper.writableDatabase.query("PRAGMA busy_timeout").use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getInt(0)
        }
        assertEquals(5000, timeout)
    }
}
