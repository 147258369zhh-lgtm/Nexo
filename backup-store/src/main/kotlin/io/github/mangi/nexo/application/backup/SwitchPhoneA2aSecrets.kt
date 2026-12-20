package io.github.mangi.nexo.application.backup

import androidx.room.RoomDatabase
import io.github.zhh_lgtm.nexo.kernel.api.AliasCredentialStore

fun PortableSecretsBundle.withA2aSecrets(
    database: () -> RoomDatabase,
    a2aStorage: AliasCredentialStore,
    loadInbound: () -> String?,
): PortableSecretsBundle {
    val a2aBearerTokens = linkedMapOf<String, String>()
    captureOptional {
        val a2aSqlite = database().openHelper.readableDatabase
        captureOptional { a2aSqlite.query("PRAGMA busy_timeout = 5000").use { it.moveToFirst() } }
        a2aSqlite.query(
            "SELECT authSecretAlias FROM a2a_agents WHERE authSecretAlias IS NOT NULL",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val alias = cursor.getString(0) ?: continue
                captureOptional { a2aStorage.load(alias) }
                    .getOrNull()
                    ?.takeIf(String::isNotBlank)
                    ?.let { a2aBearerTokens[alias] = it }
            }
        }
    }
    val a2aInboundToken = captureOptional { loadInbound() }
        .getOrNull()
        ?.takeIf(String::isNotBlank)
    return copy(a2aBearerTokens = a2aBearerTokens, a2aInboundToken = a2aInboundToken)
}

fun PortableSecretsBundle.restoreA2aSecrets(save: (String, String) -> Unit) {
    a2aBearerTokens.forEach { (alias, token) ->
        if (token.isNotBlank()) save(alias, token)
    }
    a2aInboundToken?.takeIf(String::isNotBlank)?.let { token ->
        save("a2a-inbound-v1", token)
    }
}
