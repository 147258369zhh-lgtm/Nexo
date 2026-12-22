package io.github.mangi.nexo.fork.tasks

import android.app.Application
import io.github.mangi.nexo.storage.DatabaseRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AutomationDeliveryDaoTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @After
    fun tearDown() {
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun newRunStartsWithEmptyDeliveryStateAndMemoUpdateKeepsRevision() = runBlocking(Dispatchers.IO) {
        val db = AgentTaskDatabase.get(context)
        val dao = db.agentTaskDao()
        val repo = AgentTaskRepository(dao, clock = { 1000L })
        val ids = repo.create(
            AgentTaskDraft(
                title = "晨间简报",
                runKind = AgentTaskRunKind.CHAT,
                targetId = "default",
                promptTemplate = "整理今天的待办",
                schedule = AgentScheduleRule(AgentScheduleKind.DAILY, 1000L, localHour = 8, localMinute = 0),
                missedRunPolicy = MissedRunPolicy.RUN_ONCE,
            ),
        )
        val before = requireNotNull(dao.definition(ids.definitionId))
        assertEquals("", before.memo)

        assertEquals(1, dao.updateDefinitionMemo(ids.definitionId, "上次结论：无新邮件"))
        val after = requireNotNull(dao.definition(ids.definitionId))
        assertEquals("上次结论：无新邮件", after.memo)
        assertEquals(before.updatedAt, after.updatedAt)
        assertEquals(before.policyJson, after.policyJson)

        val runId = requireNotNull(repo.runNow(ids.definitionId))
        val run = requireNotNull(dao.run(runId))
        assertEquals(AutomationDeliveryState.NONE, run.deliveryState)
        assertFalse(run.notified)

        assertEquals(1, dao.claimDeliveryState(runId, AutomationDeliveryState.DELIVERED))
        assertEquals(0, dao.claimDeliveryState(runId, AutomationDeliveryState.SILENT))
        assertEquals(AutomationDeliveryState.DELIVERED, requireNotNull(dao.run(runId)).deliveryState)
        assertTrue(dao.setNotified(runId, true) > 0)
        assertTrue(requireNotNull(dao.run(runId)).notified)
    }
}
