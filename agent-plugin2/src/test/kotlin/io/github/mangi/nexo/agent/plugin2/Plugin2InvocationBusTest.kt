package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Plugin2InvocationBusTest {
    private val manifest = Plugin2ManifestParser.parse(
        """{
            "manifestVersion":1, "id":"dev.tools", "name":"Demo", "version":"1.0.0",
            "contributes":{
                "tools":[{"id":"go","handler":"tools.go","inputSchema":"schema.json"}],
                "hooks":[
                    {"id":"a","event":"agent.tool.after","handler":"audit"},
                    {"id":"b","event":"agent.tool.before","handler":"filter","mode":"transform"}
                ]
            }
        }""",
    ).copy(runtime = Plugin2RuntimeRef("quickjs", "main.js"))
    private val record = Plugin2Record(
        manifest.id, manifest.version, true, true, "dev", "", "", 1L, 1L, manifest = manifest,
    )
    private val host = Host()
    private val bus = Plugin2InvocationBus(host)

    private inner class Host : Plugin2InvocationHost, Plugin2ToolRegistry {
        override val store: Plugin2ToolRegistry get() = this
        var safe = false
        var watches = 0
        val log = Plugin2RuntimeLog()
        var handlerCall: (String, JSONObject, Plugin2Record?, PluginInvocationPath) -> JSONObject =
            { _, args, _, _ -> args }
        var approval: (suspend (MiniAppToolApprovalRequest) -> Boolean)? = null

        override fun findRecord(pluginId: String) = record.takeIf { it.id == pluginId }
        override fun isSafeMode() = safe
        override fun listOperational() = listOf(record)
        override fun appendLog(pluginId: String, level: String, message: String) =
            log.appendLog(pluginId, level, message)

        override suspend fun invokeHandler(
            pluginId: String,
            handler: String,
            args: JSONObject,
            expectedRecord: Plugin2Record?,
            invocationPath: PluginInvocationPath,
        ): JSONObject = handlerCall(handler, args, expectedRecord, invocationPath)

        override suspend fun invokePage(
            pluginId: String,
            method: String,
            params: JSONObject,
            expectedRecord: Plugin2Record?,
            approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)?,
            onStreamChunk: ((String) -> Unit)?,
        ): JSONObject {
            assertSame(record, expectedRecord)
            assertSame(approval, approveToolCall)
            onStreamChunk?.invoke(method)
            return params
        }

        override suspend fun dispatchBroker(
            pluginId: String,
            method: String,
            params: JSONObject,
            expectedRecord: Plugin2Record?,
            approveToolCall: (suspend (MiniAppToolApprovalRequest) -> Boolean)?,
        ): JSONObject {
            assertEquals(record.id, pluginId)
            assertSame(approval, approveToolCall)
            if (method == "bus.call") assertSame(record, expectedRecord) else assertEquals("tools.invoke", method)
            return params
        }

        override suspend fun dispatchEventWatchers(event: String, payload: JSONObject, recipientPluginId: String?) {
            watches++
        }
    }

    @Test fun concurrentCallsPublishAnOrderedBoundedTrace() {
        runBlocking {
            repeat(16) {
                launch(Dispatchers.Default) {
                    repeat(64) { bus.invokeUiDirect(record.id, "hello") }
                }
            }
        }
        assertEquals((897L..1024L).toList(), bus.traces.value.map { it.seq })
        assertTrue(bus.traces.value.all { it.ok && it.origin == PolicyOrigin.LOCAL_USER })
    }

    @Test fun scheduledActionBindsCurrentRecordAndCopiesArguments() = runBlocking {
        val original = JSONObject().put("nested", JSONObject())
        host.handlerCall = { handler, args, current, path ->
            assertSame(record, current)
            assertEquals(PluginInvocationPath.SYSTEM_EVENT_OR_SCHEDULE, path)
            assertEquals("tools.go", handler)
            args.getJSONObject("nested").put("changed", true)
            args
        }
        val event = bus.invokeScheduledAction(record.id, "go", original, "run")
        assertEquals("run", event.getString("_taskRunId"))
        assertEquals(Plugin2HookEvents.SCHEDULE_FIRED, event.getString("_event"))
        assertFalse(original.has("_event"))
        assertFalse(original.getJSONObject("nested").has("changed"))
    }

    @Test fun pageApprovalAndStreamingRemainSeparateFromReverseBrokerCalls() = runBlocking {
        val args = JSONObject()
        host.approval = { false }
        var chunk = ""
        assertSame(args, bus.invokePluginUiBridge(record.id, "stream", args, record, host.approval) { chunk = it })
        assertEquals("stream", chunk)
        assertSame(args, bus.handleBusCall(record, args, host.approval))
        val export = bus.invokePluginExport(record.id, "external", "dev.vendor", "1.0.0", 3, args, host.approval)
        assertEquals("dev.vendor", export.getString("providerId"))
        assertEquals(3, export.getInt("contractVersion"))
        assertSame(args, export.getJSONObject("args"))
    }

    @Test fun safeModeSuppressesWatchersAndRejectsSchedules() {
        host.safe = true
        assertTrue(runBlocking { bus.invokeSystemEvent("refresh") }.isEmpty())
        assertEquals(0, host.watches)
        val denial = assertThrows(Plugin2InvocationDenied::class.java) {
            runBlocking { bus.invokeScheduledAction(record.id, "go") }
        }
        assertEquals("PLUGIN2_SAFE_MODE", denial.code)
        assertEquals(denial.code, bus.traces.value.last().errorCode)
    }

    @Test fun cancelledRunWithoutMatchingHandlersNeverStartsWatchers() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                cancel()
                bus.invokeSystemEvent("refresh")
            }
        }
        assertEquals(0, host.watches)
    }

    private class Stop : RuntimeException(), RunStopSignal

    @Test fun transformsPreserveStopSignalsAndOnlyLogErrorCodes() {
        val entry = Plugin2ToolEntry("go", record, manifest.contributes.tools.single(), JSONObject())
        host.handlerCall = { _, _, _, _ -> throw Stop() }
        assertThrows(Stop::class.java) {
            runBlocking { bus.eventDispatcher.dispatchToolBefore(entry, JSONObject()) }
        }
        assertTrue(host.log.logsFor(record.id).isEmpty())
        host.handlerCall = { _, _, _, _ -> throw Plugin2InvocationDenied("private data", "BLOCKED") }
        runBlocking { bus.eventDispatcher.dispatchToolBefore(entry, JSONObject()) }
        val message = host.log.logsFor(record.id).single().message
        assertTrue(message.endsWith("BLOCKED"))
        assertFalse(message.contains("private data"))
    }

    @Test fun eventFailureDoesNotExposePayloadAndStillRunsWatchers() = runBlocking {
        host.handlerCall = { _, _, _, _ -> throw Plugin2InvocationDenied("private data", "BLOCKED") }
        val outcome = bus.invokeSystemEvent(Plugin2HookEvents.AGENT_TOOL_AFTER).single()
        assertFalse(outcome.ok)
        assertEquals("BLOCKED", bus.traces.value.single().errorCode)
        assertEquals(1, host.watches)
    }

    @Test fun clearingOneLogRetainsIndependentSnapshotsAndOtherPlugins() {
        repeat(201) { host.log.appendLog("a", "INFO", "$it" + "a".repeat(900)) }
        host.log.appendLog("b", "INFO", "saved")
        val entries = host.log.logsFor("a")
        host.log.clearLogs("a")
        assertEquals(200, entries.size)
        assertTrue(entries.first().message.startsWith("1a"))
        assertTrue(entries.all { it.message.length == 800 })
        assertTrue(host.log.logsFor("a").isEmpty())
        assertEquals("saved", host.log.logsFor("b").single().message)
    }
}
