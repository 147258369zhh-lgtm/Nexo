package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.FileTransferLimits
import io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Bind directory lookups to the private files directory before creating any workspace parents. */
class WorkspaceFilePublisher(private val filesDir: File) {
    private val directories = WorkspaceDirectory { throw IOException("Unsafe workspace directory") }

    fun publishShared(name: String, bytes: ByteArray): File {
        val base = filesDir.canonicalFile
        val workspace = TerminalPrivateStorage.workspace(base)
        val shared = File(workspace, "shared")
        val limits = object : FileTransferLimits {
            override val readBytes = bytes.size
            override val writeBytes = bytes.size
        }
        directories.use(base, shared, create = true) { opened ->
            LocalFileToolBackend(limits, workspace, confinedRoot = workspace)
                .writeChild(opened.toPath(), name, bytes, append = false)
            if (!Files.isSameFile(opened.toPath(), shared.toPath())) throw IOException("Workspace changed")
        }
        val output = File(shared, name)
        if (!Files.isRegularFile(output.toPath(), LinkOption.NOFOLLOW_LINKS) || output.canonicalFile != output) {
            throw IOException("Workspace target changed")
        }
        return output
    }
}
