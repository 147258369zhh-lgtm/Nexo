package io.github.mangi.nexo.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit

/** A later accepted write, including the same value, invalidates a pending warm-up. */
internal suspend fun DataStore<Preferences>.editAtRevision(
    key: Preferences.Key<Long>,
    expectedRevision: Long?,
    mutate: (MutablePreferences) -> Unit,
): Boolean {
    var applied = false
    edit { prefs ->
        val current = prefs[key] ?: 0L
        if (expectedRevision != null && expectedRevision != current) return@edit
        mutate(prefs)
        prefs[key] = current + 1
        applied = true
    }
    return applied
}
