package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.ConversationMessage
import java.nio.file.Files
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentCoreTest {
    @Test
    fun profileCatalogSavesLoadsAndDeletesCustomSpecialistAndRespectsForbiddenTools() {
        val dir = Files.createTempDirectory("subagent-profiles").toFile()
        val saved = SubagentProfileCatalog.saveCustomProfile(
            name = "bill-auditor",
            description = "核对个人账单异常",
            prompt = "只读核对账单，不执行修改。",
            whenToUse = "需要核查消费明细时",
            tools = listOf("summarize_bills", "tap", "subagent"),
            agentsDir = dir,
        )
        assertEquals("bill-auditor", saved.name)
        assertTrue(saved.isToolAllowed("summarize_bills"))
        assertFalse(saved.isToolAllowed("tap"))
        assertFalse(saved.isToolAllowed("subagent"))

        val loaded = SubagentProfileCatalog.get("bill-auditor", agentsDir = dir)
        assertNotNull(loaded)
        assertEquals("核对个人账单异常", loaded!!.summary)
        assertTrue(SubagentProfileCatalog.deleteCustomProfile("bill-auditor", agentsDir = dir))
    }

    @Test
    fun activitySnapshotWireEncodingStaysBoundedAndSessionStoreResumesCleanly() {
        val hugeSteps = (1..40).map {
            SubagentStepSnapshot(id = "s$it", kind = SubagentStepSnapshot.KIND_TOOL, title = "step $it", detail = "x".repeat(400))
        }
        val snap = SubagentActivitySnapshot(
            subagentId = "sub_1",
            subagentType = "explore",
            description = "scan repo",
            prompt = "p".repeat(5_000),
            steps = hugeSteps,
            output = "o".repeat(5_000),
        )
        val wire = snap.encodeForWire()
        assertTrue(wire.length <= 15_000)
        assertEquals("explore", SubagentActivitySnapshot.decode(wire)?.subagentType)

        val created = SubagentSessionStore.create("conv-test", SubagentProfile.EXPLORE)
        SubagentSessionStore.complete(
            "conv-test",
            created,
            listOf(ConversationMessage(role = "user", content = "check"), ConversationMessage(role = "assistant", content = "ok")),
        )
        val resumed = SubagentSessionStore.resume("conv-test", created)
        assertNotNull(resumed)
        assertEquals(2, resumed!!.history.size)
        SubagentSessionStore.releaseRunning("conv-test", resumed)

        val schemas = JSONArray()
        AgentSubagentToolCatalog.appendSchemas(schemas, SubagentProfile.BUILTIN_PROFILES, maxParallelAgents = 4)
        assertEquals(2, schemas.length())
    }
}
