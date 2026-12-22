package io.github.zhh_lgtm.nexo.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRowsTest {
    @org.junit.Test
    fun runtimeDetailsKeepBuildAndExecutionModeAndSkipMissingDevice() {
        val build = "OS." + "0123456789".repeat(20)
        org.junit.Assert.assertEquals(
            listOf("1.2 (30)", "Android 16", "Root", build),
            runtimeDetails("1.2 (30)", "Android 16", "  ", "Root", build),
        )
        org.junit.Assert.assertEquals("device", runtimeDetails("1", "OS", "device", "standard", "build")[2])
    }

    @Test fun homeRowsHaveStableUniqueKeysAndKeepTheirOriginalOrder() {
        val home = settingsGroups(false, emptyList())
        assertEquals(listOf(3, 8, 4, 4), home.map { it.rows.size })
        assertEquals(SettingsDestination.entries.toList(), home.flatMap { it.rows })
        val keys = home.flatMap { listOf(it.key) + it.rows.map(SettingsEntry::key) }
        assertEquals(23, keys.toSet().size)
        assertEquals(0, home[1].rowIndices[SettingsDestination.Memory.key])
        assertEquals(7, home[1].rowIndices[SettingsDestination.AgentMetrics.key])
    }

    @Test fun searchKeysFollowTheCatalogWhenTheResultOrderChanges() {
        val a = SettingsSearchHit(2, "云端模型与路由", "模型与语音") {}
        val b = SettingsSearchHit(33, "云端模型与路由", "模型与语音") {}
        val group = settingsGroups(true, listOf(a, b)).single()
        val reversed = settingsGroups(true, listOf(b, a)).single()
        assertEquals(0, group.rowIndices[a.key])
        assertEquals(1, reversed.rowIndices[a.key])
        assertTrue(settingsGroups(true, emptyList()).isEmpty())
        assertEquals(listOf(b), settingsGroups(true, listOf(b)).single().rows)
    }

    @Test fun oneSurfaceExcludesOnlyTheLastRowsGroupGap() {
        assertEquals(SettingsCardBounds(96, 240), settingsCardBounds(0, 2, 3, 96, 346, 10, 900))
        assertEquals(SettingsCardBounds(41, 83), settingsCardBounds(0, 0, 1, 41, 140, 16, 900))
        assertEquals(SettingsCardBounds(-240, 640), settingsCardBounds(3, 7, 8, 0, 410, 10, 900))
        assertEquals(SettingsCardBounds(120, 640), settingsCardBounds(0, 3, 8, 120, 440, 10, 400))
    }

    @Test fun longSearchGroupsKeepCornersOutsideViewportAndLimitLayerHeight() {
        val card = settingsCardBounds(40, 45, 100, -14, 406, 10, 400)
        assertEquals(-414, card.top)
        assertEquals(806, card.top + card.height)
    }
}
