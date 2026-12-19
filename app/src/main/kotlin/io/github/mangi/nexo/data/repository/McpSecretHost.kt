package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.R
import javax.crypto.SecretKey

internal fun McpSecretStore(
    context: Context,
    keyProvider: (create: Boolean) -> SecretKey = McpSecretStore.Companion::secretKey,
): McpSecretStore {
    val app = context.applicationContext
    return McpSecretStore(app, { app.getString(R.string.mcp_credentials_unavailable) }, keyProvider)
}
