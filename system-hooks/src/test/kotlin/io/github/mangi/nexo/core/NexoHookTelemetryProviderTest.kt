package io.github.mangi.nexo.core

import android.app.Application
import android.os.Bundle
import android.os.Process
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoHookTelemetryProviderTest {

    @Test
    fun `accepts SYSTEM_UID and official target packages while rejecting unauthorized callers and unknown modules`() {
        HookTelemetryStore.resetForTest()
        val provider = Robolectric.setupContentProvider(NexoHookTelemetryProvider::class.java, HookTelemetryProtocol.AUTHORITY)
        try {
            // 1. Unauthorized third-party UID/package is rejected.
            NexoHookTelemetryProvider.callerUidOverrideForTest = { 10_999 }
            NexoHookTelemetryProvider.callerPackagesOverrideForTest = { arrayOf("com.evil.untrusted") }
            val rejected = provider.call(
                HookTelemetryProtocol.METHOD_REPORT,
                null,
                HookTelemetryProtocol.encode(HookModuleTelemetry(moduleId = HookModuleId.BREENO_TAKEOVER, installedCount = 3)),
            )
            assertFalse(rejected.getBoolean(HookTelemetryProtocol.KEY_OK))
            assertEquals("CALLER_REJECTED", rejected.getString(HookTelemetryProtocol.KEY_CODE))
            assertNull(HookTelemetryStore.get(HookModuleId.BREENO_TAKEOVER))

            // 2. SYSTEM_UID accepted with sanitized error type <= 64 chars.
            NexoHookTelemetryProvider.callerUidOverrideForTest = { Process.SYSTEM_UID }
            NexoHookTelemetryProvider.callerPackagesOverrideForTest = { arrayOf("android") }
            val rawLongError = "IllegalStateException: secret payload\n" + "X".repeat(120)
            val bundle = HookTelemetryProtocol.encode(
                HookModuleTelemetry(
                    moduleId = HookModuleId.ALLOW_SCREENSHOT_FLAG_SECURE,
                    installedCount = 2,
                    circuitOpen = true,
                    consecutiveFailures = 2,
                    lastErrorType = rawLongError,
                    processName = "system_server",
                    pid = 1000,
                    resetGeneration = 4L,
                ),
            )
            val sysOk = provider.call(HookTelemetryProtocol.METHOD_REPORT, null, bundle)
            assertTrue(sysOk.getBoolean(HookTelemetryProtocol.KEY_OK))

            val stored = HookTelemetryStore.get(HookModuleId.ALLOW_SCREENSHOT_FLAG_SECURE)
            assertNotNull(stored)
            assertTrue(stored!!.circuitOpen)
            assertEquals(2, stored.installedCount)
            assertEquals(4L, stored.resetGeneration)
            assertTrue(stored.lastErrorType.length <= 64)
            assertFalse(stored.lastErrorType.contains('\n'))

            // 3. Official target package (Breeno) accepted.
            NexoHookTelemetryProvider.callerUidOverrideForTest = { 10_234 }
            NexoHookTelemetryProvider.callerPackagesOverrideForTest = { arrayOf("com.heytap.speechassist") }
            val breenoOk = provider.call(
                HookTelemetryProtocol.METHOD_REPORT,
                null,
                HookTelemetryProtocol.encode(HookModuleTelemetry(moduleId = HookModuleId.BREENO_TAKEOVER, installedCount = 4)),
            )
            assertTrue(breenoOk.getBoolean(HookTelemetryProtocol.KEY_OK))
            assertEquals(4, HookTelemetryStore.get(HookModuleId.BREENO_TAKEOVER)?.installedCount)

            // 4. Unknown module_id rejected even from SYSTEM_UID.
            NexoHookTelemetryProvider.callerUidOverrideForTest = { Process.SYSTEM_UID }
            val badModule = provider.call(
                HookTelemetryProtocol.METHOD_REPORT,
                null,
                Bundle().apply { putString(HookTelemetryProtocol.KEY_MODULE_ID, "untrusted_dynamic_hook") },
            )
            assertFalse(badModule.getBoolean(HookTelemetryProtocol.KEY_OK))
            assertEquals("INVALID_MODULE", badModule.getString(HookTelemetryProtocol.KEY_CODE))
        } finally {
            NexoHookTelemetryProvider.callerUidOverrideForTest = null
            NexoHookTelemetryProvider.callerPackagesOverrideForTest = null
            HookTelemetryStore.resetForTest()
        }
    }
}
