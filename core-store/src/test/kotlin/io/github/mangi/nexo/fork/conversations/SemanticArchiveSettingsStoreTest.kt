package io.github.mangi.nexo.fork.conversations

import android.app.Application
import io.github.mangi.nexo.agent.model.ConversationArchiveDecision
import io.github.mangi.nexo.agent.model.SemanticArchiveCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SemanticArchiveSettingsStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun semanticArchivePolicyHonorsModeCategoryThresholdsAndProtection() {
        val now = 20L * 24 * 60 * 60 * 1000L
        val fiveDaysAgo = now - 5L * 24 * 60 * 60 * 1000L
        val eligibility = ConversationArchiveEligibility(
            isPinned = false,
            isMeeting = false,
            isRunning = false,
            isExempt = false,
            messageCount = 3,
        )
        val archiveSettings = ConversationArchiveSettings(enabled = false)
        val ephemeralDecision = ConversationArchiveDecision(
            category = SemanticArchiveCategory.EPHEMERAL,
            confidence = 0.85f,
            reason = "单次天气查询",
        )
        val referenceDecision = ConversationArchiveDecision(
            category = SemanticArchiveCategory.REFERENCE,
            confidence = 0.90f,
            reason = "系统架构文档",
        )

        // OFF mode skips all
        assertEquals(
            SemanticArchiveOutcome.ProtectedOrSkipped,
            ConversationArchivePolicy.evaluateSemanticDecision(
                "c1", "天气", fiveDaysAgo, now, eligibility, archiveSettings,
                SemanticArchiveSettings(mode = SemanticArchiveMode.OFF), ephemeralDecision, emptySet(),
            ),
        )

        // SUGGEST_ONLY never auto-archives, creates suggestion
        val suggestResult = ConversationArchivePolicy.evaluateSemanticDecision(
            "c1", "天气", fiveDaysAgo, now, eligibility, archiveSettings,
            SemanticArchiveSettings(mode = SemanticArchiveMode.SUGGEST_ONLY, ephemeralDays = 3),
            ephemeralDecision, emptySet(),
        )
        assertTrue(suggestResult is SemanticArchiveOutcome.Suggest)

        // AUTO archives when confidence & idle days meet threshold
        val autoResult = ConversationArchivePolicy.evaluateSemanticDecision(
            "c1", "天气", fiveDaysAgo, now, eligibility, archiveSettings,
            SemanticArchiveSettings(mode = SemanticArchiveMode.AUTO, ephemeralDays = 3, minConfidence = 0.7f),
            ephemeralDecision, emptySet(),
        )
        assertTrue(autoResult is SemanticArchiveOutcome.AutoArchive)

        // Reference protected stays skipped even in AUTO
        val refResult = ConversationArchivePolicy.evaluateSemanticDecision(
            "c2", "架构文档", fiveDaysAgo, now, eligibility, archiveSettings,
            SemanticArchiveSettings(mode = SemanticArchiveMode.AUTO, protectReference = true),
            referenceDecision, emptySet(),
        )
        assertEquals(SemanticArchiveOutcome.ProtectedOrSkipped, refResult)

        // Explicit permanent user protection overrides AUTO
        val userProtectedResult = ConversationArchivePolicy.evaluateSemanticDecision(
            "c1", "天气", fiveDaysAgo, now, eligibility, archiveSettings,
            SemanticArchiveSettings(mode = SemanticArchiveMode.AUTO, ephemeralDays = 3),
            ephemeralDecision, setOf("c1"),
        )
        assertEquals(SemanticArchiveOutcome.ProtectedOrSkipped, userProtectedResult)

        // Settings store persistence & protection clears suggestion
        val entry = SuggestedArchiveEntry("c1", "天气", SemanticArchiveCategory.EPHEMERAL, 0.85f, "短闲聊", now)
        SemanticArchiveSettingsStore.saveSuggestions(context, listOf(entry))
        assertEquals(1, SemanticArchiveSettingsStore.readSuggestions(context).size)
        SemanticArchiveSettingsStore.setProtected(context, "c1", true)
        assertTrue("c1" in SemanticArchiveSettingsStore.readProtectedIds(context))
        assertFalse(SemanticArchiveSettingsStore.readSuggestions(context).any { it.conversationId == "c1" })
    }
}
