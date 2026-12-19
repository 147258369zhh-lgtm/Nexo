package io.github.mangi.nexo.agent.terminal

import org.junit.Assert.*
import org.junit.Test

class TerminalSessionOutputTest {
    @Test fun overlongCommandOutputCannotHideCompletionOrGrowTheResponseWithoutBound() {
        val output = TerminalSessionOutput()
        val marker = SessionStatusProtocol.newMarker()
        output.begin(marker)
        output.readFrom(("first\n" + "x".repeat(2_000_000) + "\n$marker:17:/home/用户\n").byteInputStream())
        assertTrue(output.text().startsWith("first\n"))
        assertEquals(64 * 1024, output.text().length)
        assertTrue(output.truncated())
        assertEquals(SessionStatusProtocol.Status(17, "/home/用户"), output.status(marker))
        output.clear()
        assertEquals("", output.text())
        assertNull(output.status(marker))
    }

    @Test fun completionIsRetainedEvenAfterBackgroundOutputAndClearsBetweenCommands() {
        val output = TerminalSessionOutput()
        output.begin("marker")
        output.readFrom(("ok\nmarker:4:/tmp\n" + "background".repeat(50_000)).byteInputStream())
        assertEquals("ok", output.text())
        assertFalse(output.truncated())
        assertEquals(SessionStatusProtocol.Status(4, "/tmp"), output.status("marker"))
        output.begin("next")
        output.readFrom((" ".repeat(75_000) + "tail\nnext:0:/tmp\n").byteInputStream())
        assertNull(output.status("marker"))
        assertTrue(output.truncated())
        output.begin("last")
        assertFalse(output.truncated())
        val boundary = "A".repeat(64 * 1024)
        output.readFrom((boundary + "\nlast:0:/home\n").byteInputStream())
        assertEquals(boundary, output.text())
        assertFalse(output.truncated())
    }

    @Test fun partialStatusWaitsForTheEndOfTheLine() {
        val output = TerminalSessionOutput()
        output.begin("marker")
        output.readFrom("data\nmarker:0:/tmp".byteInputStream())
        assertNull(output.status("marker"))
        output.readFrom("/path\r\n".byteInputStream())
        assertEquals(SessionStatusProtocol.Status(0, "/tmp/path"), output.status("marker"))
    }
}
