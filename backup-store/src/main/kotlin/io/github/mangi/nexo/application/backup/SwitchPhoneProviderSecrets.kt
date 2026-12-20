package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.agent.auth.ProviderCredential
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.repository.ProviderApiKeyCipher
import kotlinx.coroutines.CancellationException
import io.github.mangi.nexo.agent.auth.ProviderCredentialStorage
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.data.db.ProviderDao

suspend fun captureProviderSecrets(
    dao: ProviderDao,
    cipher: ProviderApiKeyCipher,
    providerStorage: ProviderCredentialStorage,
    speech: suspend () -> SpeechCredentials?,
    cloudTools: suspend () -> CloudToolsCredentials?,
    logger: AgentLogger,
): PortableSecretsBundle {
    val providerApiKeys = linkedMapOf<String, String>()
    val providerCredentials = linkedMapOf<String, ProviderCredential>()
    dao.providers().forEach { record ->
        val providerId = record.provider.id
        if (record.provider.authMode == ProviderAuthModes.API_KEY &&
            record.provider.apiKeyCiphertext.isNotEmpty()
        ) {
            providerApiKeys[providerId] = cipher.decrypt(providerId, record.provider.apiKeyCiphertext)
        }
        captureOptional { providerStorage.read(providerId) }
            .onSuccess { cred -> if (cred != null) providerCredentials[providerId] = cred }
            .onFailure { logger.warn("Skipped unreadable provider credential: ${it.safeLogType()}") }
    }
    val speechCredentials = captureOptional { speech() }
        .getOrNull()
        ?.takeIf { PortableSecretsBundle(speechCredentials = it).hasCredentials() }
    val cloudToolsCredentials = captureOptional { cloudTools() }
        .getOrNull()
        ?.takeIf { PortableSecretsBundle(cloudToolsCredentials = it).hasCredentials() }
    return PortableSecretsBundle(
        providerApiKeys = providerApiKeys,
        providerCredentials = providerCredentials,
        speechCredentials = speechCredentials,
        cloudToolsCredentials = cloudToolsCredentials,
    )
}

/** The staged ciphertext already belongs to the destination Keystore. */
fun PortableSecretsBundle.providerCiphertextsForRestore(
    encrypt: (String, String) -> String,
): Map<String, String> {
    val ciphertexts = linkedMapOf<String, String>()
    ciphertexts.putAll(restoredProviderApiKeyCiphertexts)
    providerApiKeys.forEach { (id, plainKey) ->
        if (plainKey.isNotEmpty() && id !in ciphertexts) {
            ciphertexts[id] = encrypt(id, plainKey)
        }
    }
    return ciphertexts
}

inline fun <T> captureOptional(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}
