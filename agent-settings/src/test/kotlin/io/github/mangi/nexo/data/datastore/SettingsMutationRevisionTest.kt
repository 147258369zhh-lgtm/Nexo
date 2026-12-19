package io.github.mangi.nexo.data.datastore

import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsMutationRevisionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun delayedWriteCannotOverrideAnInterveningUserSelectionEvenAfterReturningToOriginalValue() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // The JVM File.renameTo implementation cannot replace an existing target on Windows.
        // Keep a real disk-backed DataStore and atomic replacement without delete-then-rename.
        val fileSystem = object : ForwardingFileSystem(FileSystem.SYSTEM) {
            override fun atomicMove(source: Path, target: Path) {
                Files.move(source.toNioPath(), target.toNioPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            }
        }
        val store = PreferenceDataStoreFactory.create(
            storage = OkioStorage(fileSystem, PreferencesSerializer, producePath = {
                temp.root.resolve("test.preferences_pb").toOkioPath()
            }), scope = scope,
        )
        val revision = longPreferencesKey("revision")
        val choice = stringPreferencesKey("choice")
        try {
            assertTrue(store.editAtRevision(revision, null) { it[choice] = "original" })
            val read = CompletableDeferred<Long>()
            val finishWarmup = CompletableDeferred<Unit>()
            val warmup = async {
                val expected = checkNotNull(store.data.first()[revision])
                read.complete(expected)
                finishWarmup.await()
                store.editAtRevision(revision, expected) { it[choice] = "delayed" }
            }
            val before = read.await()
            store.editAtRevision(revision, null) { it[choice] = "other" }
            store.editAtRevision(revision, null) { it[choice] = "original" }
            finishWarmup.complete(Unit)
            assertFalse(warmup.await())
            assertEquals("original", store.data.first()[choice])
            assertEquals(before + 2, store.data.first()[revision])
            assertTrue(store.editAtRevision(revision, before + 2) { it[choice] = "new" })
            assertEquals("new", store.data.first()[choice])
        } finally {
            scope.cancel()
        }
    }
}
