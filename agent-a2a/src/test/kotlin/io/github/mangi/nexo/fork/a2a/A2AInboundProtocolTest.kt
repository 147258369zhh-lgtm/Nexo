package io.github.mangi.nexo.fork.a2a

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class A2AInboundProtocolTest {
    private val protocol = A2AInboundProtocol(43000, { null }, { null })

    @Test fun ambiguousOrIncompleteRequestsDoNotBecomeValidFrames() {
        fun headers(value: String) = protocol.readHeaders((value + "\r\n\r\n").byteInputStream())
        assertNull(headers("Content-Length: 42\r\nContent-Length: 0"))
        assertNull(headers("Content-Length: invalid"))
        assertNull(headers("Origin: first\nsecond"))
        assertNull(headers("Authorization: first\r\nauthorization: second"))
        assertEquals("42", headers("Content-Length: 42")?.get("content-length"))
        assertNull(protocol.readBody("short".byteInputStream(), 8))
    }

    @Test fun textInputIsBoundedAndRejectsBinaryParts() {
        fun prompt(part: A2APart) = A2AInboundText.extractPrompt(A2AMessage("msg", A2ARole.USER, listOf(part)))
        assertEquals("hello", prompt(A2APart(text = " hello ")))
        assertThrows(A2AProtocolException::class.java) { prompt(A2APart(text = "x".repeat(32_001))) }
        assertThrows(A2AProtocolException::class.java) { prompt(A2APart(raw = "YQ==")) }
    }

    @Test fun acceptedMethodAliasesKeepTheirCanonicalNames() {
        assertEquals("SendStreamingMessage", protocol.canonicalRpcMethod("message/stream"))
        assertEquals("SubscribeToTask", protocol.canonicalRpcMethod("tasks/resubscribe"))
    }
}
