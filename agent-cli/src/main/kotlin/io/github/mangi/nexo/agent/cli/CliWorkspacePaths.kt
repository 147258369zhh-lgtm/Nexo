package io.github.mangi.nexo.agent.cli

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

class CliWorkspacePaths(
    private val workspace: () -> File,
    private val guestWorkspace: String,
    private val guestInputs: String,
) {
    val root: File get() = workspace().canonicalFile

    fun resolveExistingWorkspaceFile(rawPath: String): File? {
        val root = this.root
        val candidate = mapToHostFile(root, rawPath) ?: return null
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        if (!canonical.toPath().startsWith(root.toPath())) return null
        if (!canonical.isFile || Files.isSymbolicLink(canonical.toPath())) return null
        return canonical
    }

    fun resolveWritableWorkspaceTarget(rawPath: String): File? {
        val root = this.root
        val candidate = mapToHostFile(root, rawPath) ?: return null
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        if (canonical == root || !canonical.toPath().startsWith(root.toPath())) return null
        return canonical
    }

    fun toGuestPath(hostFile: File): String? {
        val root = this.root.toPath()
        val target = runCatching { hostFile.canonicalFile.toPath() }.getOrNull() ?: return null
        if (!target.startsWith(root)) return null
        val rel = root.relativize(target).toString().replace(File.separatorChar, '/')
        return if (rel.isEmpty()) guestWorkspace else "$guestWorkspace/$rel"
    }

    private fun mapToHostFile(root: File, rawPath: String): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || '\u0000' in trimmed) return null
        val wsPrefix = guestWorkspace.trimEnd('/')
        val inputsPrefix = guestInputs.trimEnd('/')
        return when {
            trimmed == wsPrefix -> root
            trimmed.startsWith("$wsPrefix/") -> File(root, trimmed.removePrefix("$wsPrefix/"))
            trimmed == inputsPrefix -> root
            trimmed.startsWith("$inputsPrefix/") -> File(root, trimmed.removePrefix("$inputsPrefix/"))
            File(trimmed).isAbsolute -> File(trimmed)
            else -> File(root, trimmed)
        }
    }
}

private val speechPublicationLock = Any()

fun writeCliSpeechOutput(target: File, wavBytes: ByteArray) {
    val destination = target.toPath()
    val tmp = Files.createTempFile(requireNotNull(destination.parent), ".tts-", ".tmp")
    try {
        Files.write(tmp, wavBytes, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.WRITE)
        synchronized(speechPublicationLock) {
            Files.move(tmp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(tmp)
    }
}
