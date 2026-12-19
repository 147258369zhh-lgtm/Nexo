package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import io.github.zhh_lgtm.nexo.application.api.SettingsGrantDecision
import io.github.zhh_lgtm.nexo.application.api.SettingsGrantSubject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SettingsGrantStoreTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val subject = SettingsGrantSubject(SettingsActorKind.REMOTE_AGENT, "peer-a")

    @Before fun clearStorage() {
        context.getSharedPreferences("nexo_settings_grants", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun planeGatesRemoteWritesAndOnlyLocalUserIssuesGrants() = runBlocking {
        val plane = NexoSettingsControlPlane.get(context)
        val remoteFailure = runCatching {
            plane.applyJson("settings.learning", org.json.JSONObject().put("enabled", false),
                SettingsActorKind.REMOTE_AGENT, "peer-a")
        }.exceptionOrNull()
        assertEquals("REMOTE_SETTINGS_REQUEST_ONLY", (remoteFailure as NexoControlException).code)

        val issued = plane.issueGrant(subject, listOf("settings.learning"),
            validUntil = System.currentTimeMillis() + 60_000, singleUse = true)
        assertEquals(issued.id, plane.listGrants().single { it.id == issued.id }.id)
        assertEquals(SettingsGrantDecision.Allowed,
            plane.grantDecision("settings.learning", SettingsActorKind.REMOTE_AGENT, "peer-a").decision)

        assertTrue(runCatching { plane.revokeGrantsFor(subject, SettingsActorKind.REMOTE_AGENT) }.isFailure)
        assertTrue(plane.revokeGrant(issued.id))
        assertEquals("SETTINGS_GRANT_REVOKED",
            (plane.grantDecision("settings.learning", SettingsActorKind.REMOTE_AGENT, "peer-a").decision
                as SettingsGrantDecision.Denied).code)
        assertNull(plane.listGrants().firstOrNull { it.id == "missing" })
    }

    @Test fun remoteWriteExecutesOnlyThroughALiveGrantAndSpendsAOneShotUnlock() = runBlocking {
        val plane = NexoSettingsControlPlane.get(context)
        val parameters = org.json.JSONObject().put("enabled", false)
        assertTrue(runCatching {
            plane.applyJson("settings.learning", parameters, SettingsActorKind.REMOTE_AGENT, "peer-a")
        }.isFailure)

        val issued = plane.issueGrant(subject, listOf("settings.learning"),
            validUntil = System.currentTimeMillis() + 60_000, singleUse = true)
        val applied = plane.applyJson("settings.learning", parameters, SettingsActorKind.REMOTE_AGENT, "peer-a")
        assertTrue(applied.getBoolean("ok"))
        assertEquals(false, applied.getJSONObject("after").getBoolean("enabled"))
        assertFalse(plane.listGrants().single { it.id == issued.id }.consumedAt == null)
        assertEquals(issued.id, plane.audit()
            .first { it.has("settingsGrantId") && !it.isNull("settingsGrantId") }
            .getString("settingsGrantId"))

        assertEquals("SETTINGS_GRANT_CONSUMED", (runCatching {
            plane.applyJson("settings.learning", parameters, SettingsActorKind.REMOTE_AGENT, "peer-a")
        }.exceptionOrNull() as NexoControlException).code)
        io.github.mangi.nexo.fork.learning.LearningSettingsStore.setEnabled(context, true)
    }
}
