package io.github.mangi.nexo.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioDurationCacheTest {
    @Test fun cachesPositiveDurationsByPathAndEvictsLeastRecentlyUsed() {
        val cache = AudioDurationCache(2)
        cache.put("first", 1000)
        cache.put("second", 2000)
        assertEquals(1000L, cache.get("first"))
        cache.put("third", 3000)
        assertNull(cache.get("second"))
        assertEquals(3000L, cache.get("third"))
        cache.put("empty", 0)
        assertNull(cache.get("empty"))
    }
}
