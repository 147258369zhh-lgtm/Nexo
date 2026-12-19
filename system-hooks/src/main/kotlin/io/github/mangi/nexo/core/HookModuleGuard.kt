package io.github.mangi.nexo.core

import android.os.Process
import io.github.libxposed.api.XposedInterface
import io.github.mangi.nexo.config.Prefs
import io.github.zhh_lgtm.nexo.kernel.api.HookBreakerSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.HookCircuitBreaker
import io.github.zhh_lgtm.nexo.kernel.api.HookFailureDecision
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleTelemetry
import java.lang.reflect.Executable

/**
 * Sentinel wrapper distinguishing exceptions thrown by the original hooked target method
 * from bugs in Nexo hook code, so target exceptions rethrow cleanly without tripping the breaker.
 */
internal class ProceedInvocationException(
    val targetException: Throwable,
) : RuntimeException(targetException)

/**
 * Runtime guard enforcing:
 * 1. Independent <1ms hot toggle passthrough without reboot.
 * 2. 2-strike consecutive error auto circuit breaker (`CIRCUIT_OPEN`) preventing crashes.
 * 3. Reset-generation auto recovery and async telemetry uplink on trip.
 */
internal class HookModuleGuard(
    private val isEnabled: (HookModuleId) -> Boolean = Prefs::isHookModuleEnabled,
    private val resetGeneration: (HookModuleId) -> Long = Prefs::hookResetGeneration,
    val breaker: HookCircuitBreaker = HookCircuitBreaker(),
    private val onCircuitTripped: (HookModuleId, HookBreakerSnapshot) -> Unit = ::defaultReportTripped,
) {
    fun execute(
        moduleId: HookModuleId,
        chain: XposedInterface.Chain,
        hooker: (XposedInterface.Chain) -> Any?,
    ): Any? {
        if (!isEnabled(moduleId)) {
            return chain.proceed()
        }
        val gen = resetGeneration(moduleId)
        if (breaker.isBypassed(moduleId, gen)) {
            return chain.proceed()
        }
        val guardedChain = GuardedChain(chain)
        return try {
            val result = hooker(guardedChain)
            breaker.recordSuccess(moduleId, gen)
            result
        } catch (proceedError: ProceedInvocationException) {
            throw proceedError.targetException
        } catch (fatal: Error) {
            throw fatal
        } catch (hookFailure: Exception) {
            val decision = breaker.recordFailure(
                moduleId = moduleId,
                errorType = hookFailure.javaClass.simpleName,
                currentResetGeneration = gen,
            )
            if (decision == HookFailureDecision.TRIPPED_NOW) {
                runCatching { onCircuitTripped(moduleId, breaker.snapshot(moduleId, gen)) }
            }
            if (guardedChain.proceedInvoked) {
                guardedChain.lastProceedResult
            } else {
                chain.proceed()
            }
        }
    }

    /** Guard for non-Chain lifecycle work (e.g. observer callbacks in AccessibilityServiceEnforcer). */
    fun runGuarded(moduleId: HookModuleId, block: () -> Unit): Boolean {
        if (!isEnabled(moduleId)) return false
        val gen = resetGeneration(moduleId)
        if (breaker.isBypassed(moduleId, gen)) return false
        return try {
            block()
            breaker.recordSuccess(moduleId, gen)
            true
        } catch (fatal: Error) {
            throw fatal
        } catch (hookFailure: Exception) {
            val decision = breaker.recordFailure(
                moduleId = moduleId,
                errorType = hookFailure.javaClass.simpleName,
                currentResetGeneration = gen,
            )
            if (decision == HookFailureDecision.TRIPPED_NOW) {
                runCatching { onCircuitTripped(moduleId, breaker.snapshot(moduleId, gen)) }
            }
            false
        }
    }

    private class GuardedChain(
        private val delegate: XposedInterface.Chain,
    ) : XposedInterface.Chain {
        var proceedInvoked: Boolean = false
            private set
        var lastProceedResult: Any? = null
            private set

        override fun getExecutable(): Executable = delegate.executable
        override fun getThisObject(): Any? = delegate.thisObject
        override fun getArgs(): List<Any?> = delegate.args
        override fun getArg(index: Int): Any? = delegate.getArg(index)

        override fun proceed(): Any? = invokeProceed { delegate.proceed() }
        override fun proceed(args: Array<Any?>): Any? = invokeProceed { delegate.proceed(args) }
        override fun proceedWith(thisObject: Any): Any? = invokeProceed { delegate.proceedWith(thisObject) }
        override fun proceedWith(thisObject: Any, args: Array<Any?>): Any? =
            invokeProceed { delegate.proceedWith(thisObject, args) }

        private inline fun invokeProceed(call: () -> Any?): Any? {
            proceedInvoked = true
            return try {
                call().also { lastProceedResult = it }
            } catch (target: Throwable) {
                throw ProceedInvocationException(target)
            }
        }
    }

    companion object {
        @Volatile
        var currentProcessName: String = ""

        val shared = HookModuleGuard()

        private fun defaultReportTripped(moduleId: HookModuleId, snapshot: HookBreakerSnapshot) {
            HookTelemetryProtocol.reportAsync(
                context = null,
                telemetry = HookModuleTelemetry(
                    moduleId = moduleId,
                    circuitOpen = true,
                    consecutiveFailures = snapshot.consecutiveFailures,
                    lastErrorType = snapshot.lastErrorType,
                    processName = currentProcessName,
                    pid = runCatching { Process.myPid() }.getOrDefault(0),
                    resetGeneration = snapshot.resetGeneration,
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
        }
    }
}
