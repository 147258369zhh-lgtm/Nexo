package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.application.backup.SwitchPhoneBackupScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun NexoBackupOperations.export(context: Context, output: java.io.OutputStream, password: String?, options: NexoBackupOptions,
    progress: (NexoBackupProgress) -> Unit): NexoBackupSummary {
    val validated = options.validated()
    if (validated.format == NexoBackupFormat.FULL) {
        if (password.isNullOrEmpty() &&
            SwitchPhoneBackupScanner.requiresPasswordForSelection(context, validated.selectedModules)
        ) {
            throw NexoBackupException("所选模块包含 API 密钥或登录凭据，请设置备份密码")
        }
        return NexoFullBackupArchive.export(
            context = context,
            output = output,
            password = password,
            onProgress = progress,
            selectedModules = validated.selectedModules,
            includeAppFiles = validated.includeAppFiles,
            includeNotepad = validated.includeNotepad,
            compression = validated.compression,
        )
    }
    if (password.isNullOrEmpty() && NexoBackupContent.MODELS in validated.contents &&
        hasProviderApiKeys(context)) {
        throw NexoBackupException("模型配置包含 API 密钥，请设置备份密码")
    }
    progress(NexoBackupProgress("logical_snapshot"))
    val encrypted = password?.takeIf { it.isNotEmpty() }?.let { NexoBackupEncryptedOutputStream(output, it) }
    val result = NexoBackupRepository.export(
        context = context,
        output = encrypted ?: output,
        contents = validated.contents,
        includeProviderApiKeys = encrypted != null && NexoBackupContent.MODELS in validated.contents,
        onProgress = progress,
    )
    encrypted?.finish()
    progress(NexoBackupProgress("export_complete", records = result.messageCount.toLong()))
    return result.copy(encrypted = encrypted != null)
}

internal suspend fun NexoBackupOperations.requiresPassword(context: Context, options: NexoBackupOptions): Boolean = withContext(Dispatchers.IO) {
    if (options.format == NexoBackupFormat.FULL) {
        SwitchPhoneBackupScanner.requiresPasswordForSelection(context, options.selectedModules)
    } else {
        NexoBackupContent.MODELS in options.contents && hasProviderApiKeys(context)
    }
}

private suspend fun hasProviderApiKeys(context: Context): Boolean =
    io.github.mangi.nexo.data.db.NexoDatabase.get(context).providerDao().providers().any {
        it.provider.authMode == io.github.mangi.nexo.data.model.ProviderAuthModes.API_KEY &&
            it.provider.apiKeyCiphertext.isNotEmpty()
    }
