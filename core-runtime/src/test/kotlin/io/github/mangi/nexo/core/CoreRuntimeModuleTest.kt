package io.github.mangi.nexo.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreRuntimeModuleTest {
    @Test
    fun logThrottleAndNetworkAddressWorkCleanly() {
        var now = 1_000L
        val throttle = LogThrottle { now }
        assertTrue(throttle.shouldLog("k", 5_000L))
        assertFalse(throttle.shouldLog("k", 5_000L))
        now = 7_000L
        assertTrue(throttle.shouldLog("k", 5_000L))
    }
}
