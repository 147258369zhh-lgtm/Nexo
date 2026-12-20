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
    fun defaultsKeepRemoteProcessingInAppLinksAndNoAudioExperiment() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(ToolBoundaryPreferencesStore.ProcessingScope.ALLOW_REMOTE,
            ToolBoundaryPreferencesStore.processingScope(context))
        assertEquals(ToolBoundaryPreferencesStore.LinkOpenMode.IN_APP,
            ToolBoundaryPreferencesStore.linkOpenMode(context))
        assertFalse(ToolBoundaryPreferencesStore::class.java.declaredMethods.any { "AudioExperiment" in it.name })
        assertFalse(context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SERVICES)
            .services.orEmpty().any { "AudioExperiment" in it.name })
    }

    @Test
    fun userChoicesPersist() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(ToolBoundaryPreferencesStore.setProcessingScope(
            context, ToolBoundaryPreferencesStore.ProcessingScope.LOCAL_ONLY))
        assertTrue(ToolBoundaryPreferencesStore.setLinkOpenMode(
            context, ToolBoundaryPreferencesStore.LinkOpenMode.EXTERNAL))
        val saved = context.getSharedPreferences("nexo_tool_boundary_preferences", 0).all
        assertEquals(setOf("processing_scope", "link_open_mode"), saved.keys)
        assertEquals(ToolBoundaryPreferencesStore.ProcessingScope.LOCAL_ONLY,
            ToolBoundaryPreferencesStore.processingScope(context))
        assertEquals(ToolBoundaryPreferencesStore.LinkOpenMode.EXTERNAL,
            ToolBoundaryPreferencesStore.linkOpenMode(context))
        assertTrue(saved.values.containsAll(listOf("LOCAL_ONLY", "EXTERNAL")))
    }
}
