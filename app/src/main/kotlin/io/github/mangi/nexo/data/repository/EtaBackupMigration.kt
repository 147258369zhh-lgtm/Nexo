package io.github.mangi.nexo.data.repository

import android.content.Context
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Converts exported Eta logical backups into the current Nexo portable-backup contract. */
internal object EtaBackupMigration {
    suspend fun inspect(context: Context, input: InputStream, password: String? = null): NexoBackupSummary =
        withContext(Dispatchers.IO) {
            EtaBackupReader.read(input, password, NexoBackupDocument.FORMAT) { NexoBackupRepository.inspect(context, it) }
        }

    suspend fun import(
        context: Context,
        input: InputStream,
        password: String? = null,
        onCommitted: () -> Unit = {},
        forgetCredentials: (String) -> Unit = ProviderCredentialRepository::forget,
        onPhase: (String) -> Unit = {},
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
    ): NexoBackupSummary = withContext(Dispatchers.IO) {
        EtaBackupReader.read(input, password, NexoBackupDocument.FORMAT, onPhase) { logical ->
            NexoBackupRepository.import(
                context = context,
                input = logical,
                onCommitted = onCommitted,
                forgetCredentials = forgetCredentials,
                onPhase = onPhase,
                providerKeyCipher = providerKeyCipher,
                importMode = NexoBackupImportMode.MERGE,
            )
        }
    }
}
