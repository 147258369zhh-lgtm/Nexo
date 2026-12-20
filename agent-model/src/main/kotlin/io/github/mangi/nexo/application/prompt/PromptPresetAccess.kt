package io.github.mangi.nexo.application.prompt

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import io.github.mangi.nexo.agent.model.AgentFileReference
import io.github.mangi.nexo.agent.model.AgentFileReferenceKind
import io.github.mangi.nexo.agent.prompt.PromptTemplateStore
import io.github.mangi.nexo.agent.prompt.PromptPresetKind
import io.github.mangi.nexo.agent.prompt.PromptPresetReference
import io.github.mangi.nexo.agent.prompt.PromptTemplate
import io.github.mangi.nexo.data.repository.DraftPreset
import io.github.zhh_lgtm.nexo.application.api.WorkflowMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class PreparedPromptPreset(
    val template: PromptTemplate,
    val request: String,
    val files: List<AgentFileReference>,
    val mode: WorkflowMode? = null,
)

class PresetUnavailable(message: String) : Exception(message)

/** SAF grants are acquired only from a picker result. No web request or file write is issued by the editor. */
class PromptPresetAccess(
    private val store: PromptTemplateStore,
    private val documentReader: (Context) -> (Uri, AgentFileReferenceKind) -> AgentFileReference?,
) {
    suspend fun templates(): List<PromptTemplate> = withContext(Dispatchers.IO) {
        store.templates().filter { it.enabled }.sortedByDescending { it.updatedAt }
    }

    internal fun grantFlags(kind: PromptPresetKind): Int =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or
            (if (kind == PromptPresetKind.OUTPUT) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)

    suspend fun pick(context: Context, kind: PromptPresetKind, uri: Uri): PromptPresetReference = withContext(Dispatchers.IO) {
        require(uri.scheme == "content" && kind != PromptPresetKind.WEB)
        val flags = grantFlags(kind)
        context.contentResolver.takePersistableUriPermission(uri, flags)
        val document = if (kind == PromptPresetKind.FILE) uri else {
            DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        }
        val name = context.contentResolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
        PromptPresetReference(kind, name?.takeIf { it.isNotBlank() } ?: kind.title, uri.toString())
    }

    internal fun hasAccess(kind: PromptPresetKind, read: Boolean, write: Boolean): Boolean =
        read && (kind != PromptPresetKind.OUTPUT || write)

    suspend fun prepare(context: Context, draft: DraftPreset, input: String): PreparedPromptPreset = withContext(Dispatchers.IO) {
        val template = store.template(draft.id)?.takeIf { it.enabled && it.updatedAt == draft.updatedAt }
            ?: throw PresetUnavailable("模板已更改或停用，请重新选择")
        val read = documentReader(context)
        val grants = context.contentResolver.persistedUriPermissions
        resolve(template, input) { ref ->
            val uri = Uri.parse(ref.location)
            if (grants.none { it.uri == uri && hasAccess(ref.kind, it.isReadPermission, it.isWritePermission) }) {
                return@resolve null
            }
            val kind = if (ref.kind == PromptPresetKind.FILE) AgentFileReferenceKind.File else AgentFileReferenceKind.Directory
            read(uri, kind)
        }
    }

    internal fun resolve(
        template: PromptTemplate,
        input: String,
        read: (PromptPresetReference) -> AgentFileReference?,
    ): PreparedPromptPreset {
        val preset = template.preset
        val files = mutableListOf<AgentFileReference>()
        var output: String? = null
        preset.references.forEach { ref ->
            if (ref.missing) throw PresetUnavailable("请先在指令注入中重新选择「${ref.label}」")
            if (ref.kind == PromptPresetKind.WEB) {
                if (!PromptPresetReference.validWeb(ref.location)) throw PresetUnavailable("网页地址无效，请重新选择")
            } else {
                val file = read(ref) ?: throw PresetUnavailable("无法访问「${ref.label}」，请检查位置和授权")
                if (ref.kind == PromptPresetKind.OUTPUT) output = file.absolutePath
                files.add(file.copy(sourceUri = null))
            }
        }
        return PreparedPromptPreset(template, preset.request(input, output), files.distinctBy { it.absolutePath })
    }
}
