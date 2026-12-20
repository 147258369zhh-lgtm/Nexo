package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CliDeviceRoutingTest {
    @Test fun statusPassesBoundRunInsteadOfUserArguments() = runBlocking {
        var seen: String? = null
        val handler = DeviceCliBridgeHandler(
            statusProvider = { JSONObject() },
            virtualDisplayStatus = { runId -> seen = runId; JSONObject().put("ready", true) },
        )
        val response = handler.handle(CliBridgeRequest("device", "status", mapOf("run_id" to "other"), runId = "owner"))
        assertEquals("owner", seen)
        assertTrue(JSONObject(response.payloadJson).getJSONObject("virtual_display").getBoolean("ready"))
    }

    @Test fun logcatKeepsRunIdentityAndBoundsTheRead() = runBlocking {
        val seen = mutableListOf<Triple<String, Int, String?>>()
        val device = DeviceCliBridgeHandler { tool, args, runId ->
            seen.add(Triple(tool, args.getInt("lines"), runId))
            JSONObject().put("ok", true)
        }
        assertEquals(DataSensitivity.PRIVATE_READ_ONLY, device.commands().single { it.action == "logcat" }.dataSensitivity)
        assertTrue(device.handle(CliBridgeRequest("device", "logcat", mapOf("lines" to "800"), runId = "owner")).ok)
        assertFalse(device.handle(CliBridgeRequest("device", "set-flashlight", mapOf("enabled" to "?"))).ok)
        assertEquals(listOf(Triple("get_logcat", 500, "owner")), seen)
    }

    @Test fun clipboardRejectsOversizeInputBeforeWriteAndPropagatesCancellation() {
        var attempts = 0
        val handler = ClipboardCliBridgeHandler(writer = { attempts++; throw CancellationException("cancel") })
        assertEquals(DataSensitivity.PRIVATE_READ_ONLY, handler.commands().single { it.action == "get" }.dataSensitivity)
        fun write(text: String) = runBlocking {
            handler.handle(CliBridgeRequest("clipboard", "set", mapOf("text" to text)))
        }
        assertFalse(write("x".repeat(256 * 1024 + 1)).ok)
        assertEquals(0, attempts)
        assertThrows(CancellationException::class.java) { write("test") }
        assertEquals(1, attempts)
    }
}
