package io.github.mangi.nexo.agent.runtime

import java.security.MessageDigest

object LegacyRunIds {
    fun runId(legacyId: String) = io.github.zhh_lgtm.nexo.kernel.api.RunId(stableId("run", legacyId))

    /** Legacy profile/session names may contain Unicode; preserve identity without stripping collisions. */
    fun stableId(kind: String, value: String): String =
        if (value.matches(Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,255}$"))) value
        else "$kind-" + MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
