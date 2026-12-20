package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Test

class GgufGpuLayersTest {
    @Test fun memoryBoundariesSelectConservativeLayers() {
        val gib = 1024L * 1024 * 1024
        assertEquals(0, ggufGpuLayers(0))
        assertEquals(0, ggufGpuLayers(2 * gib - 1))
        assertEquals(1, ggufGpuLayers(2 * gib))
        assertEquals(4, ggufGpuLayers(4 * gib))
        assertEquals(8, ggufGpuLayers(8 * gib))
    }
}
