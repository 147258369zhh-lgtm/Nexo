package io.github.mangi.nexo.agent.voice

import android.app.Application
import android.content.ComponentName
import android.service.voice.VoiceInteractionSession
import android.text.InputType
import io.github.mangi.nexo.core.AssistantContextFlags
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoAssistantScreenContextTest {
    @Test
    fun replacingEntryClosesOldContextAndOldOwnerCannotClearNewEntry() = runBlocking {
        val old = NexoAssistantScreenContexts.begin(0, listOf(ComponentName("old.app", "OldActivity")))
        val current = NexoAssistantScreenContexts.begin(0, listOf(ComponentName("current.app", "CurrentActivity")))
        try {
            NexoAssistantScreenContexts.release(old.id)
            assertSame(current, NexoAssistantScreenContexts.find(current.id))
            assertNull(NexoAssistantScreenContexts.find(old.id))
            assertEquals("", old.snapshot().text)
            assertTrue(current.snapshot().text.contains("current.app"))
            assertFalse(current.snapshot().text.contains("old.app"))
        } finally {
            NexoAssistantScreenContexts.release(current.id)
        }
    }

    @Test
    fun deniedScreenshotStillProvidesApplicationIdentity() = runBlocking {
        val capture = NexoAssistantScreenContext(
            VoiceInteractionSession.SHOW_WITH_SCREENSHOT,
            listOf(ComponentName("current.app", "CurrentActivity")),
        )
        try {
            capture.acceptScreenshot(null)
            val snapshot = capture.snapshot()
            assertNull(snapshot.image)
            assertTrue(snapshot.text.contains("current.app"))
            assertTrue(snapshot.text.contains("未提供可用截图"))
        } finally { capture.close() }
    }

    @Test
    fun closedEntryRejectsLateScreenshotAndReleasesContext() = runBlocking {
        val capture = NexoAssistantScreenContext(0, listOf(ComponentName("closed.app", "Activity")))
        capture.close()
        capture.acceptScreenshot(null)
        assertEquals(NexoAssistantScreenContext.Snapshot(), capture.snapshot())
    }

    @Test
    fun flagsRequestBothChannelsAndAndroid17ScreenContent() {
        val older = AssistantContextFlags.forSdk(34)
        assertTrue(older and VoiceInteractionSession.SHOW_WITH_ASSIST != 0)
        assertTrue(older and VoiceInteractionSession.SHOW_WITH_SCREENSHOT != 0)
        assertEquals(0, older and VoiceInteractionSession.SHOW_WITH_ASSIST_STRUCTURE_SCREEN_CONTENT)
        assertTrue(AssistantContextFlags.forSdk(37) and VoiceInteractionSession.SHOW_WITH_ASSIST_STRUCTURE_SCREEN_CONTENT != 0)
    }

    @Test
    fun passwordNodesAreExcludedWithoutExcludingOrdinaryTextFields() {
        assertTrue(NexoAssistContentReader.isPassword(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertTrue(NexoAssistContentReader.isPassword(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
        assertTrue(NexoAssistContentReader.isPassword(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertFalse(NexoAssistContentReader.isPassword(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS))
    }

    @Test
    fun snapshotResolvesPersistedBridgeContextEvenWhenStaticRamIsEmpty() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val capture = NexoAssistantScreenContexts.begin(
            0,
            listOf(ComponentName("bridge.app", "BridgeActivity")),
            context,
        )
        try {
            // Simulate main process having empty static RAM while :voice already wrote to disk.
            NexoAssistantScreenContexts::class.java.getDeclaredField("current").apply {
                isAccessible = true
                set(NexoAssistantScreenContexts, null)
            }
            assertNull(NexoAssistantScreenContexts.find(capture.id))

            val snapshot = NexoAssistantScreenContexts.snapshot(context, capture.id, capture.readyMessenger)
            assertTrue(snapshot.text.contains("bridge.app"))
            assertFalse(AssistantScreenContextBridge.entryDir(context, capture.id).exists())
        } finally {
            capture.close()
        }
    }
}
