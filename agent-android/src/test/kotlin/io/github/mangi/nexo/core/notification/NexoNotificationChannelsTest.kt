package io.github.mangi.nexo.core.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NexoNotificationChannelsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(NotificationManager::class.java)

    @Test
    fun createsChannelsAndPreservesExistingSettings() {
        manager.createNotificationChannel(
            NotificationChannel(NexoNotificationChannels.PROGRESS, "Existing", NotificationManager.IMPORTANCE_NONE),
        )
        manager.createNotificationChannel(
            NotificationChannel("old_channel", "Old", NotificationManager.IMPORTANCE_LOW),
        )

        NexoNotificationChannels.ensure(manager)
        NexoNotificationChannels.ensure(manager)

        assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel(NexoNotificationChannels.PROGRESS).importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(NexoNotificationChannels.ALERT).importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel(NexoNotificationChannels.BACKGROUND).importance)
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(NexoNotificationChannels.TRANSFER).importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel(NexoNotificationChannels.AUTOMATION_RESULTS).importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(NexoNotificationChannels.AUTOMATION_ALERTS).importance)
        assertNotNull(manager.getNotificationChannel("old_channel"))
    }
}
