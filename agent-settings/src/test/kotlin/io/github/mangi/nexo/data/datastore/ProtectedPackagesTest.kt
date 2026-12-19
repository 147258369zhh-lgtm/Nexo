package io.github.mangi.nexo.data.datastore

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProtectedPackagesTest {
    @Test fun missingKeyIsEmptyButUnreadableOrCancelledDataIsNot() = runBlocking {
        assertTrue(flowOf(emptyPreferences()).readProtectedPackages().isEmpty())
        val key = stringSetPreferencesKey("agent_protected_packages_v1")
        val prefs = mutablePreferencesOf(key to setOf("  Com.Bank  ", ""))
        assertEquals(setOf("com.bank"), flowOf(prefs).readProtectedPackages())
        for (failure in listOf(java.io.IOException("corrupt preferences"), CancellationException("stopped"))) {
            val source = flow<Preferences> { throw failure }
            assertSame(failure, runCatching { source.readProtectedPackages() }.exceptionOrNull())
        }
    }
}
