package io.github.mangi.nexo.fork.meeting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MeetingWriteScopeTest {
    @Test fun equivalentPathsCannotBypassExclusiveWriterChecks() {
        val expected = normalizeMeetingWriteScope("src/main")
        for (alias in listOf("./src/main/", "SRC//main", "src/./main", "src\\main")) {
            assertEquals(expected, normalizeMeetingWriteScope(alias))
        }
    }

    @Test fun ambiguousOrEscapingPathsStayInvalid() {
        for (path in listOf(".", "././", "src/../other", "src/*", "a\nb")) {
            assertThrows(IllegalArgumentException::class.java) { normalizeMeetingWriteScope(path) }
        }
    }
}
