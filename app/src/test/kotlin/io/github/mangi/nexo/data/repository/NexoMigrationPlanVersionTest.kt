package io.github.mangi.nexo.data.repository

import androidx.room.support.getSupportWrapper
import android.app.Application
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import io.github.mangi.nexo.storage.NexoCoreDatabase
import io.github.mangi.nexo.storage.NexoMetricsDatabase
import io.github.mangi.nexo.storage.NexoRunDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36, 37], application = Application::class)
class NexoMigrationPlanVersionTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @After
    fun close() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun migrationInventoryMatchesActualFourPlusOneRoomVersions() {
        assertEquals(
            NexoCoreDatabase.get(context).getSupportWrapper().version,
            NexoMigrationPlan.entries.single { it.databaseName == DatabaseRegistry.CORE_DB_NAME }.currentVersion,
        )
        assertEquals(
            NexoRunDatabase.get(context).openHelper.readableDatabase.version,
            NexoMigrationPlan.entries.single { it.databaseName == DatabaseRegistry.RUN_DB_NAME }.currentVersion,
        )
        assertEquals(
            NexoAutomationDatabase.get(context).openHelper.readableDatabase.version,
            NexoMigrationPlan.entries.single { it.databaseName == DatabaseRegistry.AUTOMATION_DB_NAME }.currentVersion,
        )
        assertEquals(
            NexoMetricsDatabase.get(context).openHelper.readableDatabase.version,
            NexoMigrationPlan.entries.single { it.databaseName == DatabaseRegistry.METRICS_DB_NAME }.currentVersion,
        )
        assertEquals(
            A2ADatabase.get(context).openHelper.readableDatabase.version,
            NexoMigrationPlan.entries.single { it.databaseName == DatabaseRegistry.A2A_DB_NAME }.currentVersion,
        )
    }
}
