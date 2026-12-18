package io.github.mangi.nexo.data.repository

import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.data.db.NexoDatabase
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*

/** 图结构诊断导出不包含会话标题、消息正文、工具参数、凭据或附件。 */
internal object ConversationBranchExport {
    suspend fun export(context: Context, destination: Uri, conversationId: String?, allFamilies: Boolean): Int =
        withContext(Dispatchers.IO) {
            withTimeout(60_000L) {
                val db = NexoDatabase.get(context)
                val nodes = ConversationBranchGraph.collect(db, db.conversationDao(), conversationId, allFamilies)
                val temporary = File.createTempFile("nexo-branches-", ".json", context.cacheDir)
                try {
                    temporary.outputStream().buffered().use { ConversationBranchGraph.writeDocument(it, nodes) }
                    ensureActive()
                    val caller = currentCoroutineContext()
                    runInterruptible {
                        val stream = context.contentResolver.openOutputStream(destination, "wt")
                            ?: throw IOException("BRANCH_DOCUMENT_UNAVAILABLE")
                        stream.buffered().use { target -> temporary.inputStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                caller.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                target.write(buffer, 0, count)
                            }
                        } }
                    }
                    ensureActive()
                    nodes.size
                } finally { temporary.delete() }
            }
        }
}
