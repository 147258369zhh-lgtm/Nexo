package io.github.mangi.nexo.fork.tasks

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ProactiveActionPresentationTest {
    @Test fun permissionReadinessCountsEachIndependentGrant() {
        assertEquals(0, MusePermissionHealth(false, false, false, false).readyCount)
        assertEquals(2, MusePermissionHealth(true, false, true, false).readyCount)
        assertEquals(4, MusePermissionHealth(true, true, true, true).readyCount)
    }

    @Test fun pluginDraftKeepsWatcherIdentityAndCannotSelectAnExecutableAction() = runBlocking {
        val proposals = PluginWatcherProposals(this) { error("draft construction does not submit") }
        val draft = proposals.buildPluginWatcherDraft(
            "source", "watch", " ", "a".repeat(90), " CRITICAL ",
            """{"pluginId":"other","watcherId":"other","actionType":"COPY_CODE"}""", " ",
        )
        val payload = JSONObject(draft.actionPayloadJson)
        assertEquals("source", payload.getString("pluginId"))
        assertEquals("watch", payload.getString("watcherId"))
        assertEquals("source", draft.title)
        assertEquals(80, draft.shortSummary.length)
        assertEquals(ProactiveProposalUrgency.HIGH, draft.urgency)
        assertEquals("LOCAL_REVIEW_ONLY", draft.actionType)
        assertEquals("plugin2:source", draft.sourcePackage)
        assertEquals("plugin2:source:watch:" + "a".repeat(90).hashCode(), draft.dedupKey)
    }
}
