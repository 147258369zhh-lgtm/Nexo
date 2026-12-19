package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import io.github.zhh_lgtm.nexo.application.api.SettingsGrantDecision
import io.github.zhh_lgtm.nexo.application.api.SettingsGrantSubject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SettingsGrantPersistenceTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private var now = 1_000L
    private val subject = SettingsGrantSubject(SettingsActorKind.REMOTE_AGENT, "peer-a")
    private fun store() = SettingsGrantStore(context) { now }

    @Before fun clearStorage() {
        context.getSharedPreferences("nexo_settings_grants", Context.MODE_PRIVATE).edit().clear().commit()
        now = 1_000L
    }

    private fun deniedCode() = (store().authorize(subject, "settings.learning").decision
        as SettingsGrantDecision.Denied).code

    @Test fun remoteSubjectWithoutGrantStaysRequestOnlyButLocalAgentDoesNot() {
        assertEquals("REMOTE_SETTINGS_REQUEST_ONLY", deniedCode())
        val local = SettingsGrantSubject(SettingsActorKind.LOCAL_AGENT, "agent")
        assertEquals(SettingsGrantDecision.Allowed, store().authorize(local, "settings.learning").decision)
    }

    @Test fun issuedGrantSurvivesANewInstanceUntilItsExpiry() {
        val issued = store().issue(subject, listOf("settings.learning"), validUntil = 5_000)
        assertEquals(SettingsGrantDecision.Allowed, store().authorize(subject, "settings.learning").decision)
        assertEquals(issued.id, store().authorize(subject, "settings.learning").grant?.id)

        now = 5_000
        assertEquals("SETTINGS_GRANT_EXPIRED", deniedCode())
    }

    @Test fun singleUseGrantIsSpentOnlyOnceAcrossRestarts() {
        val issued = store().issue(subject, listOf("settings.learning"), validUntil = 9_000, singleUse = true)
        assertTrue(store().consume(issued.id))
        assertFalse(store().consume(issued.id))
        assertEquals("SETTINGS_GRANT_CONSUMED", deniedCode())
    }

    @Test fun revokingOneGrantAdvancesTheSubjectVersionAndInvalidatesItsSiblings() {
        val first = store().issue(subject, listOf("settings.learning"), validUntil = 9_000)
        val second = store().issue(subject, listOf("settings.learning"), validUntil = 9_000)
        assertEquals(first.version, second.version)

        assertTrue(store().revoke(first.id))
        assertEquals(1L, store().currentVersionFor(subject))
        assertEquals("SETTINGS_GRANT_REVOKED", deniedCode())
        assertEquals(2, store().list().count { it.revokedAt != null })

        // A grant issued after the revocation is current again.
        store().issue(subject, listOf("settings.learning"), validUntil = 9_000)
        assertEquals(SettingsGrantDecision.Allowed, store().authorize(subject, "settings.learning").decision)
    }

    @Test fun revokingTheSubjectClearsEveryScopeAndKeepsRowsReadable() {
        store().issue(subject, listOf("settings.learning"), validUntil = 9_000)
        store().issue(subject, listOf("settings.*"), validUntil = 9_000)
        assertEquals(2, store().revokeSubject(subject))
        assertEquals("SETTINGS_GRANT_REVOKED", deniedCode())
        assertEquals(2, store().list().size)
    }

    @Test fun grantScopeIsEnforcedAndValidated() {
        store().issue(subject, listOf("settings.learning"), validUntil = 9_000)
        assertEquals("SETTINGS_GRANT_SCOPE_DENIED",
            (store().authorize(subject, "settings.model_roles").decision as SettingsGrantDecision.Denied).code)
        assertTrue(runCatching { store().issue(subject, emptyList(), validUntil = 9_000) }.isFailure)
        assertTrue(runCatching { store().issue(subject, listOf("settings.learning"), validUntil = now) }.isFailure)
    }

    @Test fun malformedGrantDataCannotRestoreLegacyAuthorityOrBeOverwritten() {
        val local = SettingsGrantSubject(SettingsActorKind.LOCAL_AGENT, "agent")
        val preferences = context.getSharedPreferences("nexo_settings_grants", Context.MODE_PRIVATE)
        store().issue(local, listOf("settings.learning"), 9_000)
        val original = checkNotNull(preferences.getString("grants", null))
        val malformed = org.json.JSONArray(original).apply { getJSONObject(0).remove("singleUse") }
        for (bad in listOf("", "[", "[null]", malformed.toString())) {
            check(preferences.edit().putString("grants", bad).commit())
            val decision = store().authorize(local, "settings.model_roles").decision
            assertEquals("SETTINGS_GRANT_STORAGE_INVALID", (decision as SettingsGrantDecision.Denied).code)
            assertThrows(NexoControlException::class.java) { store().issue(local, listOf("*"), 9_000) }
            assertEquals(bad, preferences.getString("grants", null))
        }
    }

    @Test fun unreadableEpochNeverAuthorizesAVersionZeroGrant() {
        val preferences = context.getSharedPreferences("nexo_settings_grants", Context.MODE_PRIVATE)
        val grant = store().issue(subject, listOf("settings.learning"), 9_000, singleUse = true)
        for (bad in listOf("{", "{\"invalid\":false}", null)) {
            check(preferences.edit().putString("subject_versions", bad).commit())
            assertEquals("SETTINGS_GRANT_STORAGE_INVALID", deniedCode())
            assertThrows(NexoControlException::class.java) { store().consume(grant.id) }
            assertEquals(bad, preferences.getString("subject_versions", null))
        }
    }

    @Test fun recheckingAnIssuedGrantRequiresTheSameCallerScopeAndSpentClaim() {
        val grant = store().issue(subject, listOf("settings.learning"), 9_000, singleUse = true)
        fun origin(agent: String = subject.agent, claimed: Boolean = true) =
            SettingsControlOrigin(subject.actor, agent, grantId = grant.id, singleUseClaimed = claimed)
        assertFalse(store().isLiveFor(origin(), "settings.learning"))
        assertTrue(store().consume(grant.id))
        assertTrue(store().isLiveFor(origin(), "settings.learning"))
        assertFalse(store().isLiveFor(origin(claimed = false), "settings.learning"))
        assertFalse(store().isLiveFor(origin("other"), "settings.learning"))
        assertFalse(store().isLiveFor(origin(), "settings.model_roles"))
        assertTrue(store().revoke(grant.id))
        assertFalse(store().isLiveFor(origin(), "settings.learning"))
    }
}
