package io.github.mangi.nexo.agent.tool

import android.app.Application
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.util.concurrent.CancellationException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DeviceDataBoundaryTest {
    @Test
    fun missingProjectionCannotFallBackToAllColumns() {
        assertEquals(listOf("TIME"), privateSnapshotColumns(listOf("TIME", "CONTENT"), setOf("TIME", "secret")))
        assertThrows(IllegalArgumentException::class.java) {
            privateSnapshotColumns(listOf("TIME"), setOf("secret"))
        }
    }

    @Test
    fun deniedHistoryDoesNotReadAndCancellationDoesNotBecomeAnEmptyResult() {
        var allowed = false
        var reads = 0
        val access = object : DeviceNotificationAccess {
            override fun isEnabled() = allowed
            override fun currentNotifications(): Array<android.service.notification.StatusBarNotification>? =
                error("No live notifications requested")
            override fun search(query: String, packageName: String, maxAgeHours: Int, limit: Int): String {
                reads++
                throw CancellationException()
            }
        }
        BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { false }).use { root ->
            val context = RuntimeEnvironment.getApplication()
            val tools = DeviceNotificationTools(root, { false }, { false }, AgentColorOsMemoryTools(context, root), access)
            val denied = JSONObject(tools.searchPersonalOrders(JSONObject()).content)
            assertEquals("NOTIFICATION_HISTORY_ACCESS_REQUIRED", denied.getJSONObject("notification_history").getString("code"))
            assertEquals(0, reads)
            allowed = true
            assertThrows(CancellationException::class.java) { tools.searchPersonalOrders(JSONObject()) }
            assertEquals(1, reads)
        }
    }
}
