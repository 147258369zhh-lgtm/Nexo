package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MemoryManagementCatalogColdStartTest {
    @Test fun memoryCatalogDoesNotRequireOpeningTheCharacterLibraryFirst() = runBlocking(Dispatchers.IO) {
        val app = RuntimeEnvironment.getApplication()
        AgentMemoryRepository.init(app)
        val owner = CharacterLibrary::class.java.getDeclaredField("context").apply { isAccessible = true }
        owner.set(CharacterRepository, null)
        assertNull(owner.get(CharacterRepository))
        val targets = MemoryManagementCatalog.load(app)
        assertSame(app.applicationContext, owner.get(CharacterRepository))
        assertTrue(targets.scopes.any { it == AgentMemoryScope.GLOBAL })
        assertNotNull(AgentMemoryRepository.snapshot(AgentMemoryScope.GLOBAL))
        assertNotNull(CharacterRepository.list())
    }
}
