package io.github.mangi.nexo.data.datastore

import androidx.datastore.preferences.core.mutablePreferencesOf
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import org.junit.Assert.*
import org.junit.Test

class ModelOrderPreferencesTest {
    @Test fun migrationCannotReinstallAStalePrimaryOrInvalidateAUserOrder() {
        val prefs = mutablePreferencesOf(
            SELECTED_PROVIDER_ID to "provider", SELECTED_MODEL_ID to "new", MODEL_SELECTION_REVISION to 7L,
        )
        prefs.freezeInheritedOrder(ModelCandidateBinding("provider", "old"))
        assertNull(prefs[MODEL_CANDIDATE_SETTINGS])
        assertEquals(7L, prefs[MODEL_SELECTION_REVISION])

        prefs.freezeInheritedOrder(ModelCandidateBinding("provider", "new"))
        assertEquals("new", prefs.globalModelOrder().candidates.first().modelId)
        assertEquals(8L, prefs[MODEL_SELECTION_REVISION])
        val saved = prefs[MODEL_CANDIDATE_SETTINGS]
        prefs.freezeInheritedOrder(ModelCandidateBinding("provider", "new"))
        assertEquals(saved, prefs[MODEL_CANDIDATE_SETTINGS])
        assertEquals(8L, prefs[MODEL_SELECTION_REVISION])
    }

    @Test fun corruptOrderIsNeverOverwrittenByAnAutomaticMigration() {
        val prefs = mutablePreferencesOf(MODEL_CANDIDATE_SETTINGS to "{")
        prefs.freezeInheritedOrder(ModelCandidateBinding("provider", "new"))
        assertEquals("{", prefs[MODEL_CANDIDATE_SETTINGS])
        assertNull(prefs[MODEL_SELECTION_REVISION])
    }

    @Test fun clearingTheSelectionDoesNotReinstateALatePrimary() {
        val prefs = mutablePreferencesOf(MODEL_SELECTION_REVISION to 2L)
        prefs.freezeInheritedOrder(ModelCandidateBinding("provider", "stale"))
        assertNull(prefs[MODEL_CANDIDATE_SETTINGS])
        assertEquals(2L, prefs[MODEL_SELECTION_REVISION])
    }
}
