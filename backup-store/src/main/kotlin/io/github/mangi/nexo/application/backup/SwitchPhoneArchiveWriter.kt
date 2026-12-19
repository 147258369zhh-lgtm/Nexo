package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import io.github.mangi.nexo.data.repository.NexoBackupMigration
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class SwitchPhoneArchiveWriter(private val layout: SwitchPhoneLayout) {
    suspend fun writeModuleResources(
        zip: ZipOutputStream,
        filesDir: File,
        module: BackupModuleId,
        includeNotepad: Boolean,
        encrypted: Boolean,
        entries: MutableList<SwitchPhoneEntryManifest>,
        currentTotalBytes: () -> Long,
        onBytes: (Int) -> Unit,
        onFile: () -> Unit,
    ): Int {
        val caller = currentCoroutineContext()
        val basePath = filesDir.toPath().toAbsolutePath().normalize()
        val workspaceRel = layout.workspaceRelativePath(filesDir)
        val roots = layout.resourceRoots(filesDir, module, includeNotepad)
        val prefix = layout.archive.resourceEntryPrefix(module)
        var exportedFiles = 0

        for (rootRel in roots) {
            val target = File(filesDir, rootRel)
            val targetPath = target.toPath()
            caller.ensureActive()
            NexoBackupFileTree.requireSafeParents(filesDir, targetPath)
            if (Files.notExists(targetPath, NOFOLLOW_LINKS)) continue
            val rootAttrs = Files.readAttributes(targetPath, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (rootAttrs.isSymbolicLink) continue

            suspend fun emitRegularFile(filePath: Path, attrs: BasicFileAttributes) {
                currentCoroutineContext().ensureActive()
                if (entries.size >= SwitchPhoneBackupVerifier.MAX_ENTRIES - 4) {
                    throw NexoBackupException("备份条目超过上限，请清理后重试")
                }
                val relToFiles = basePath.relativize(filePath).toString().replace(File.separatorChar, '/')
                if (layout.isExcludedResourceRelativePath(module, relToFiles)) return
                val logicalRel = if (module == BackupModuleId.WORKSPACE_FILES &&
                    (relToFiles == workspaceRel || relToFiles.startsWith("$workspaceRel/"))
                ) {
                    "workspace" + relToFiles.removePrefix(workspaceRel)
                } else {
                    relToFiles
                }
                val archivePath = layout.archive.normalizeArchiveEntry(prefix + logicalRel)
                if (layout.archive.isForbiddenArchivePath(archivePath)) return
                NexoBackupFileTree.requireSafeParents(filesDir, filePath)
                if (attrs.size() > SwitchPhoneBackupVerifier.MAX_ARCHIVE_BYTES - currentTotalBytes()) {
                    throw NexoBackupException("备份内容超过 8 GiB 限制，请清理后重试")
                }
                entries += writeFileEntry(
                    zip = zip,
                    archivePath = archivePath,
                    module = module,
                    file = filePath.toFile(),
                    encrypted = encrypted,
                    maxBytes = attrs.size(),
                    onBytes = onBytes,
                )
                exportedFiles++
                onFile()
            }

            if (rootAttrs.isRegularFile) {
                emitRegularFile(targetPath, rootAttrs)
            } else if (rootAttrs.isDirectory) {
                val collected = mutableListOf<Pair<Path, BasicFileAttributes>>()
                Files.walkFileTree(targetPath, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        caller.ensureActive()
                        if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                        val rel = basePath.relativize(dir).toString().replace(File.separatorChar, '/')
                        if (rel.isNotEmpty() && layout.isExcludedResourceRelativePath(module, rel)) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        caller.ensureActive()
                        if (!attrs.isRegularFile || attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                        val rel = basePath.relativize(file).toString().replace(File.separatorChar, '/')
                        if (layout.isExcludedResourceRelativePath(module, rel)) return FileVisitResult.CONTINUE
                        if (entries.size + collected.size >= SwitchPhoneBackupVerifier.MAX_ENTRIES - 4) {
                            throw NexoBackupException("备份条目超过上限，请清理后重试")
                        }
                        collected += file to attrs
                        return FileVisitResult.CONTINUE
                    }
                })
                collected.sortedBy { it.first.toString() }.forEach { (filePath, attrs) ->
                    emitRegularFile(filePath, attrs)
                }
            }
        }
        return exportedFiles
    }

    fun writeBytesEntry(
        zip: ZipOutputStream,
        path: String,
        module: BackupModuleId,
        bytes: ByteArray,
        encrypted: Boolean,
        moduleIdOverride: String? = null,
    ): SwitchPhoneEntryManifest {
        val normalized = layout.archive.normalizeArchiveEntry(path)
        if (layout.archive.isForbiddenArchivePath(normalized)) {
            throw NexoBackupException("禁止归档的条目路径：$normalized")
        }
        zip.putNextEntry(ZipEntry(normalized))
        zip.write(bytes)
        zip.closeEntry()
        return SwitchPhoneEntryManifest(
            path = normalized,
            moduleId = moduleIdOverride ?: module.wireId,
            size = bytes.size.toLong(),
            sha256 = layout.archive.sha256Hex(bytes),
            category = NexoBackupMigration.categoryForModule(module, normalized == SWITCH_SECRETS_ENTRY, encrypted).name,
        )
    }

    private suspend fun writeFileEntry(
        zip: ZipOutputStream,
        archivePath: String,
        module: BackupModuleId,
        file: File,
        encrypted: Boolean,
        maxBytes: Long,
        onBytes: (Int) -> Unit,
    ): SwitchPhoneEntryManifest {
        zip.putNextEntry(ZipEntry(archivePath).apply { time = file.lastModified() })
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).buffered().use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (count > maxBytes - size) {
                    throw NexoBackupException("备份期间文件大小发生变化，请稍后重试")
                }
                zip.write(buffer, 0, count)
                digest.update(buffer, 0, count)
                size += count
                onBytes(count)
            }
        }
        currentCoroutineContext().ensureActive()
        if (size != maxBytes) throw NexoBackupException("备份期间文件大小发生变化，请稍后重试")
        zip.closeEntry()
        return SwitchPhoneEntryManifest(
            path = archivePath,
            moduleId = module.wireId,
            size = size,
            sha256 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) },
            category = NexoBackupMigration.categoryForModule(module, archivePath == SWITCH_SECRETS_ENTRY, encrypted).name,
            mode = NexoBackupFileTree.mode(file.toPath()),
        )
    }
}
