package io.github.zhh_lgtm.nexo.workspace.files

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

interface FileTransferLimits {
    val readBytes: Int
    val writeBytes: Int
}

class LocalFileToolBackend(
    private val limits: FileTransferLimits,
    workspace: File,
    home: File = workspace,
    override val environment: String = "android",
    override val identity: String = "user",
    private val confinedRoot: File? = null,
    private val isCancelled: () -> Boolean = { false },
) : FileToolBackend {
    private val workspace = workspace.canonicalFile
    private val home = home.canonicalFile

    override fun resolve(path: String): String {
        checkActive()
        if (path.indexOf('\u0000') >= 0) throw FileToolException("INVALID_PATH", "路径包含无效字符")
        val candidate = when {
            path.isEmpty() -> workspace
            path == "~" -> home
            path.startsWith("~/") -> File(home, path.substring(2))
            File(path).isAbsolute -> File(path)
            else -> File(workspace, path)
        }.canonicalFile
        if (confinedRoot != null && !candidate.toPath().startsWith(confinedRoot.toPath())) {
            throw FileToolException("ON_DEVICE_WORKSPACE_REQUIRED", "路径不在本次私有工作区")
        }
        return candidate.path
    }

    override fun stat(path: String): FileToolStat = metadata(File(resolve(path)).toPath())

    override fun editTargetIdentity(path: String): String? {
        val target = File(resolve(path)).toPath()
        val file = Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val parent = Files.readAttributes(target.parent, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val fileKey = file.fileKey() ?: return null
        val parentKey = parent.fileKey() ?: return null
        return "$target|$parentKey|$fileKey"
    }

    override fun readBytes(path: String, offset: Long, limit: Int): ByteArray {
        require(offset >= 0 && limit in 1..limits.readBytes)
        val file = File(resolve(path))
        if (metadata(file.toPath()).kind != FileToolKind.FILE) {
            throw FileToolException("NOT_REGULAR_FILE", "目标不是普通文件")
        }
        return RandomAccessFile(file, "r").use { input ->
            input.seek(offset)
            val bytes = ByteArray(minOf(limit.toLong(), (input.length() - offset).coerceAtLeast(0)).toInt())
            var count = 0
            while (count < bytes.size) {
                checkInterrupted()
                val read = input.read(bytes, count, bytes.size - count)
                if (read < 0) break
                count += read
            }
            if (count == bytes.size) bytes else bytes.copyOf(count)
        }
    }

    override fun sha256(file: FileToolStat): String {
        val path = File(resolve(file.path)).toPath()
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(64 * 1024)
            var remaining = file.sizeBytes
            while (remaining > 0) {
                checkActive()
                val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (count <= 0) throw FileToolException("FILE_CHANGED", "计算摘要时文件大小变化")
                digest.update(buffer, 0, count)
                remaining -= count
            }
            if (input.read() != -1) throw FileToolException("FILE_CHANGED", "计算摘要时文件大小变化")
        }
        checkActive()
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    override fun list(path: String, offset: Int, limit: Int, expectedRevision: String?): FileToolDirectoryPage {
        require(offset >= 0 && limit in 1..MAX_DIRECTORY_PAGE)
        if (offset > MAX_DIRECTORY_POSITION) throw FileToolException("DIRECTORY_LIMIT", "目录枚举位置超过当前限制")
        val directory = File(resolve(path)).toPath()
        return try {
            listOnce(directory, offset, limit, expectedRevision)
        } catch (error: FileToolException) {
            if (offset != 0 || expectedRevision != null || error.code != "STALE_CURSOR") throw error
            checkActive()
            listOnce(directory, offset, limit, null)
        }
    }

    private fun listOnce(directory: Path, offset: Int, limit: Int, expectedRevision: String?): FileToolDirectoryPage {
        val before = metadata(directory)
        if (before.kind != FileToolKind.DIRECTORY) throw FileToolException("NOT_DIRECTORY", "目标不是目录")
        if (expectedRevision != null && before.revision != expectedRevision.substringBefore('#')) {
            throw FileToolException("STALE_CURSOR", "目录已变化，请从头重新列出或搜索")
        }
        val entries = ArrayList<FileToolStat>(limit)
        var position = 0
        var hasMore = false
        // 为常见目录附加实际遍历顺序的指纹。超过上限时仍允许按原有流式偏移继续读。
        val members = MessageDigest.getInstance("SHA-256")
        var count = 0
        Files.newDirectoryStream(directory).use { stream ->
            val iterator = stream.iterator()
            while (iterator.hasNext()) {
                checkInterrupted()
                val entry = iterator.next()
                if (++count <= MAX_FINGERPRINT_ENTRIES) {
                    members.update(entry.fileName.toString().toByteArray())
                    members.update(0.toByte())
                }
                if (position < offset) {
                    position++
                    continue
                }
                if (entries.size == limit) {
                    hasMore = true
                    if (count > MAX_FINGERPRINT_ENTRIES) break
                    continue
                }
                entries += metadata(entry)
                position++
            }
        }
        val after = metadata(directory)
        if (before.revision.substringBefore('|') != after.revision.substringBefore('|')) {
            throw FileToolException("DIRECTORY_REPLACED", "目录已被替换，请重新确认目录")
        }
        if (after.revision != before.revision) throw FileToolException("STALE_CURSOR", "枚举期间目录已变化，请重试")
        val revision = before.revision + "#" + members.digest().joinToString("") { "%02x".format(it) }
        if (expectedRevision != null && '#' in expectedRevision && expectedRevision != revision) {
            throw FileToolException("STALE_CURSOR", "目录成员已变化，请从头重新列出或搜索")
        }
        return FileToolDirectoryPage(entries, position, hasMore, revision)
    }

    /**
     * The caller owns the directory handle for the duration of this call. Never canonicalize
     * its path back to a mutable ancestor or allow the file name to select another directory.
     */
    fun writeChild(directory: Path, name: String, bytes: ByteArray, append: Boolean): FileToolWriteResult = synchronized(writeLock) {
        checkActive()
        require(directory.isAbsolute && name.isNotBlank() && name != "." && name != "..")
        val target = directory.resolve(name)
        require(target.parent == directory && target.fileName.toString() == name)
        if (confinedRoot == null || !directory.toFile().canonicalFile.toPath().startsWith(confinedRoot.toPath())) {
            throw FileToolException("ON_DEVICE_WORKSPACE_REQUIRED", "路径不在本次私有工作区")
        }
        val existing = try { metadata(target) } catch (_: NoSuchFileException) { null }
        if (existing != null && existing.kind != FileToolKind.FILE) {
            throw FileToolException("NOT_REGULAR_FILE", "目标不是普通文件")
        }
        if (bytes.size > limits.writeBytes) throw FileToolException("CONTENT_TOO_LARGE", "单次写入内容超过大小限制")
        if (!append) return@synchronized replaceFile(target, bytes, existing, null, null, null)
        val capacity = limits.writeBytes - bytes.size
        if (capacity < 0 || (existing?.sizeBytes ?: 0L) > capacity) {
            throw FileToolException("CONTENT_TOO_LARGE", "追加后文件超过大小限制")
        }
        val previous = if (existing == null) ByteArray(0) else {
            Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS).use { input ->
                input.readNBytes(existing.sizeBytes.toInt()).also {
                    if (it.size.toLong() != existing.sizeBytes || input.read() != -1) {
                        throw FileToolException("FILE_CHANGED", "追加前文件已变化")
                    }
                }
            }
        }
        replaceFile(target, previous + bytes, existing, existing?.revision, null, null)
    }

    override fun write(
        path: String,
        bytes: ByteArray,
        append: Boolean,
        expectedRevision: String?,
        expectedSha256: String?,
    ): FileToolWriteResult = synchronized(writeLock) {
        checkActive()
        if (bytes.size > limits.writeBytes) throw FileToolException("CONTENT_TOO_LARGE", "单次写入内容超过大小限制")
        val target = File(resolve(path)).toPath()
        val existing = try { metadata(target) } catch (_: NoSuchFileException) { null }
        if (existing != null && existing.kind != FileToolKind.FILE) {
            throw FileToolException("NOT_REGULAR_FILE", "目标不是普通文件")
        }
        verifyExpected(target, existing, expectedRevision, expectedSha256)
        Files.createDirectories(target.parent)
        // 创建父目录后再次解析，防止已有符号链接把写入引向允许根之外。
        if (File(resolve(path)).toPath() != target) throw FileToolException("FILE_CHANGED", "写入目标已变化")
        if (append) {
            checkActive()
            FileOutputStream(target.toFile(), true).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            return@synchronized FileToolWriteResult(metadata(target), atomic = false)
        }
        replaceFile(target, bytes, existing, expectedRevision, expectedSha256, path)
    }

    private fun replaceFile(
        target: Path,
        bytes: ByteArray,
        existing: FileToolStat?,
        expectedRevision: String?,
        expectedSha256: String?,
        originalPath: String?,
    ): FileToolWriteResult {
        val temporary = Files.createTempFile(target.parent, ".nexo-write-", ".tmp")
        try {
            java.nio.channels.FileChannel.open(
                temporary, java.nio.file.StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS,
            ).use { output ->
                val buffer = java.nio.ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    checkActive()
                    output.write(buffer)
                }
                output.force(true)
            }
            if (existing != null) {
                try {
                    val permissions = try {
                        Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS)
                    } catch (_: UnsupportedOperationException) {
                        null
                    }
                    // 共享存储可能合成固定权限；相同权限无需再发起无意义的 chmod。
                    if (permissions != null && Files.getPosixFilePermissions(temporary) != permissions) {
                        Files.getFileAttributeView(
                            temporary, java.nio.file.attribute.PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS,
                        ).setPermissions(permissions)
                        if (Files.getPosixFilePermissions(temporary) != permissions) {
                            throw FileToolException("FILE_PERMISSION_PRESERVE_FAILED", "文件系统未应用原文件权限，本次未写入")
                        }
                    }
                } catch (_: UnsupportedOperationException) {
                    throw FileToolException("FILE_PERMISSION_PRESERVE_FAILED", "文件系统不支持保留原文件权限，本次未写入")
                } catch (_: IOException) {
                    throw FileToolException("FILE_PERMISSION_PRESERVE_FAILED", "无法保留原文件权限，本次未写入")
                } catch (_: SecurityException) {
                    throw FileToolException("FILE_PERMISSION_PRESERVE_FAILED", "保留原文件权限未获授权，本次未写入")
                }
            }
            if ((originalPath != null && File(resolve(originalPath)).toPath() != target) ||
                !Files.isRegularFile(temporary, LinkOption.NOFOLLOW_LINKS)
            ) {
                throw FileToolException("FILE_CHANGED", "写入目标已变化")
            }
            val current = try { metadata(target) } catch (_: NoSuchFileException) { null }
            if (originalPath == null && current?.revision != existing?.revision) {
                throw FileToolException("FILE_CHANGED", "写入目标已变化")
            }
            verifyExpected(target, current, expectedRevision, expectedSha256)
            checkActive()
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                throw FileToolException("ATOMIC_WRITE_UNSUPPORTED", "此文件系统不支持原子替换，本次未写入")
            }
            return FileToolWriteResult(metadata(target), atomic = true)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    override fun createDirectory(path: String): FileToolStat {
        checkActive()
        val target = File(resolve(path)).toPath()
        try {
            Files.createDirectory(target)
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            throw FileToolException("DESTINATION_EXISTS", "目标已存在")
        }
        return metadata(target)
    }

    override fun copy(source: String, destination: String): FileToolStat = synchronized(writeLock) {
        checkActive()
        val from = File(resolve(source)).toPath()
        val to = File(resolve(destination)).toPath()
        if (from == to) throw FileToolException("INVALID_DESTINATION", "源和目标不能相同")
        val sourceStat = metadata(from)
        if (sourceStat.kind == FileToolKind.SYMLINK) {
            throw FileToolException("SYMLINK_UNSUPPORTED", "为避免越过工作区边界，不复制符号链接")
        }
        if (sourceStat.kind == FileToolKind.DIRECTORY && to.startsWith(from)) {
            throw FileToolException("INVALID_DESTINATION", "不能把文件夹复制到自身内部")
        }
        if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) {
            throw FileToolException("DESTINATION_EXISTS", "目标位置已有同名文件或文件夹")
        }
        val staging = Files.createTempDirectory(to.parent, ".nexo-copy-")
        val stagedTarget = staging.resolve("content")
        try {
            var entries = 0L
            var bytes = 0L
            Files.walkFileTree(from, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkActive()
                    entries++
                    if (entries > MAX_COPY_ENTRIES) throw FileToolException("COPY_LIMIT", "复制的文件数量超过限制")
                    val target = stagedTarget.resolve(from.relativize(dir))
                    Files.createDirectory(target)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkActive()
                    entries++
                    bytes += attrs.size()
                    if (entries > MAX_COPY_ENTRIES || bytes > MAX_COPY_BYTES) {
                        throw FileToolException("COPY_LIMIT", "复制的文件数量或总大小超过限制")
                    }
                    if (attrs.isSymbolicLink) {
                        throw FileToolException("SYMLINK_UNSUPPORTED", "为避免越过工作区边界，不复制符号链接")
                    }
                    if (!attrs.isRegularFile) throw FileToolException("UNSUPPORTED_FILE_TYPE", "不支持复制特殊文件")
                    Files.copy(file, stagedTarget.resolve(from.relativize(file)), StandardCopyOption.COPY_ATTRIBUTES)
                    return FileVisitResult.CONTINUE
                }
            })
            checkActive()
            try {
                Files.move(stagedTarget, to)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                throw FileToolException("DESTINATION_EXISTS", "目标位置已有同名文件或文件夹")
            }
            metadata(to)
        } finally {
            Files.walkFileTree(staging, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }

    override fun move(source: String, destination: String): FileToolStat = synchronized(writeLock) {
        checkActive()
        val from = File(resolve(source)).toPath()
        val to = File(resolve(destination)).toPath()
        if (from == to) throw FileToolException("INVALID_DESTINATION", "源和目标不能相同")
        metadata(from)
        if (to.startsWith(from)) throw FileToolException("INVALID_DESTINATION", "不能把文件夹移动到自身内部")
        if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) {
            throw FileToolException("DESTINATION_EXISTS", "目标位置已有同名文件或文件夹")
        }
        Files.move(from, to)
        metadata(to)
    }

    override fun delete(path: String, recursive: Boolean) {
        checkActive()
        val target = File(resolve(path)).toPath()
        val stat = metadata(target)
        if (stat.kind != FileToolKind.DIRECTORY || !recursive) {
            Files.delete(target)
            return
        }
        Files.walkFileTree(target, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkActive()
                Files.delete(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                checkActive()
                if (exc != null) throw exc
                Files.delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun verifyExpected(path: Path, current: FileToolStat?, revision: String?, sha256: String?) {
        if (revision != null && current?.revision != revision) throw FileToolException("FILE_CHANGED", "文件已变化，本次未写入", retryableUnwrittenChange = true)
        if (sha256 != null) {
            if (current == null || current.sizeBytes > limits.writeBytes) throw FileToolException("FILE_CHANGED", "文件已变化，本次未写入", retryableUnwrittenChange = true)
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(16_384)
                while (true) {
                    checkInterrupted()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > limits.writeBytes) throw FileToolException("FILE_CHANGED", "文件已变化，本次未写入", retryableUnwrittenChange = true)
                    digest.update(buffer, 0, count)
                }
            }
            if (digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) } != sha256) {
                throw FileToolException("FILE_CHANGED", "文件内容已变化，本次未写入", retryableUnwrittenChange = true)
            }
        }
    }

    private fun metadata(path: Path): FileToolStat {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val kind = when {
            attributes.isSymbolicLink -> FileToolKind.SYMLINK
            attributes.isRegularFile -> FileToolKind.FILE
            attributes.isDirectory -> FileToolKind.DIRECTORY
            else -> FileToolKind.OTHER
        }
        return FileToolStat(
            path = path.toAbsolutePath().toString(),
            name = path.fileName?.toString().orEmpty(),
            kind = kind,
            sizeBytes = attributes.size(),
            revision = if (kind == FileToolKind.DIRECTORY)
                "${attributes.fileKey() ?: attributes.creationTime()}|${attributes.lastModifiedTime()}"
            else "${attributes.lastModifiedTime()}:${attributes.size()}:${attributes.fileKey()}",
        )
    }

    override fun checkActive() {
        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedException("文件操作已取消")
    }

    private fun checkInterrupted() = checkActive()

    private companion object {
        val writeLock = Any()
        const val MAX_DIRECTORY_PAGE = 200
        const val MAX_FINGERPRINT_ENTRIES = 20_000
        const val MAX_DIRECTORY_POSITION = 1_000_000
        const val MAX_COPY_ENTRIES = 20_000L
        const val MAX_COPY_BYTES = 2L * 1024 * 1024 * 1024
    }
}
