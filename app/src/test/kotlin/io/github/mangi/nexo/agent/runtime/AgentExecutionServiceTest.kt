package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Looper
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.overlay.AgentOverlayStatus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 34], application = Application::class)
class AgentExecutionServiceTest {
    @Test
    @Config(sdk = [33, 36])
    fun singlePrivateCardRedactsFreeFormToolDataAndExposesControls() {
        val context = RuntimeEnvironment.getApplication()
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(AgentExecutionService.acquire(context, "test:private") {})
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            AgentExecutionService.updateRunStatus(context, AgentOverlayStatus.RunningTool("private-input"), 1,
                RunProgressPresentation.GuiAction("test:private", false), progressCurrent = 3, modelName = "GLM-5.4")
            shadowOf(Looper.getMainLooper()).idle()
            val card = manager.activeNotifications.single().notification
            assertEquals(Notification.VISIBILITY_PRIVATE, card.visibility)
            assertTrue(card.extras.getString(Notification.EXTRA_TITLE)!!.startsWith("GLM-5.4 · "))
            assertFalse(card.extras.toString().contains("private-input"))
            assertFalse(card.publicVersion.extras.toString().contains("GLM-5.4"))
            assertEquals("第 3 步", card.extras.getString(Notification.EXTRA_TEXT))
            assertEquals(listOf(context.getString(R.string.overlay_pause), context.getString(R.string.execution_stop)),
                card.actions.map { it.title.toString() })
            assertTrue(card.getLargeIcon() == null)
            val health = RunProgressPresentation.health(context)
            assertEquals(Build.VERSION.SDK_INT >= 36, health != null)
            assertEquals(1, manager.activeNotifications.size)
        } finally {
            AgentExecutionService.updateRunStatus(context, null, 0)
            AgentExecutionService.release("test:private")
            shadowOf(Looper.getMainLooper()).idle()
            controller.destroy()
        }
    }

    @Test
    fun handoffWaitsForStartCommandAcknowledgement() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val leaseId = "test:handoff-ack"
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            AgentExecutionService.acquireForHandoff(context, leaseId) {}
        }
        val intent = requireNotNull(shadowOf(context).nextStartedService)
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            assertFalse(pending.isCompleted)
            controller.get().onStartCommand(intent, 0, 1)
            yield()
            assertTrue(pending.await())
        } finally {
            AgentExecutionService.release(leaseId)
            shadowOf(Looper.getMainLooper()).idle()
            controller.destroy()
        }
    }
    @Test
    fun releasedBeforeStartCallbackKeepsForegroundUntilStartIsDelivered() {
        val context = RuntimeEnvironment.getApplication()
        val leaseId = "test:pending-start"
        assertTrue(AgentExecutionService.acquire(context, leaseId) {})
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            val service = controller.get()
            AgentExecutionService.release(leaseId)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(shadowOf(service).isStoppedBySelf)
            assertNotNull(shadowOf(service).lastForegroundNotification)
            service.onStartCommand(Intent(context, AgentExecutionService::class.java), 0, 1)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [33, 36])
    fun agentRunPromotionEndsWhileTerminalSessionRemains() {
        val context = RuntimeEnvironment.getApplication()
        val leaseId = "test:terminal-session"
        assertTrue(AgentExecutionService.acquire(context, leaseId) {})
        AgentExecutionService.updateRunStatus(context, AgentOverlayStatus.Reasoning, activeRunCount = 1)
        shadowOf(Looper.getMainLooper()).idle()
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            val notification = requireNotNull(shadowOf(controller.get()).lastForegroundNotification)
            assertEquals(Build.VERSION.SDK_INT >= 36, notification.extras.getBoolean("android.requestPromotedOngoing"))
            if (Build.VERSION.SDK_INT >= 36) {
                assertEquals(Notification.ProgressStyle::class.java.name, notification.extras.getString(Notification.EXTRA_TEMPLATE))
                assertEquals(context.getString(R.string.overlay_reasoning), notification.extras.getString("android.shortCriticalText"))
            }

            AgentExecutionService.updateRunStatus(context, null, activeRunCount = 0)
            shadowOf(Looper.getMainLooper()).idle()
            val remaining = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
            assertFalse(remaining.extras.getBoolean("android.requestPromotedOngoing"))
            assertFalse(remaining.extras.containsKey("android.shortCriticalText"))
            assertTrue(remaining.flags and Notification.FLAG_ONGOING_EVENT != 0)
        } finally {
            AgentExecutionService.release(leaseId)
            shadowOf(Looper.getMainLooper()).idle()
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [33, 36])
    fun quietRunKeepsForegroundStopAndGivesGuiTakeoverOnlyWhenNeeded() {
        val context = RuntimeEnvironment.getApplication()
        val leaseId = "test:quiet-run"
        assertTrue(AgentExecutionService.acquire(context, leaseId) {})
        AgentExecutionService.updateRunStatus(context, null, activeRunCount = 1)
        shadowOf(Looper.getMainLooper()).idle()
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            val initial = requireNotNull(shadowOf(controller.get()).lastForegroundNotification)
            assertTrue(initial.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertFalse(initial.extras.getBoolean("android.requestPromotedOngoing"))
            assertEquals(listOf(context.getString(R.string.execution_stop)), initial.actions.map { it.title.toString() })
            AgentExecutionService.updateRunStatus(context, null, activeRunCount = 1,
                quietGuiControl = RunProgressPresentation.GuiAction("quiet-run", false))
            shadowOf(Looper.getMainLooper()).idle()
            val updated = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
            assertFalse(updated.extras.getBoolean("android.requestPromotedOngoing"))
            assertEquals(listOf(context.getString(R.string.execution_stop), context.getString(R.string.overlay_pause)),
                updated.actions.map { it.title.toString() })
            AgentExecutionService.updateRunStatus(context, null, activeRunCount = 1,
                quietGuiControl = RunProgressPresentation.GuiAction("quiet-run", true))
            shadowOf(Looper.getMainLooper()).idle()
            val paused = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
            assertEquals(context.getString(R.string.overlay_resume), paused.actions.last().title.toString())
        } finally {
            AgentExecutionService.updateRunStatus(context, null, activeRunCount = 0)
            AgentExecutionService.release(leaseId)
            shadowOf(Looper.getMainLooper()).idle()
            controller.destroy()
        }
    }

    @Test
    fun foregroundExecutionUsesOnlyServiceTypesSupportedByThePlatform() {
        val controller = Robolectric.buildService(AgentExecutionService::class.java).create()
        try {
            val service = controller.get()
            assertNotNull(shadowOf(service).lastForegroundNotification)
            assertEquals(
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE,
                service.foregroundServiceType,
            )
        } finally {
            controller.destroy()
        }
    }
}
