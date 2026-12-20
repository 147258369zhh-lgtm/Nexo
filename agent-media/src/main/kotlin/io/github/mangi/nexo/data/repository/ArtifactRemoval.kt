package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** Called under the ledger's process + file lock. Never unlink caller-owned inputs or SAF documents. */
internal class ArtifactRemoval(private val filesDir: File) {
    private val root = WorkspaceLayout.workspace(filesDir.canonicalFile).also {
        check(it.canonicalFile == it) { "ARTIFACT_UNSAFE_DELETE" }
    }

    fun apply(
        rows: List<WorkspaceArtifact>,
        removed: List<WorkspaceArtifact>,
        commit: (List<WorkspaceArtifact>) -> Unit,
        explicit: Boolean,
    ) {
        if (removed.isEmpty()) return
        val ids = removed.mapTo(hashSetOf()) { it.id }
        val kept = rows.filterNot { it.id in ids }
        val protected = kept.flatMapTo(hashSetOf()) { item ->
            listOfNotNull(file(item), item.sourcePath?.let { File(root, it) })
        }
        val targets = linkedSetOf<File>()
        for (item in removed) {
            if (item.kind in setOf("input", "directory") ||
                item.runId in setOf("subject-import", "manual-import", "subject-directory")) continue
            val target = file(item) ?: continue
            if (item.location == "workspace" && (explicit || owned(item, item.path))) {
                checked(root, target)?.let { targets.add(it) }
            } else if (explicit && item.location == "device") {
                val base = when (item.kind) {
                    "local-note" -> File(filesDir, "workspace/notebook-export")
                    "plugin-export" -> File(filesDir, "plugin2/exports")
                    else -> continue
                }
                check(base.canonicalFile == base.absoluteFile) { "ARTIFACT_UNSAFE_DELETE" }
                checked(base, target)?.let { targets.add(it) }
            }
            val path = item.sourcePath ?: continue
            if (!owned(item, path) || item.sourceHash == null) continue
            val original = checked(root, File(root, path)) ?: continue
            if (VerifiedFileDelivery.digest(original.toPath()) == item.sourceHash) targets.add(original)
        }
        stageRemoval(targets - protected, kept, commit)
    }

    private fun owned(row: WorkspaceArtifact, path: String): Boolean {
        val output = WorkspaceLayout.outputRelative(row.runId)
        val key = output.substringAfter('/').take(24)
        return path.startsWith("$output/") || path.startsWith("artifacts/$key/") ||
            path.startsWith("artifacts/delivered/${row.id}/") || path.startsWith("artifacts/${row.runId}/")
    }

    private fun file(row: WorkspaceArtifact): File? = when (row.location) {
        "workspace" -> File(root, row.path)
        "device" -> File(row.path)
        else -> null
    }

    private fun checked(base: File, file: File): File? {
        if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) return null
        return checkNotNull(VerifiedFileDelivery.inRoot(base, file)) { "ARTIFACT_UNSAFE_DELETE" }
    }

    private fun stageRemoval(files: Set<File>, next: List<WorkspaceArtifact>, commit: (List<WorkspaceArtifact>) -> Unit) {
        val moved = mutableListOf<Pair<File, File>>()
        try {
            for (file in files) {
                val temporary = File(file.parentFile, ".nexo-delete-${UUID.randomUUID()}.tmp")
                Files.move(file.toPath(), temporary.toPath())
                moved += file to temporary
            }
            commit(next)
        } catch (failure: Throwable) {
            for ((file, temporary) in moved.asReversed()) {
                try {
                    Files.move(temporary.toPath(), file.toPath())
                } catch (rollback: Exception) {
                    failure.addSuppressed(rollback)
                }
            }
            throw failure
        }
        for ((_, temporary) in moved) Files.deleteIfExists(temporary.toPath())
    }

    /** A backend has already completed the mutation. Move references, not immutable delivery bytes. */
    fun reconcile(rows: List<WorkspaceArtifact>, source: File, destination: File?, commit: (List<WorkspaceArtifact>) -> Unit) {
        fun relative(file: File): String? {
            val path = file.absoluteFile.toPath().normalize()
            if (!path.startsWith(root.toPath()) || path == root.toPath() || path.toFile().canonicalFile != path.toFile()) return null
            return root.toPath().relativize(path).toFile().invariantSeparatorsPath
        }
        val from = relative(source) ?: return
        val to = destination?.let { relative(it) ?: return }
        fun matches(path: String) = path == from || path.startsWith("$from/")
        fun changed(path: String) = to + path.removePrefix(from)
        val deleted = mutableListOf<WorkspaceArtifact>()
        val updated = rows.map { row ->
            if (row.location != "workspace") return@map row
            when {
                matches(row.path) -> if (to != null) {
                    val path = changed(row.path)
                    row.copy(path = path, label = path.substringAfterLast('/'))
                } else row.also { deleted += it }
                row.sourcePath?.let(::matches) == true -> when {
                    to != null -> row.copy(sourcePath = changed(row.sourcePath))
                    row.pinned || row.exported -> row.copy(sourcePath = null)
                    else -> row.also { deleted += it }
                }
                else -> row
            }
        }
        if (deleted.isNotEmpty()) apply(updated, deleted, commit, explicit = true)
        else if (updated != rows) commit(updated)
    }
}
