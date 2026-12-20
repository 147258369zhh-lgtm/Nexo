package io.github.mangi.nexo.fork.projects

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import io.github.zhh_lgtm.nexo.run.RunExecutionScope

/** Only project publication can rename or remove originals and roll back after cancellation. */
class SafProjectTree(
    context: Context,
    uri: Uri,
    hasGrant: (Uri, Boolean) -> Boolean = SafDocumentTree.persistedGrant(context),
) : SafDocumentTree(
    context, uri,
    checkCancelled = { RunExecutionScope.current()?.throwIfCancelled() },
    bindCancellation = { RunExecutionScope.current()?.registerCancel(it) },
    hasGrant = hasGrant,
) {
    fun rename(id: String, name: String): ProjectDocument {
        ensureAccess(true)
        return renameGranted(id, name)
    }

    internal fun restoreBackup(id: String, name: String): ProjectDocument {
        requireGrant(write = true)
        return renameGranted(id, name)
    }

    private fun renameGranted(id: String, name: String): ProjectDocument {
        SafDocumentTree.validateName(name)
        val result = requireNotNull(DocumentsContract.renameDocument(context.contentResolver, documentUri(id), name)) { "文档服务不能重命名文件" }
        return committedDocument(result).also { require(it.name == name) { "文档服务改变了发布名称" } }
    }

    fun delete(id: String) {
        RunExecutionScope.current()?.throwIfCancelled()
        cleanupTemporary(id)
    }

    internal fun cleanupTemporary(id: String) {
        requireGrant(write = true)
        check(id != rootId && DocumentsContract.deleteDocument(context.contentResolver, documentUri(id))) { "临时文件清理失败" }
    }
}
