package io.github.mangi.nexo.data.repository

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.github.mangi.nexo.fork.projects.SafProjectTree
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object AutoBackupDocuments {
    suspend fun save(
        context: Context,
        settings: AutoBackupSettings,
        password: String?,
        prepare: suspend (OutputStream, String?, (NexoBackupProgress) -> Unit) -> NexoBackupSummary = { output, secret, report ->
            NexoBackupOperations.export(context, output, secret, settings.options, report)
        },
    ) = withContext(Dispatchers.IO) {
        val (tree, parentId) = resolveTarget(context, settings)
        AutoBackupPublisher.save(context, tree, parentId, settings, password, prepare)
    }

    internal fun resolveTarget(context: Context, settings: AutoBackupSettings): Pair<Uri, String> {
        if (settings.tree.isNotBlank()) {
            val tree = Uri.parse(settings.tree)
            return tree to DocumentsContract.getTreeDocumentId(tree)
        }
        val unified = GeneratedFilesArchiveSettingsStore.read(context)
        check(
            unified.enabled && unified.configured && unified.syncBackups &&
                GeneratedFilesArchiveSettingsStore.hasWriteAccess(context, unified),
        ) { "请先选择自动备份目录" }
        val tree = Uri.parse(unified.tree)
        val saf = SafProjectTree(context.applicationContext, tree)
        val existing = saf.children(saf.rootId, requireComplete = true).firstOrNull { it.directory && it.name == "自动备份" }
        val folder = existing ?: saf.create(saf.rootId, "自动备份", directory = true)
        return tree to folder.id
    }
}
