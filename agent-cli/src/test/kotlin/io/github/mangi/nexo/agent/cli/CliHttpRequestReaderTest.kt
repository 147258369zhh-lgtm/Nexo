package io.github.mangi.nexo.agent.cli

import org.junit.Assert.*
import org.junit.Test

class CliHttpRequestReaderTest {
    private fun read(headers: String, body: String) =
        ("POST /v1/invoke HTTP/1.1\r\n"+headers+"\r\n\r\n"+body).byteInputStream().buffered().use {
            CliHttpRequestReader.read(it)
        }

    @Test fun declaredLengthMustBeCompleteAndWithinTheBudget() {
        assertEquals("{}", read("Content-Length: 2", "{}")?.body)
        for (length in listOf("3", "-1", "invalid", "2097153", "4294967296")) {
            assertNull(read("Content-Length: $length", "{}"))
        }
        assertNull(read("Content-Length: 2\r\nContent-Length: 2", "{}"))
    }

    @Test fun chunkedInputMustEndCleanlyAndHaveOneFramingMode() {
        val header = "Transfer-Encoding: chunked"
        val chunks = "1\r\n{\r\n1\r\n}\r\n0\r\n"
        assertEquals("{}", read(header, chunks+"X-Trailer: ok\r\n\r\n")?.body)
        assertNull(read(header, chunks))
        assertNull(read(header, chunks+"partial"))
        assertNull(read(header+"\r\nContent-Length: 2", chunks+"\r\n"))
    }
}
