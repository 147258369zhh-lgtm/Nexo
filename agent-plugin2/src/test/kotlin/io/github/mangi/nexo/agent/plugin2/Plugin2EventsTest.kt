package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class Plugin2EventsTest {
    private val manifest = Plugin2ManifestParser.parse(
        """{
            "manifestVersion":1, "id":"dev.tools", "name":"Demo", "version":"1.0.0",
            "contributes":{
                "tools":[{"id":"go","handler":"tools.go","inputSchema":"schema.json"}],
                "hooks":[
                    {"id":"a","event":"agent.tool.after","handler":"audit"},
                    {"id":"b","event":"agent.tool.after","handler":"filter","mode":"transform"}
                ]
            },
            "triggers":[
                {"event":"agent.tool.after","handler":"audit"},
                {"event":"agent.tool.after","handler":"notify"}
            ]
        }""",
    )
    private val record = Plugin2Record(
        manifest.id, manifest.version, true, true, "dev", "", "", 1L, 1L, manifest = manifest,
    )

    @Test fun toolIdsAndQualifiedNamesResolveLikeScheduledHandlers() {
        listOf("go", "plugin__dev_tools__go", "tools.go").forEach {
            assertEquals("tools.go", Plugin2ToolCatalog.resolveHandler(record, it))
        }
        assertEquals("custom.handler", Plugin2ToolCatalog.resolveHandler(record, "custom.handler"))
    }

    @Test fun observeAndTriggerHandlersRunOnceWithoutTransformHooks() {
        assertEquals(listOf("audit", "notify"), Plugin2Events.handlers(manifest, Plugin2HookEvents.AGENT_TOOL_AFTER))
    }

    private class Stop : RuntimeException(), RunStopSignal

    @Test fun stopEscapesDispatchWithoutWritingFailureOrMutatingCallerPayload() {
        val args = JSONObject().put("_event", "original")
        assertThrows(Stop::class.java) {
            runBlocking {
                Plugin2Events.invoke(record, "audit", "refresh", args) {
                    assertEquals("refresh", it.getString("_event"))
                    throw Stop()
                }
            }
        }
        assertEquals("original", args.getString("_event"))
    }

    @Test fun ordinaryErrorsOnlyExposeACode() = runBlocking {
        val outcome = Plugin2Events.invoke(record, "audit", "refresh", JSONObject()) {
            throw Plugin2InvocationDenied("private content", "BLOCKED")
        }
        assertFalse(outcome.ok)
        assertEquals("BLOCKED", outcome.error)
    }
}
