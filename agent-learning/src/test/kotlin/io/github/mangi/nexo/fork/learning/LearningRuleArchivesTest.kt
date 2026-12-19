package io.github.mangi.nexo.fork.learning

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LearningRuleArchivesTest {
    private fun change(action: String, entries: String) = LearningRuleChangeEntity(
        "id", "main", 2, action, "source", "body", entries, 10L,
    )

    @Test
    fun rollbackConsumesOnlyTheOriginalArchiveOnce() {
        val promote = change("promote", """["name@host@5"]""")
        val archive = pendingRuleArchives(listOf(promote)).getValue("name@host")
        val rule = LearningRuleEntity("name@host", "fact", "title", "body", 5, "archived", false, 1L, 10L)
        assertTrue(archive.matches(rule, "global"))
        assertFalse(archive.matches(rule.copy(currentVersion = 6), "global"))
        assertFalse(archive.matches(rule.copy(updatedAt = 11L), "global"))
        assertFalse(archive.matches(rule, "project:other"))
        assertTrue(pendingRuleArchives(listOf(promote, change("rollback", """["name@host"]"""))).isEmpty())
        assertTrue(pendingRuleArchives(listOf(promote, change("rollback", "invalid"))).isEmpty())
    }
}
