package io.github.mangi.nexo.fork.tasks

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import org.json.JSONObject

internal suspend fun AutomationTriggerEngine.pollFiles(context: Context, trigger: AutomationTriggerEntity, type: AutomationTrigger, state: AutomationState) {
    val db = storage(context)
    val tree = Uri.parse(trigger.source)
    val current = JSONObject()
    val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_SIZE)
    val pending = ArrayDeque<String>().apply { add(DocumentsContract.getTreeDocumentId(tree)) }
    val visited = hashSetOf<String>()
    var count = 0
    while (pending.isNotEmpty()) {
        val documentId = pending.removeFirst()
        if (!visited.add(documentId)) continue
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
        context.contentResolver.query(children, columns, Bundle.EMPTY, null).use { cursor ->
            requireNotNull(cursor) { "目录不可读" }
            while (cursor.moveToNext()) {
                require(++count <= 2000) { "目录超过 2000 项" }
                val childId = cursor.getString(0) ?: continue
                val name = cursor.getString(1).orEmpty()
                if (cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    pending.add(childId)
                    continue
                }
                if (trigger.extension.isNotBlank() && !name.endsWith(".${trigger.extension}", true)) continue
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, childId)
                current.put(uri.toString(), "${cursor.getLong(3)}:${cursor.getLong(4)}:$name")
            }
        }
    }
    if (trigger.cursor.isEmpty()) { db.saveIfCurrent(trigger, trigger.copy(cursor = current.toString(), detail = "已建立目录基线")); return }
    var snapshot = trigger
    val previous = JSONObject(trigger.cursor)
    // Advance each successfully queued file separately; busy/conditions never discard a pending file.
    for (uri in current.keys().asSequence().toList()) {
        val signature = current.getString(uri)
        if (previous.has(uri) && (type == AutomationTrigger.FILE_CREATED || previous.optString(uri) == signature)) continue
        val next = JSONObject(previous.toString()).put(uri, signature).toString()
        if (!fire(context, snapshot, "$uri:$signature", JSONObject().put("fileUri", uri), state, next)) return
        snapshot = db.triggers.get(trigger.id)?.takeIf { it.sameRule(trigger) && it.cursor == next } ?: return
        previous.put(uri, signature)
    }
    previous.keys().asSequence().toList().filterNot(current::has).forEach(previous::remove)
    val updated = previous.toString()
    if (updated != snapshot.cursor) db.saveIfCurrent(snapshot, snapshot.copy(cursor = updated))
}
