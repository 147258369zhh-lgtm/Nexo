package io.github.mangi.nexo.hook.system

import io.github.libxposed.api.XposedInterface
import io.github.mangi.nexo.core.HookModuleGuard
import io.github.zhh_lgtm.nexo.kernel.api.HookCircuitBreaker
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import java.lang.reflect.Executable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlagSecureHooksTest {

    private class SecureWindowChain(private val originalSecure: Boolean = true) : XposedInterface.Chain {
        var proceedCount = 0
            private set

        override fun getExecutable(): Executable = Any::class.java.getMethod("toString")
        override fun getThisObject(): Any? = null
        override fun getArgs(): List<Any?> = emptyList()
        override fun getArg(index: Int): Any? = throw IndexOutOfBoundsException("index=$index")
        override fun proceed(): Any {
            proceedCount++
            return originalSecure
        }
        override fun proceed(args: Array<Any?>): Any = proceed()
        override fun proceedWith(thisObject: Any): Any = proceed()
        override fun proceedWith(thisObject: Any, args: Array<Any?>): Any = proceed()
    }

    @Test
    fun `FlagSecure returns false when hot-enabled restores true when hot-disabled and trips breaker after 2 errors`() {
        val hotEnabled = AtomicBoolean(false)
        val resetGen = AtomicLong(0L)
        var tripCount = 0
        val guard = HookModuleGuard(
            isEnabled = { hotEnabled.get() },
            resetGeneration = { resetGen.get() },
            breaker = HookCircuitBreaker(),
            onCircuitTripped = { _, _ -> tripCount++ },
        )

        // Default OFF -> original FLAG_SECURE = true preserved immediately.
        val cOff = SecureWindowChain(originalSecure = true)
        assertEquals(true, FlagSecureHooks.interceptIsSecureLocked(cOff, guard))
        assertEquals(1, cOff.proceedCount)

        // Hot-toggle ON -> bypasses FLAG_SECURE (returns false) with zero reboot.
        hotEnabled.set(true)
        val cOn = SecureWindowChain(originalSecure = true)
        assertEquals(false, FlagSecureHooks.interceptIsSecureLocked(cOn, guard))
        assertEquals(0, cOn.proceedCount)

        // Hot-toggle OFF -> immediately restores original true.
        hotEnabled.set(false)
        val cRestored = SecureWindowChain(originalSecure = true)
        assertEquals(true, FlagSecureHooks.interceptIsSecureLocked(cRestored, guard))
        assertEquals(1, cRestored.proceedCount)

        // Hot-toggle ON + 2 consecutive injected hook errors -> trips breaker and restores true.
        hotEnabled.set(true)
        val cErr1 = SecureWindowChain(originalSecure = true)
        assertEquals(true, FlagSecureHooks.interceptIsSecureLocked(cErr1, guard) { throw IllegalStateException("rom-change-1") })
        assertFalse(guard.breaker.isBypassed(HookModuleId.ALLOW_SCREENSHOT_FLAG_SECURE, resetGen.get()))

        val cErr2 = SecureWindowChain(originalSecure = true)
        assertEquals(true, FlagSecureHooks.interceptIsSecureLocked(cErr2, guard) { throw IllegalStateException("rom-change-2") })
        assertTrue(guard.breaker.isBypassed(HookModuleId.ALLOW_SCREENSHOT_FLAG_SECURE, resetGen.get()))
        assertEquals(1, tripCount)

        // While CIRCUIT_OPEN, returns original true without running hook body.
        val cOpen = SecureWindowChain(originalSecure = true)
        assertEquals(true, FlagSecureHooks.interceptIsSecureLocked(cOpen, guard))
        assertEquals(1, cOpen.proceedCount)

        // Advancing resetGeneration re-enables bypass immediately.
        resetGen.incrementAndGet()
        val cRecovered = SecureWindowChain(originalSecure = true)
        assertEquals(false, FlagSecureHooks.interceptIsSecureLocked(cRecovered, guard))
    }
}
