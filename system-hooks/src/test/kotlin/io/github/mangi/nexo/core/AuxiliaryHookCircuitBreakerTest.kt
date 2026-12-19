package io.github.mangi.nexo.core

import android.app.Application
import android.os.Bundle
import android.os.Process
import io.github.libxposed.api.XposedInterface
import io.github.mangi.nexo.hook.HookCircuitGuards
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import java.lang.reflect.Executable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
class AuxiliaryHookCircuitBreakerTest {

    private class FakeChain(
        private val onProceed: () -> Any? = { "original" },
    ) : XposedInterface.Chain {
        var proceedCalls: Int = 0
            private set

        override fun getExecutable(): Executable = Any::class.java.getMethod("toString")
        override fun getThisObject(): Any? = null
        override fun getArgs(): List<Any?> = emptyList()
        override fun getArg(index: Int): Any? = throw IndexOutOfBoundsException("index=$index")
        override fun proceed(): Any? {
            proceedCalls++
            return onProceed()
        }
        override fun proceed(args: Array<Any?>): Any? = proceed()
        override fun proceedWith(thisObject: Any): Any? = proceed()
        override fun proceedWith(thisObject: Any, args: Array<Any?>): Any? = proceed()
    }

    @Test
    fun `all 11 isolated guards report telemetry on 2-strike trip and recover via resetGeneration`() {
        HookCircuitGuards.resetAllIsolatedForTests()
        HookModuleGuard.shared.breaker.resetAll()
        try {
            assertEquals(11, AuxiliaryHookSubsystemId.entries.size)
            val generations = ConcurrentHashMap<AuxiliaryHookSubsystemId, AtomicLong>()
            val reports = mutableListOf<Pair<AuxiliaryHookSubsystemId, String>>()
            HookCircuitGuards.resetGenerationProviderForTests = { id ->
                generations.computeIfAbsent(id) { AtomicLong(0L) }.get()
            }
            HookCircuitGuards.telemetryReporterForTests = { id, snapshot ->
                reports += id to snapshot.lastErrorType
            }

            // Trip contextualSearch and verify isolation + telemetry uplink.
            val target = AuxiliaryHookSubsystemId.CONTEXTUAL_SEARCH
            val guard = HookCircuitGuards.guardFor(target)
            val hookCalls = AtomicInteger(0)

            repeat(2) { idx ->
                val chain = FakeChain { "fallback-$idx" }
                val res = guard.execute(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, chain) {
                    hookCalls.incrementAndGet()
                    throw IllegalStateException("aux-boom-$idx")
                }
                assertEquals("fallback-$idx", res)
                assertEquals(1, chain.proceedCalls)
            }
            assertEquals(1, reports.size)
            assertEquals(target to "IllegalStateException", reports.single())
            assertTrue(guard.breaker.isBypassed(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, 0L))

            // 3rd call while tripped bypasses hook body completely.
            val bypassed = FakeChain { "native-bypass" }
            assertEquals(
                "native-bypass",
                guard.execute(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, bypassed) {
                    hookCalls.incrementAndGet()
                    "never"
                },
            )
            assertEquals(2, hookCalls.get())
            assertEquals(1, bypassed.proceedCalls)

            // Sibling guards remain closed.
            assertFalse(
                HookCircuitGuards.guardFor(AuxiliaryHookSubsystemId.ASSISTANT_LIFECYCLE)
                    .breaker.isBypassed(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, 0L),
            )
            assertFalse(HookModuleGuard.shared.breaker.isBypassed(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, 0L))

            // Incrementing resetGeneration immediately recovers the tripped subsystem without reboot.
            generations.computeIfAbsent(target) { AtomicLong(0L) }.incrementAndGet()
            val recoveredChain = FakeChain { "orig" }
            assertEquals(
                "recovered-ok",
                guard.execute(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, recoveredChain) {
                    hookCalls.incrementAndGet()
                    "recovered-ok"
                },
            )
            assertEquals(3, hookCalls.get())
            assertEquals(0, recoveredChain.proceedCalls)
            assertFalse(guard.breaker.isBypassed(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, 1L))
        } finally {
            HookCircuitGuards.resetAllIsolatedForTests()
            HookModuleGuard.shared.breaker.resetAll()
        }
    }

    @Test
    fun `telemetry provider enforces whitelist for auxiliary breakers and clears on reset`() {
        AuxiliaryHookTelemetryStore.resetForTest()
        val provider = Robolectric.setupContentProvider(
            NexoHookTelemetryProvider::class.java,
            HookTelemetryProtocol.AUTHORITY,
        )
        try {
            // 1. Untrusted caller rejected.
            NexoHookTelemetryProvider.callerUidOverrideForTest = { 10_999 }
            NexoHookTelemetryProvider.callerPackagesOverrideForTest = { arrayOf("com.evil.untrusted") }
            val rejected = provider.call(
                HookTelemetryProtocol.METHOD_REPORT_AUXILIARY,
                null,
                HookTelemetryProtocol.encodeAuxiliary(
                    AuxiliaryHookBreakerTelemetry(
                        subsystemId = AuxiliaryHookSubsystemId.SYSTEM_UI_GESTURE,
                        circuitOpen = true,
                        consecutiveFailures = 2,
                        lastErrorType = "NullPointerException",
                    ),
                ),
            )
            assertFalse(rejected.getBoolean(HookTelemetryProtocol.KEY_OK))
            assertEquals("CALLER_REJECTED", rejected.getString(HookTelemetryProtocol.KEY_CODE))
            assertNull(AuxiliaryHookTelemetryStore.get(AuxiliaryHookSubsystemId.SYSTEM_UI_GESTURE))

            // 2. Authorized SystemUI caller accepted and recorded.
            NexoHookTelemetryProvider.callerUidOverrideForTest = { 10_042 }
            NexoHookTelemetryProvider.callerPackagesOverrideForTest = { arrayOf(ModuleConfig.SYSTEM_UI_PACKAGE) }
            val accepted = provider.call(
                HookTelemetryProtocol.METHOD_REPORT_AUXILIARY,
                null,
                HookTelemetryProtocol.encodeAuxiliary(
                    AuxiliaryHookBreakerTelemetry(
                        subsystemId = AuxiliaryHookSubsystemId.SYSTEM_UI_GESTURE,
                        circuitOpen = true,
                        consecutiveFailures = 2,
                        lastErrorType = "IllegalArgumentException",
                        processName = ModuleConfig.SYSTEM_UI_PACKAGE,
                        pid = 2345,
                        resetGeneration = 0L,
                    ),
                ),
            )
            assertTrue(accepted.getBoolean(HookTelemetryProtocol.KEY_OK))
            val stored = AuxiliaryHookTelemetryStore.get(AuxiliaryHookSubsystemId.SYSTEM_UI_GESTURE)
            assertNotNull(stored)
            assertTrue(AuxiliaryHookTelemetryStore.isCircuitOpen(stored, currentResetGeneration = 0L))
            assertFalse(AuxiliaryHookTelemetryStore.isCircuitOpen(stored, currentResetGeneration = 1L))

            // 3. Clearing locally advances reset generation and closes circuit.
            AuxiliaryHookTelemetryStore.clearCircuitLocally(null, AuxiliaryHookSubsystemId.SYSTEM_UI_GESTURE, 1L)
            val cleared = AuxiliaryHookTelemetryStore.get(AuxiliaryHookSubsystemId.SYSTEM_UI_GESTURE)
            assertNotNull(cleared)
            assertFalse(AuxiliaryHookTelemetryStore.isCircuitOpen(cleared, currentResetGeneration = 1L))

            // 4. Unknown subsystem rejected even from SYSTEM_UID.
            NexoHookTelemetryProvider.callerUidOverrideForTest = { Process.SYSTEM_UID }
            NexoHookTelemetryProvider.callerPackagesOverrideForTest = { arrayOf("android") }
            val invalid = provider.call(
                HookTelemetryProtocol.METHOD_REPORT_AUXILIARY,
                null,
                Bundle().apply { putString(HookTelemetryProtocol.KEY_SUBSYSTEM_ID, "unknown_dynamic_hook") },
            )
            assertFalse(invalid.getBoolean(HookTelemetryProtocol.KEY_OK))
            assertEquals("INVALID_SUBSYSTEM", invalid.getString(HookTelemetryProtocol.KEY_CODE))
        } finally {
            NexoHookTelemetryProvider.callerUidOverrideForTest = null
            NexoHookTelemetryProvider.callerPackagesOverrideForTest = null
            AuxiliaryHookTelemetryStore.resetForTest()
        }
    }
}
