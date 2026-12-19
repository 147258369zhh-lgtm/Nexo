package io.github.mangi.nexo.fork.tasks

import io.github.zhh_lgtm.nexo.kernel.api.JobWakeupTier
import org.junit.Assert.*
import org.junit.Test

class TaskWakeupPlanTest {
    @Test fun planningNeverMutatesTheDeviceAndFailedProbesFallBack() {
        var writes = 0
        val probes = WakeupProbes(
            isRootPrivilegedReady = { error("unavailable") },
            isDozeWhitelisted = { false },
            isHookKeepAliveReady = { false },
            canScheduleExactAlarms = { false },
            ensureDozeWhitelist = { writes++; true },
        )
        val fallback = probes.planAt(1)
        assertEquals(JobWakeupTier.TIER_4_WORKMANAGER_FALLBACK, fallback.tier)
        assertFalse(fallback.exactAlarmArmed)
        val root = probes.copy(isRootPrivilegedReady = { true }).planAt(2)
        assertEquals(JobWakeupTier.TIER_1_ROOT_PRIVILEGED, root.tier)
        assertFalse(root.dozeWhitelisted)
        assertEquals(0, writes)
    }
}
