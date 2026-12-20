package io.github.mangi.nexo.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.ModelRoleSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemovedModelBindingsTest {
    @Test fun oneEditKeepsOtherProvidersAndOnlyBumpsTheRevisionForAChangedOrder() {
        val order = ModelCandidateSettings(globalOrder = true, candidates = listOf(
            ModelCandidateBinding("a", "gone"), ModelCandidateBinding("b", "keep"),
        ))
        val roles = ModelRoleSettings(
            memoryModelId = "gone", memoryProviderId = "a",
            auxiliaryModelId = "gone", learningModelId = "gone", learningProviderId = "b",
            floatingAssistantModelId = "keep", floatingAssistantProviderId = "b",
        )
        val prefs = mutablePreferencesOf(
            MODEL_SELECTION_REVISION to 8L,
            MODEL_CANDIDATE_SETTINGS to settingsJson.encodeToString(order),
            MODEL_ROLE_SETTINGS to settingsJson.encodeToString(roles),
        )
        repeat(2) { prefs.pruneRemovedModelBindings("a", setOf("gone")) }
        assertEquals(9L, prefs[MODEL_SELECTION_REVISION])
        assertEquals("keep", prefs.globalModelOrder().candidates.single().modelId)
        val saved = settingsJson.decodeFromString<ModelRoleSettings>(requireNotNull(prefs[MODEL_ROLE_SETTINGS]))
        assertEquals(roles.copy(memoryProviderId = null, memoryModelId = null, auxiliaryModelId = null), saved)
    }

    @Test fun unreadableBindingsArePreservedEvenWhenSelectionWouldSynthesizeAFallback() {
        val prefs = mutablePreferencesOf(
            MODEL_CANDIDATE_SETTINGS to "{", MODEL_ROLE_SETTINGS to "[",
            SELECTED_PROVIDER_ID to "a", SELECTED_MODEL_ID to "gone",
        )
        prefs.pruneRemovedModelBindings("a", setOf("gone"))
        assertEquals("{", prefs[MODEL_CANDIDATE_SETTINGS])
        assertEquals("[", prefs[MODEL_ROLE_SETTINGS])
        assertNull(prefs[MODEL_SELECTION_REVISION])
    }
}
