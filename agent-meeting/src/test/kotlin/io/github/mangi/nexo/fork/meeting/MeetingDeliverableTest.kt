package io.github.mangi.nexo.fork.meeting

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingDeliverableTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun failedMovePreservesExistingDocument() {
        val target = folder.newFile("report.md").apply { writeText("original") }
        assertThrows(IOException::class.java) {
            MeetingOutcomeHandoffService.writeMeetingDeliverable(target) { staged ->
                staged.writeText("replacement")
                check(staged.delete())
            }
        }
        assertEquals("original", target.readText())
        assertEquals(listOf(target), folder.root.listFiles()!!.toList())
    }

    @Test fun interruptedWriteCleansStagingAndRetryReplacesOnlyOnSuccess() {
        val target = folder.newFile("report.md").apply { writeText("original") }
        assertThrows(IOException::class.java) {
            MeetingOutcomeHandoffService.writeMeetingDeliverable(target) { staged ->
                staged.writeText("partial")
                throw IOException("disk full")
            }
        }
        assertEquals("original", target.readText())
        assertEquals(listOf(target), folder.root.listFiles()!!.toList())
        MeetingOutcomeHandoffService.writeMeetingDeliverable(target) { it.writeText("完整结果") }
        assertEquals("完整结果", target.readText())
        assertEquals(listOf(target), folder.root.listFiles()!!.toList())
    }
}
