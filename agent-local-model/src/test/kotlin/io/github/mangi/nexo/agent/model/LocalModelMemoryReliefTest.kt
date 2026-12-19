package io.github.mangi.nexo.agent.model

import android.content.ComponentCallbacks2
import org.junit.Assert.*
import org.junit.Test

class LocalModelMemoryReliefTest {
    @Test fun largeRamLowMemoryRatioAndVoiceTrimMappingWorkForAndroid14To17Devices() {
        val gib = 1024L * 1024L * 1024L
        // 16GB device with 1.5 GiB available (<12% ratio) must be detected as low memory even when lowMemory == false.
        assertTrue(LocalMemoryPressure.isLowMemoryInfo(lowMemory = false, availMem = 1_500L * 1024L * 1024L, totalMem = 16L * gib))
        assertFalse(LocalMemoryPressure.isLowMemoryInfo(lowMemory = false, availMem = 4L * gib, totalMem = 16L * gib))
        assertFalse(LocalMemoryPressure.isLowMemoryInfo(lowMemory = false, availMem = 0L, totalMem = 0L))

        assertEquals(
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            NexoLocalEngines.mapVoiceReliefTrimLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, includeExclusive = false),
        )
        assertEquals(
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            NexoLocalEngines.mapVoiceReliefTrimLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, includeExclusive = false),
        )
        assertEquals(
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
            NexoLocalEngines.mapVoiceReliefTrimLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, includeExclusive = true),
        )
    }
}
