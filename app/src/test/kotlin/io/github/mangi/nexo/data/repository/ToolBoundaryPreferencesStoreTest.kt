package io.github.mangi.nexo.data.repository

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ToolBoundaryPreferencesStoreTest {
    @Test
    fun defaultsKeepRemoteProcessingInAppLinksAndExperimentDisabled() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(ToolBoundaryPreferencesStore.ProcessingScope.ALLOW_REMOTE,
            ToolBoundaryPreferencesStore.processingScope(context))
        assertEquals(ToolBoundaryPreferencesStore.LinkOpenMode.IN_APP,
            ToolBoundaryPreferencesStore.linkOpenMode(context))
        assertFalse(ToolBoundaryPreferencesStore.silentAudioExperimentEnabled(context))
    }

    @Test
    fun userChoicesPersist() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(ToolBoundaryPreferencesStore.setProcessingScope(
            context, ToolBoundaryPreferencesStore.ProcessingScope.LOCAL_ONLY))
        assertTrue(ToolBoundaryPreferencesStore.setLinkOpenMode(
            context, ToolBoundaryPreferencesStore.LinkOpenMode.EXTERNAL))
        assertTrue(ToolBoundaryPreferencesStore.setSilentAudioExperimentEnabled(context, true))
        assertEquals(ToolBoundaryPreferencesStore.ProcessingScope.LOCAL_ONLY,
            ToolBoundaryPreferencesStore.processingScope(context))
        assertEquals(ToolBoundaryPreferencesStore.LinkOpenMode.EXTERNAL,
            ToolBoundaryPreferencesStore.linkOpenMode(context))
        assertTrue(ToolBoundaryPreferencesStore.silentAudioExperimentEnabled(context))
    }
}
