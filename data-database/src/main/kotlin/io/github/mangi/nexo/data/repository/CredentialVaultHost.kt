package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.storage.NexoCoreDatabase
import javax.crypto.SecretKey

fun CredentialVaultRepository(
    context: Context,
    keyProvider: ((create: Boolean) -> SecretKey)? = null,
): CredentialVaultRepository {
    val app = context.applicationContext
    // AndroidX Startup runs in the default process only. Host matching also runs in service processes.
    okhttp3.OkHttp.initialize(app)
    return CredentialVaultRepository(
        dao = { NexoCoreDatabase.get(app).credentialVaultDao() },
        keyProvider = keyProvider,
    )
}
