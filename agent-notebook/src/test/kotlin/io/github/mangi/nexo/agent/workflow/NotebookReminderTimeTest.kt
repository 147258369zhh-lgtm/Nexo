package io.github.mangi.nexo.agent.workflow

import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotebookReminderTimeTest {
    private val zone = ZoneId.of("Asia/Singapore")
    private val saved = ZonedDateTime.of(2026, 11, 18, 9, 0, 0, 0, zone)

    @Test fun respectsTheNotesDateEvenIfOrganizationRunsTomorrow() {
        val now = saved.plusDays(1)
        val expected = saved.plusDays(1).withHour(15).withMinute(30).toInstant().toEpochMilli()
        assertEquals(expected, notebookReminderTime("明天下午3点半提醒我取快递", saved.toInstant().toEpochMilli(), now))
        assertEquals(expected, notebookReminderTime("明天下午三点三十分提醒我取快递", saved.toInstant().toEpochMilli(), now))
        assertEquals(expected, notebookReminderTime("2026-11-19 15:30 提醒我取快递", saved.toInstant().toEpochMilli(), now))
    }

    @Test fun modelCannotScheduleAPartialOrQuotedClause() {
        val quote = "明天下午三点提醒我取快递"
        assertTrue(notebookReminderClause("日常安排。$quote。", quote))
        assertFalse(notebookReminderClause("不要$quote。", quote))
        assertFalse(notebookReminderClause("提到：“$quote”。", quote))
    }

    @Test fun ambiguousPastAndNonReminderTextRemainUnscheduled() {
        for (quote in listOf("明天8点提醒我", "明天提醒我", "今天07:00提醒我", "明天15:00去开会", "明天15:00或16:00提醒我", "明天15:00不要提醒我")) {
            assertNull(quote, notebookReminderTime(quote, saved.toInstant().toEpochMilli(), saved))
        }
    }
}
