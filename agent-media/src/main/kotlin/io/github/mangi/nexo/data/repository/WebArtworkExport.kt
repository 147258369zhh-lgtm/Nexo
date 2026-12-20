package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import android.content.Context
import android.net.Uri
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

object WebArtworkExport {
    suspend fun save(context: Context, bundleId: String, sourceId: String?, destination: Uri,
        writeZip: suspend (OutputStream) -> Unit): ArtifactRecord = withContext(Dispatchers.IO) {
        require(bundleId.matches(Regex("[a-f0-9]{64}")) && destination.scheme == "content")
        val ledger = NexoArtifactLedger(context)
        val parent = sourceId?.let(ledger::find)
        val workspace = WorkspaceLayout.workspace(context.filesDir).canonicalFile
        val directory = File(workspace, "web-exports")
        check(directory == directory.canonicalFile && (directory.isDirectory || directory.mkdirs() || directory.isDirectory))
        val id = UUID.randomUUID().toString()
        val label = "Nexo-作品-${bundleId.take(10)}.zip"
        val file = File(directory, "$id.zip")
        io.github.mangi.nexo.core.StoragePressure.beforeWrite(directory)
        val staging = File.createTempFile(".artwork-", ".partial", directory)
        var moved = false
        try {
            staging.outputStream().use { writeZip(it) }
            currentCoroutineContext().ensureActive()
            val sink = context.contentResolver.openOutputStream(destination, "wt") ?: throw IOException("ARTWORK_EXPORT_UNAVAILABLE")
            sink.use { output -> staging.inputStream().use { input -> input.copyTo(output, 64 * 1024) } }
            Files.move(staging.toPath(), file.toPath())
            moved = true
            val now = System.currentTimeMillis()
            ledger.register(ArtifactRecord(id = "artwork-$id", runId = parent?.runId ?: "web-artwork-$bundleId",
                path = file.relativeTo(workspace).invariantSeparatorsPath, label = label, kind = "file",
                status = ArtifactStatus.VERIFIED, createdAt = now, verifiedAt = now, projectId = parent?.projectId,
                subjectType = parent?.subjectType, subjectId = parent?.subjectId, location = "workspace",
                mediaType = "application/zip", sizeBytes = file.length()), exported = true)
        } catch (failure: Exception) {
            if (moved) file.delete()
            throw failure
        } finally { staging.delete() }
    }
}
