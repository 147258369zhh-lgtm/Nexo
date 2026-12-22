package io.github.mangi.nexo.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.zhh_lgtm.nexo.application.api.AppearanceSettings
import io.github.zhh_lgtm.nexo.application.api.MessageTypographySettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class AppearanceJsonCacheTest {
    @Test
    fun reusesDecodedValuesUntilEachRawJsonChanges() {
        val cache = AppearanceJsonCache()
        val appearanceRaw = settingsJson.encodeToString(AppearanceSettings())
        val typographyRaw = settingsJson.encodeToString(MessageTypographySettings())

        assertSame(cache.appearance(appearanceRaw), cache.appearance(appearanceRaw))
        assertSame(cache.typography(typographyRaw), cache.typography(typographyRaw))
        assertNotSame(cache.appearance(appearanceRaw), cache.appearance(appearanceRaw + " "))
        assertNotSame(cache.typography(typographyRaw), cache.typography(typographyRaw + " "))
    }

    @Test
    fun cachedSnapshotStillHonorsIndependentLegacyOverridesAndInvalidation() {
        val snapshotKey = stringPreferencesKey("appearance_diy_snapshot_v2")
        val skinKey = stringPreferencesKey("appearance_skin")
        val raw = settingsJson.encodeToString(AppearanceSettings())
        val cache = AppearanceJsonCache()
        val first = mutablePreferencesOf(snapshotKey to raw, skinKey to "classic").toAppearanceSettings(cache)
        val overridden = mutablePreferencesOf(snapshotKey to raw, skinKey to "liquid_glass").toAppearanceSettings(cache)
        assertEquals("classic", first.skin.persistedValue)
        assertEquals("liquid_glass", overridden.skin.persistedValue)

        val replacement = settingsJson.encodeToString(AppearanceSettings(predictiveBackEnabled = !first.predictiveBackEnabled))
        val changed = mutablePreferencesOf(snapshotKey to replacement).toAppearanceSettings(cache)
        assertEquals(!first.predictiveBackEnabled, changed.predictiveBackEnabled)
    }

    @Test
    fun compatibilityReplacementRunsBeforeCachedDecode() {
        val cache = AppearanceJsonCache()
        val raw = settingsJson.encodeToString(AppearanceSettings()).replace("DUOTONE", "DOPAMINE_CLASH")
        assertEquals("classic_warm_harmony", cache.appearance(raw)?.iconStyle?.persistedValue)
        assertSame(cache.appearance(raw), cache.appearance(raw))
    }
}
