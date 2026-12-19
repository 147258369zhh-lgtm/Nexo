package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import io.github.zhh_lgtm.nexo.application.api.SettingsGrantDecision
import io.github.zhh_lgtm.nexo.application.api.SettingsGrantEvaluation
import io.github.zhh_lgtm.nexo.application.api.SettingsGrantPolicy
import io.github.zhh_lgtm.nexo.application.api.SettingsGrantSnapshot
import io.github.zhh_lgtm.nexo.application.api.SettingsGrantSubject
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Durable settings grants: which non-user subject may change which setting ids, until when.
 *
 * Every subject carries its own version. Issuing a grant stores the subject's current version;
 * revoking the subject or any single grant bumps that version, so older grants for the same subject
 * stop authorising anything even though their rows stay readable. Single-use grants record their
 * consumption, so a restart cannot replay them.
 */
class SettingsGrantStore(context: Context, private val clock: () -> Long = System::currentTimeMillis) {
    private val preferences = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun list(): List<SettingsGrantSnapshot> = synchronized(lock) { readGrants() }

    fun listFor(subject: SettingsGrantSubject): List<SettingsGrantSnapshot> = synchronized(lock) {
        SettingsGrantPolicy.governing(readGrants(), subject)
    }

    fun currentVersionFor(subject: SettingsGrantSubject): Long = synchronized(lock) {
        governingVersion(readVersions(), subject)
    }

    fun issue(
        subject: SettingsGrantSubject,
        scope: List<String>,
        validUntil: Long,
        singleUse: Boolean = false,
    ): SettingsGrantSnapshot = synchronized(lock) {
        val normalized = scope.map(String::trim).filter(String::isNotBlank)
        SettingsGrantPolicy.invalidScopeReason(normalized)?.let { reason ->
            throw NexoControlException("INVALID_GRANT_SCOPE", reason)
        }
        val now = clock()
        require(validUntil > now) { "授权期限必须晚于当前时间" }
        val versions = readVersions()
        // The issued version must match what evaluate() computes, otherwise a new grant would look
        // stale the moment a broader wildcard grant for the same subject was revoked.
        val version = governingVersion(versions, subject)
        val grants = readGrants()
        val snapshot = SettingsGrantSnapshot(
            id = UUID.randomUUID().toString(),
            version = version,
            subject = subject,
            scope = normalized,
            issuedAt = now,
            validUntil = validUntil,
            singleUse = singleUse,
        )
        write(grants + snapshot, versions)
        snapshot
    }

    /** Revokes one grant and bumps its subject version so every sibling grant goes stale too. */
    fun revoke(grantId: String): Boolean = synchronized(lock) {
        val grants = readGrants()
        val target = grants.firstOrNull { it.id == grantId && it.revokedAt == null } ?: return false
        val now = clock()
        val versions = readVersions().also { bump(it, target.subject) }
        // The version bump already invalidates siblings; marking them revoked keeps the stored
        // rows readable and shows that no grant for this subject is still live.
        write(
            grants.map { grant ->
                if (grant.subject.actor == target.subject.actor &&
                    (grant.subject.covers(target.subject) || target.subject.covers(grant.subject))
                ) {
                    grant.copy(revokedAt = grant.revokedAt ?: now)
                } else grant
            },
            versions,
        )
        true
    }

    /** Revokes every live grant covering [subject] and advances its version. */
    fun revokeSubject(subject: SettingsGrantSubject): Int = synchronized(lock) {
        val grants = readGrants()
        val now = clock()
        var revoked = 0
        val versions = readVersions().also { bump(it, subject) }
        write(
            grants.map { grant ->
                if (grant.revokedAt == null && grant.subject.covers(subject)) {
                    revoked++
                    grant.copy(revokedAt = now)
                } else grant
            },
            versions,
        )
        revoked
    }

    /**
     * Decides whether [subject] may change [settingId] right now. Read-only: consumption of a
     * single-use grant happens atomically in [consume] before the executor is entered.
     */
    fun authorize(subject: SettingsGrantSubject, settingId: String): SettingsGrantEvaluation {
        val state = try {
            synchronized(lock) { readGrants() to governingVersion(readVersions(), subject) }
        } catch (failure: NexoControlException) {
            return SettingsGrantEvaluation(SettingsGrantDecision.Denied(failure.code, failure.message))
        }
        val evaluation = SettingsGrantPolicy.evaluate(state.first, subject, settingId, state.second, clock())
        // Remote agents stay request-only until a live grant under an explicit scope exists.
        if (subject.actor == SettingsActorKind.REMOTE_AGENT &&
            evaluation.decision == SettingsGrantDecision.Allowed && evaluation.grant == null
        ) {
            return SettingsGrantEvaluation(
                SettingsGrantDecision.Denied("REMOTE_SETTINGS_REQUEST_ONLY", "远端 Agent 只能提出设置修改请求"),
            )
        }
        return evaluation
    }

    /** Recheck the exact authorization after confirmation or waiting for the mutation lock. */
    internal fun isLiveFor(origin: SettingsControlOrigin, settingId: String): Boolean = synchronized(lock) {
        val caller = SettingsGrantSubject(origin.actor, origin.sourceAgent, origin.sourceRunId)
        val grant = readGrants().singleOrNull { it.id == origin.grantId } ?: return false
        grant.subject.covers(caller) && SettingsGrantPolicy.scopeCovers(grant.scope, settingId) &&
            grant.version == governingVersion(readVersions(), caller) &&
            grant.revokedAt == null && clock() < grant.validUntil &&
            if (grant.singleUse) origin.singleUseClaimed && grant.consumedAt != null
            else !origin.singleUseClaimed && grant.consumedAt == null
    }

    fun consume(grantId: String): Boolean = synchronized(lock) {
        val grants = readGrants()
        val target = grants.firstOrNull { it.id == grantId && it.singleUse } ?: return false
        if (target.consumedAt != null || target.revokedAt != null || clock() >= target.validUntil ||
            target.version != governingVersion(readVersions(), target.subject)) return false
        write(grants.map { grant ->
            if (grant.id == grantId) grant.copy(consumedAt = clock()) else grant
        }, readVersions())
        true
    }

    /** A migration carries evidence and constraints, never a live settings execution permit. */
    fun invalidateAfterBackupRestore() = synchronized(lock) {
        val grants = readGrants()
        val now = clock()
        val versions = readVersions()
        grants.map { it.subject }.distinct().forEach { bump(versions, it) }
        write(grants.map { it.copy(revokedAt = it.revokedAt ?: now) }, versions)
    }

    /**
     * Effective revocation version for one caller: the higher of its own key and the actor-wide
     * key it inherits from. Missing keys read as 0, so a subject that never had a grant stays
     * ungoverned and keeps the legacy authority.
     */
    private fun governingVersion(versions: JSONObject, subject: SettingsGrantSubject): Long {
        val exact = subjectKey(subject)
        val wildcard = subjectKey(subject.copy(agent = "", runId = null))
        return maxOf(versions.optLong(exact, 0L), versions.optLong(wildcard, 0L))
    }

    /** Advances the subject's own key, and the inherited actor-wide key when one exists. */
    private fun bump(versions: JSONObject, subject: SettingsGrantSubject) {
        val exact = subjectKey(subject)
        versions.put(exact, versions.optLong(exact, 0L) + 1)
        val wildcard = subjectKey(subject.copy(agent = "", runId = null))
        if (wildcard != exact && versions.has(wildcard)) {
            versions.put(wildcard, versions.optLong(wildcard, 0L) + 1)
        }
    }

    // An absent store is a first run. A damaged store must never restore legacy default authority.
    private inline fun <T> readStorage(read: () -> T): T = try {
        check(preferences.contains(GRANTS) == preferences.contains(VERSIONS))
        read()
    } catch (failure: Exception) {
        throw NexoControlException("SETTINGS_GRANT_STORAGE_INVALID", "设置授权无法读取，请先核对备份")
            .also { it.initCause(failure) }
    }

    private fun readGrants(): List<SettingsGrantSnapshot> = readStorage {
        val raw = checkNotNull(preferences.getString(GRANTS, "[]"))
        val array = JSONArray(raw)
        List(array.length()) { decodeGrant(array.getJSONObject(it)) }.also { grants ->
            check(grants.map { it.id }.distinct().size == grants.size)
        }
    }

    private fun readVersions(): JSONObject = readStorage {
        JSONObject(checkNotNull(preferences.getString(VERSIONS, "{}"))).also { versions ->
            versions.keys().forEach { key -> versions.nonNegativeLong(key) }
        }
    }

    private fun JSONObject.nonNegativeLong(key: String): Long {
        val value = get(key)
        require(value is Int || value is Long)
        return (value as Number).toLong().also { require(it >= 0) }
    }

    private fun write(grants: List<SettingsGrantSnapshot>, versions: JSONObject) {
        val stored = JSONArray().also { array -> grants.forEach { array.put(encodeGrant(it)) } }
        check(preferences.edit().putString(GRANTS, stored.toString()).putString(VERSIONS, versions.toString()).commit()) {
            "设置授权无法写入"
        }
    }

    private fun encodeGrant(grant: SettingsGrantSnapshot) = JSONObject()
        .put("id", grant.id)
        .put("version", grant.version)
        .put("subject", encodeSubject(grant.subject))
        .put("scope", JSONArray(grant.scope))
        .put("issuedAt", grant.issuedAt)
        .put("validUntil", grant.validUntil)
        .put("singleUse", grant.singleUse)
        .put("revokedAt", grant.revokedAt ?: JSONObject.NULL)
        .put("consumedAt", grant.consumedAt ?: JSONObject.NULL)

    private fun decodeGrant(source: JSONObject) = SettingsGrantSnapshot(
        id = (source.get("id") as String).also { require(it.isNotBlank()) },
        version = source.nonNegativeLong("version"),
        subject = decodeSubject(source.getJSONObject("subject")),
        scope = source.getJSONArray("scope").let { array ->
            List(array.length()) { array.get(it) as String }
                .also { require(SettingsGrantPolicy.invalidScopeReason(it) == null) }
        },
        issuedAt = source.nonNegativeLong("issuedAt"),
        validUntil = source.nonNegativeLong("validUntil"),
        singleUse = source.get("singleUse") as Boolean,
        revokedAt = source.optionalTimestamp("revokedAt"),
        consumedAt = source.optionalTimestamp("consumedAt"),
    )

    private fun encodeSubject(subject: SettingsGrantSubject) = JSONObject()
        .put("actor", subject.actor.name)
        .put("agent", subject.agent)
        .put("runId", subject.runId ?: JSONObject.NULL)

    private fun decodeSubject(source: JSONObject) = SettingsGrantSubject(
        actor = SettingsActorKind.valueOf(source.get("actor") as String),
        agent = source.get("agent") as String,
        runId = source.get("runId").takeUnless { it === JSONObject.NULL } as String?,
    )

    /** Stable, JSON-safe identity key; stored as one versions-object key per subject. */
    private fun subjectKey(subject: SettingsGrantSubject) = JSONObject()
        .put("actor", subject.actor.name)
        .put("agent", subject.agent.lowercase())
        .put("runId", subject.runId ?: JSONObject.NULL)
        .toString()

    private fun JSONObject.optionalTimestamp(key: String): Long? =
        if (get(key) === JSONObject.NULL) null else nonNegativeLong(key)

    companion object {
        private val lock = Any()
        private const val PREFS = "nexo_settings_grants"
        private const val GRANTS = "grants"
        private const val VERSIONS = "subject_versions"
    }
}
