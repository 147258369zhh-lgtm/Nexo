package io.github.mangi.nexo.fork.tasks

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScreenshotProposalObserverTest {
    private val observer = ScreenshotProposalObserver { error("unexpected store access") }

    @Test fun onlyRecentVisibleScreenshotsAreEligible() {
        val now = 120_000L
        fun match(name: String, seconds: Long) = observer.isScreenshotCandidate(name, "Pictures/Screenshots", seconds, now)
        assertTrue(match("shot.png", 90))
        assertFalse(match("shot.png", 89))
        assertTrue(match("shot.png", 125))
        assertFalse(match("shot.png", 126))
        assertFalse(match(".trashed-shot.png", 120))
        assertFalse(match(".pending-shot.png", 120))
    }

    @Test fun draftRetainsMediaIdentityExpiryAndDeduplication() {
        val draft = observer.buildScreenshotProposalDraft(123, "x".repeat(160))
        assertEquals("screenshot:123", draft.dedupKey)
        assertEquals(ProactiveActions.ACTION_SCREENSHOT_QUICK_ACTIONS, draft.actionType)
        assertEquals(7_200_000L, draft.ttlMs)
        val payload = JSONObject(draft.actionPayloadJson)
        assertEquals("content://media/external/images/media/123", payload.getString("mediaUri"))
        assertEquals(120, payload.getString("displayName").length)
    }
}
