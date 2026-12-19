package io.github.mangi.nexo.core

import io.github.libxposed.api.XposedInterface
import io.github.zhh_lgtm.nexo.kernel.api.HookBreakerSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.HookCircuitBreaker
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import java.lang.reflect.Executable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HookModuleGuardTest {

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
    fun `hot toggle OFF bypasses hook body with sub-millisecond passthrough`() {
        val enabled = AtomicBoolean(false)
        val hookCalls = AtomicInteger(0)
        val guard = HookModuleGuard(
            isEnabled = { enabled.get() },
            resetGeneration = { 0L },
            onCircuitTripped = { _, _ -> },
        )
        val chain = FakeChain { "native-result" }

        val result = guard.execute(HookModuleId.BREENO_TAKEOVER, chain) {
            hookCalls.incrementAndGet()
            "hooked-result"
        }
        assertEquals("native-result", result)
        assertEquals(0, hookCalls.get())
        assertEquals(1, chain.proceedCalls)

        // Turning hot toggle ON activates hook immediately without reboot.
        enabled.set(true)
        val hooked = guard.execute(HookModuleId.BREENO_TAKEOVER, chain) {
            hookCalls.incrementAndGet()
            "hooked-result"
        }
        assertEquals("hooked-result", hooked)
        assertEquals(1, hookCalls.get())
    }

    @Test
    fun `target method exception via ProceedInvocationException rethrows without tripping breaker`() {
        val trips = AtomicInteger(0)
        val guard = HookModuleGuard(
            isEnabled = { true },
            resetGeneration = { 0L },
            onCircuitTripped = { _, _ -> trips.incrementAndGet() },
        )
        val targetBoom = IllegalArgumentException("target-app-error")

        repeat(4) {
            val chain = FakeChain { throw targetBoom }
            var caught: Throwable? = null
            try {
                guard.execute(HookModuleId.XIAOAI_TAKEOVER, chain) { c -> c.proceed() }
            } catch (t: Throwable) {
                caught = t
            }
            assertEquals(targetBoom, caught)
        }
        assertEquals(0, trips.get())
        assertFalse(guard.breaker.isBypassed(HookModuleId.XIAOAI_TAKEOVER, 0L))
    }

    @Test
    fun `two consecutive hook exceptions open circuit fallback to proceed and resetGeneration re-enables`() {
        val resetGen = AtomicLong(0L)
        val trippedSnapshots = mutableListOf<HookBreakerSnapshot>()
        val guard = HookModuleGuard(
            isEnabled = { true },
            resetGeneration = { resetGen.get() },
            breaker = HookCircuitBreaker(),
            onCircuitTripped = { _, snap -> trippedSnapshots += snap },
        )
        val hookCalls = AtomicInteger(0)

        // 1st hook error: falls back cleanly to chain.proceed(), circuit stays closed.
        val c1 = FakeChain { "fallback-1" }
        assertEquals("fallback-1", guard.execute(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, c1) {
            hookCalls.incrementAndGet()
            throw IllegalStateException("hook-bug-1")
        })
        assertEquals(1, c1.proceedCalls)
        assertEquals(0, trippedSnapshots.size)

        // 2nd consecutive hook error: trips circuit open, reports telemetry once, still falls back.
        val c2 = FakeChain { "fallback-2" }
        assertEquals("fallback-2", guard.execute(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, c2) {
            hookCalls.incrementAndGet()
            throw NullPointerException("hook-bug-2")
        })
        assertEquals(1, c2.proceedCalls)
        assertEquals(1, trippedSnapshots.size)
        assertTrue(trippedSnapshots.single().isOpen)
        assertTrue(guard.breaker.isBypassed(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, resetGen.get()))

        // 3rd call while open: hook body is NOT invoked, immediate passthrough.
        val c3 = FakeChain { "bypassed-3" }
        assertEquals("bypassed-3", guard.execute(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, c3) {
            hookCalls.incrementAndGet()
            "should-not-run"
        })
        assertEquals(2, hookCalls.get())
        assertEquals(1, c3.proceedCalls)

        // UI increments resetGeneration -> circuit auto-closes and hook executes again.
        resetGen.incrementAndGet()
        val c4 = FakeChain { "orig-4" }
        assertEquals("recovered-4", guard.execute(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, c4) {
            hookCalls.incrementAndGet()
            "recovered-4"
        })
        assertEquals(3, hookCalls.get())
        assertFalse(guard.breaker.isBypassed(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, resetGen.get()))
    }

    @Test
    fun `HookCircuitGuards isolate 2-strike breakers across hook subsystems and protect bootstrap`() {
        io.github.mangi.nexo.hook.HookCircuitGuards.resetAllIsolatedForTests()
        try {
            val powerGuard = io.github.mangi.nexo.hook.HookCircuitGuards.contextualSearch
            val assistantGuard = io.github.mangi.nexo.hook.HookCircuitGuards.assistantLifecycle

            // Trip contextualSearch guard after 2 consecutive exceptions
            repeat(2) {
                val chain = FakeChain { "fallback-$it" }
                val res = powerGuard.execute(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, chain) {
                    throw IllegalStateException("contextual-boom-$it")
                }
                assertEquals("fallback-$it", res)
                assertEquals(1, chain.proceedCalls)
            }
            assertTrue(powerGuard.breaker.isBypassed(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, 0L))

            // Unrelated isolated guard and shared official breaker MUST remain closed!
            assertFalse(assistantGuard.breaker.isBypassed(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, 0L))
            assertFalse(HookModuleGuard.shared.breaker.isBypassed(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, 0L))
            val okChain = FakeChain { "native" }
            assertEquals(
                "assistant-ok",
                assistantGuard.execute(HookModuleId.VIRTUAL_DISPLAY_UNLOCK, okChain) { "assistant-ok" },
            )
            assertEquals(0, okChain.proceedCalls)

            // Accessibility bootstrap guard runs even when defaultEnabled is false, while sharing official breaker
            HookModuleGuard.shared.breaker.reset(HookModuleId.ACCESSIBILITY_KEEP_ALIVE, 0L)
            val bootChain = FakeChain { "boot-done" }
            var bootCalled = false
            val bootResult = io.github.mangi.nexo.hook.HookCircuitGuards.accessibilityBootstrap.execute(
                HookModuleId.ACCESSIBILITY_KEEP_ALIVE,
                bootChain,
            ) { c ->
                bootCalled = true
                c.proceed()
            }
            assertTrue(bootCalled)
            assertEquals("boot-done", bootResult)
        } finally {
            io.github.mangi.nexo.hook.HookCircuitGuards.resetAllIsolatedForTests()
            HookModuleGuard.shared.breaker.resetAll()
        }
    }
}
