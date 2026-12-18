package io.github.mangi.nexo.agent.prompt

import android.app.Application
import io.github.mangi.nexo.agent.runtime.AgentBoundaryStore
import io.github.mangi.nexo.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PromptInjectionStoreTest {
    @Before
    fun setUp() {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        Prefs.localAgentPreferences()!!.edit().clear().commit()
    }

    @Test
    fun legacyBehaviorIsMigratedOnceIntoAGlobalTemplate() {
        assertTrue(AgentBoundaryStore.saveBehavior("回答简洁，先给结论。"))

        val first = PromptInjectionStore.load()
        val second = PromptInjectionStore.load()

        assertEquals("回答简洁，先给结论。", first.templates.single().blocks.single().content)
        assertEquals(PromptTarget.GLOBAL, first.bindings.single().target)
        assertEquals(first.templates.single().id, second.templates.single().id)
    }
}
