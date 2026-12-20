package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CliConnectorDispatchTest {
    @Test fun busValidatesBeforeDispatchAndPreservesFailureReceipt() = runBlocking {
        var calls = 0
        val handler = BusCliBridgeHandler({ emptyList() }, { JSONArray() }) { id, tool, args, request ->
            calls++
            assertEquals("connection", id)
            assertEquals("send", tool)
            assertEquals("owner", request.runId)
            JSONObject().put("ok", false).put("code", "DENIED").put("n", args.getInt("n"))
        }
        val request = CliBridgeRequest("bus", "call", positional = listOf("connection", "send"), runId = "owner")
        assertEquals("INVALID_ARGS_JSON", handler.handle(request.copy(args = mapOf("args" to "["))).errorCode)
        assertEquals(0, calls)
        val reply = handler.handle(request.copy(args = mapOf("args" to """{"n":42}""")))
        assertEquals("DENIED", reply.errorCode)
        assertEquals(42, JSONObject(reply.payloadJson).getInt("n"))
        assertEquals(1, calls)
    }

    @Test fun providerAliasesAndLimitsReachConfiguredTools() = runBlocking {
        val drive = DriveCliBridgeHandler("status", "list-folder") { tool, args ->
            assertEquals("list-folder", tool)
            assertEquals("115", args.getString("provider"))
            assertEquals("folder", args.getString("folder_id"))
            assertEquals(200, args.getInt("limit"))
            JSONObject().put("ok", true)
        }
        val args = mapOf("folder-id" to "folder", "limit" to "401")
        assertTrue(drive.handle(CliBridgeRequest("drive", "list", args, listOf("115"))).ok)
        val mail = MailCliBridgeHandler("accounts", "inbox-check") { tool, input ->
            assertEquals("inbox-check", tool)
            assertEquals("id", input.getString("account_id"))
            JSONObject().put("ok", true)
        }
        assertTrue(mail.handle(CliBridgeRequest("mail", "inbox", mapOf("account" to " id "))).ok)
    }

    @Test fun cancellationEscapesCommandErrorMapping() {
        val mail = MailCliBridgeHandler("accounts", "inbox") { _, _ -> throw CancellationException() }
        assertThrows(CancellationException::class.java) {
            runBlocking { mail.handle(CliBridgeRequest("mail", "list")) }
        }
    }
}
