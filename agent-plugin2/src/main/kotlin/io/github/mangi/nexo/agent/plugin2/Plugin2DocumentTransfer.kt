package io.github.mangi.nexo.agent.plugin2

import android.content.ContentResolver
import android.net.Uri
import android.util.Base64
import java.io.InputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

object Plugin2DocumentTransfer {
    enum class Operation(val capability: String) {
        IMPORT(MiniAppPermissions.FILES_IMPORT),
        EXPORT(MiniAppPermissions.FILES_EXPORT),
    }

    class Grant(
        private val operation: Operation,
        private val revalidate: suspend () -> Unit,
    ) {
        private val used = AtomicBoolean()

        suspend fun ensureCurrent() = revalidate()

        suspend fun importDocument(
            resolver: ContentResolver,
            uri: Uri,
            checkDocument: suspend () -> Unit,
        ): JSONObject {
            consume(Operation.IMPORT, uri)
            checkDocument()
            revalidate()
            val bytes = try {
                resolver.openInputStream(uri)?.use(::readDocument) ?: throw IOException()
            } catch (_: IOException) {
                return JSONObject().put("imported", false).put("error", "无法读取选择的文件")
            } catch (_: SecurityException) {
                return JSONObject().put("imported", false).put("error", "无法读取选择的文件")
            }
            val result = JSONObject()
                .put("imported", true)
                .put("size", bytes.size)
                .put("content", String(bytes, Charsets.UTF_8))
                .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
            checkDocument()
            revalidate()
            return result
        }

        suspend fun exportDocument(
            resolver: ContentResolver,
            uri: Uri,
            content: String,
            isBase64: Boolean,
            checkDocument: suspend () -> Unit,
        ): JSONObject {
            consume(Operation.EXPORT, uri)
            val bytes = if (isBase64) Base64.decode(content, Base64.DEFAULT) else content.toByteArray(Charsets.UTF_8)
            checkDocument()
            revalidate()
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IOException()
            } catch (_: IOException) {
                return JSONObject().put("exported", false).put("error", "无法写入导出目标")
            } catch (_: SecurityException) {
                return JSONObject().put("exported", false).put("error", "无法写入导出目标")
            }
            return JSONObject().put("exported", true).put("bytes", bytes.size)
        }

        private fun consume(expected: Operation, uri: Uri) {
            requireContentUri(uri)
            if (operation != expected || !used.compareAndSet(false, true)) {
                throw Plugin2InvocationDenied("文件选择授权已使用或不匹配", "PLUGIN2_FILE_GRANT_INVALID")
            }
        }
    }

    fun readDocument(input: InputStream): ByteArray =
        input.readNBytes(MAX_IMPORT_BYTES + 1).also {
            if (it.size > MAX_IMPORT_BYTES) {
                throw Plugin2InvocationDenied("导入文件不能超过 4MB", "PLUGIN2_FILE_TOO_LARGE")
            }
        }

    private fun requireContentUri(uri: Uri) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) {
            throw Plugin2InvocationDenied("需要通过系统文件选择器选择文档", "PLUGIN2_FILE_URI_INVALID")
        }
    }

    private const val MAX_IMPORT_BYTES = 4 * 1024 * 1024
}
