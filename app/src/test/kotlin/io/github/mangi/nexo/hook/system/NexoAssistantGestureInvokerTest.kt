package io.github.mangi.nexo.hook.system

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import io.github.mangi.nexo.agent.voice.NexoVoiceAssistActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 36], application = Application::class)
class NexoAssistantGestureInvokerTest {
    private class GestureContext(base: Context) : ContextWrapper(base) {
        val starts = mutableListOf<Intent>()
        var launchFailure: RuntimeException? = null

        override fun startActivity(intent: Intent) {
            starts += Intent(intent)
            launchFailure?.let { throw it }
        }
    }

    @Test
    fun systemRoutingUsesInstalledApplicationId() {
        assertEquals(io.github.mangi.nexo.BuildConfig.APPLICATION_ID, io.github.mangi.nexo.core.ModuleConfig.NEXO_PACKAGE)
    }

    private fun gestureContext() = GestureContext(RuntimeEnvironment.getApplication())

    @Test
    fun acceptedSystemSessionDoesNotLaunchAnotherActivity() {
        val context = gestureContext()

        assertTrue(NexoAssistantGestureInvoker.launch(context, requestSession = { true }))

        assertTrue(context.starts.isEmpty())
    }

    @Test
    fun failedSessionOpensOnlyTheExistingAssistBridgeWithoutSubmissionOrScreenData() {
        val context = gestureContext()

        assertTrue(NexoAssistantGestureInvoker.launch(context, requestSession = { false }))

        val intent = context.starts.single()
        val expected = ComponentName(context, io.github.mangi.nexo.agent.voice.NexoVoiceAssistActivity::class.java)
        assertEquals(expected, intent.component)
        assertEquals(Intent.ACTION_ASSIST, intent.action)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, intent.flags)
        assertNull(intent.extras)
        assertNull(intent.data)
        assertNull(intent.clipData)
        val activity = context.packageManager.getActivityInfo(expected, 0)
        assertTrue(activity.exported)
        assertTrue(activity.enabled)
    }

    @Test
    fun unprivilegedColorDirectCallerFallsBackAfterSessionPermissionDenial() {
        val context = gestureContext()
        val failures = mutableListOf<Throwable>()

        assertTrue(
            NexoAssistantGestureInvoker.launch(
                context,
                requestSession = { throw SecurityException("Privileged session API") },
                onFailure = failures::add,
            ),
        )

        assertEquals(1, context.starts.size)
        assertEquals(1, failures.size)
        assertTrue(failures.single() is SecurityException)
    }

    @Test
    fun missingNexoOrDeniedActivityStartLeavesTheGestureUnhandled() {
        for (failure in listOf(
            ActivityNotFoundException("Nexo absent or disabled"),
            SecurityException("Activity start rejected"),
        )) {
            val context = gestureContext().apply { launchFailure = failure }
            val failures = mutableListOf<Throwable>()

            assertFalse(
                NexoAssistantGestureInvoker.launch(
                    context,
                    requestSession = { false },
                    onFailure = failures::add,
                ),
            )

            assertEquals(listOf(failure), failures)
            assertEquals(1, context.starts.size)
        }
    }
}
