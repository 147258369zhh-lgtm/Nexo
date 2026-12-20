package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Preserve the legacy 24-character artifact key. Never follow a redirected run directory. */
class RunArtifactDirectory(workspace: File, runId: String) {
    private val workspaceRoot = workspace.canonicalFile
    private val artifacts = File(workspaceRoot, "artifacts")
    private val run = File(artifacts, WorkspaceLayout.outputRelative(runId).substringAfter('/').take(24))

    fun contains(file: File): Boolean {
        val path = file.canonicalFile.toPath()
        return path.startsWith(run.toPath()) && path != run.toPath() &&
            run.canonicalFile == run && !Files.isSymbolicLink(artifacts.toPath()) &&
            !Files.isSymbolicLink(run.toPath())
    }

    fun prepare(name: String): File {
        require(name == "cloud" || name == "downloads")
        return prepareChecked(workspaceRoot, artifacts, run, File(run, name))
    }

    companion object {
        /** Transport and rootfs receipts use the original run id, unlike cloud/download keys. */
        internal fun prepareCapture(workspace: File, runId: String, mirror: Boolean = false): File {
            val root = workspace.canonicalFile
            val artifacts = File(root, "artifacts")
            val owner = File(artifacts, io.github.zhh_lgtm.nexo.kernel.api.RunId(runId).value)
            return if (mirror) prepareChecked(root, artifacts, owner, File(owner, "captured"))
                else prepareChecked(root, artifacts, owner)
        }

        private fun prepareChecked(vararg directories: File): File {
            for (entry in directories) {
                check(entry.canonicalFile == entry && !Files.isSymbolicLink(entry.toPath())) { "ARTIFACT_DIRECTORY_INVALID" }
                if (!entry.exists()) entry.mkdirs()
                check(Files.isDirectory(entry.toPath(), NOFOLLOW_LINKS) && entry.canonicalFile == entry) {
                    "ARTIFACT_DIRECTORY_INVALID"
                }
            }
            return directories.last()
        }
    }
}
