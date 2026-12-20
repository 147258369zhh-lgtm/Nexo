package io.github.mangi.nexo.agent.skill

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption
import java.nio.channels.Channels
import java.security.MessageDigest

private const val RUNTIME_NAMESPACE = ".nexo-skills"

/** Copies inert, versioned Skill files into the existing run workspace; never executes them. */
class SkillRuntimePreparer(
    skillsRoot: File,
    private val maxFileBytes: Long = 128L * 1024 * 1024,
    private val maxTotalBytes: Long = 128L * 1024 * 1024,
    private val maxFiles: Int = 512,
) {
    private val root = skillsRoot.canonicalFile

    data class Prepared(
        val androidPath: String,
        val linuxPath: String,
        val contentSha256: String,
        val version: String?,
        val files: Int,
        val bytes: Long,
    )

    fun prepare(entry: SkillIndexEntry, workspace: File, linuxWorkspace: String): Prepared =
        SkillMutationLock.withLock(root) {
            require(entry.installed && entry.enabled) { "Skill 尚未安装或已停用" }
            require(Regex("[a-z0-9]+(?:-[a-z0-9]+)*").matches(entry.id)) { "Skill id 无效" }
            val source = File(entry.rootPath)
            require(!Files.isSymbolicLink(source.toPath()) && source.canonicalFile.parentFile == root) { "Skill 根目录不安全" }
            val listed = listFiles(source)
            require(File(source, "SKILL.md").length() <= minOf(maxFileBytes, 512L * 1024)) { "Skill 清单超过大小限制" }
            val parsed = SkillParser.parseSkillFile(File(source, "SKILL.md")) ?: throw IOException("Skill 清单不可读")
            require(parsed.frontmatter["name"] == entry.id) { "Skill 版本或身份已变化，请重新读取" }
            val currentDeclaration = SkillDeclarationParser.parse(parsed.frontmatter,
                parsed.frontmatter["metadata"]?.let(SkillParser::parseIndentedBlock).orEmpty())
            require(currentDeclaration.compatibilityProblems.isEmpty()) { currentDeclaration.compatibilityProblems.joinToString("；") }
            var expectedTotal = 0L
            listed.forEach { relative ->
                val size = File(source, relative).length()
                require(size <= maxFileBytes && size <= maxTotalBytes - expectedTotal) { "Skill 资源超过大小限制" }
                expectedTotal += size
            }
            require(!Files.isSymbolicLink(workspace.toPath())) { "运行工作区不允许符号链接" }
            if (!workspace.exists()) require(workspace.mkdirs()) { "运行工作区不可用" }
            val canonicalWorkspace = workspace.canonicalFile
            val namespace = childDirectory(canonicalWorkspace, RUNTIME_NAMESPACE)
            val owner = childDirectory(namespace, entry.id)
            val staging = Files.createTempDirectory(owner.toPath(), ".prepare-").toFile()
            val manifest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            val digest: String
            val target: File
            try {
                listed.forEach { relative ->
                    val file = File(source, relative)
                    val size = file.length()
                    require(size <= maxFileBytes && size <= maxTotalBytes - total) { "Skill 资源超过大小限制" }
                    manifest.update(relative.toByteArray(Charsets.UTF_8))
                    manifest.update(0.toByte())
                    manifest.update(size.toString().toByteArray(Charsets.UTF_8))
                    manifest.update(0.toByte())
                    val parts = relative.split('/')
                    val parent = parts.dropLast(1).fold(staging) { directory, part -> childDirectory(directory, part) }
                    val destination = File(parent, parts.last())
                    openRegularFile(file, source).use { input ->
                        Files.newOutputStream(destination.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                            val buffer = ByteArray(8192)
                            var copied = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                copied += count
                                require(copied <= size && copied <= maxFileBytes && copied <= maxTotalBytes - total) { "Skill 资源读取超过大小限制" }
                                manifest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                            require(copied == size) { "Skill 资源读取时发生变化" }
                            total += copied
                        }
                    }
                }
                digest = manifest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                target = File(owner, digest)
                if (Files.exists(target.toPath(), NOFOLLOW_LINKS)) {
                    require(!Files.isSymbolicLink(target.toPath()) && target.isDirectory) { "Skill 运行资源目录不安全" }
                    require(listFiles(target) == listed) { "Skill 运行资源已变化，未覆盖" }
                    listed.forEach { relative ->
                        val existing = File(target, relative)
                        val prepared = File(staging, relative)
                        require(existing.length() == prepared.length()) { "Skill 运行资源已变化，未覆盖" }
                        verifyCopy(existing, target, prepared, staging)
                    }
                } else {
                    require(staging.canonicalFile.parentFile == owner && target.canonicalFile.parentFile == owner) { "Skill 运行资源目标越界" }
                    Files.move(staging.toPath(), target.toPath())
                }
            } finally {
                if (staging.exists() && staging.canonicalFile.parentFile == owner && !Files.isSymbolicLink(staging.toPath())) {
                    staging.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }
                        .toList().sortedByDescending { it.toPath().nameCount }.forEach { it.delete() }
                }
            }
            Prepared(
                androidPath = target.absolutePath,
                linuxPath = linuxWorkspace.trimEnd('/') + "/$RUNTIME_NAMESPACE/${entry.id}/$digest",
                contentSha256 = digest,
                version = currentDeclaration.version ?: entry.provenance?.version,
                files = listed.size,
                bytes = total,
            )
        }

    private fun listFiles(directory: File): List<String> {
        require(directory.isDirectory && !Files.isSymbolicLink(directory.toPath())) { "Skill 资源目录无效" }
        val result = mutableListOf<String>()
        var entries = 0
        val pending = ArrayDeque<File>().apply { add(directory) }
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            val children = parent.listFiles() ?: throw IOException("Skill 资源目录不可读")
            children.forEach { file ->
                require(++entries <= maxFiles * 2) { "Skill 目录条目过多" }
                require(!Files.isSymbolicLink(file.toPath())) { "Skill 资源不允许符号链接" }
                val relative = file.relativeTo(directory).invariantSeparatorsPath
                val parts = relative.split('/')
                require(parts.size <= 16 && parts.all {
                    it.isNotBlank() && it !in setOf(".", "..") && it.none { character -> character.isISOControl() || character in "\\:" }
                }) { "Skill 资源路径不安全" }
                require(file.canonicalFile.toPath().startsWith(directory.canonicalFile.toPath())) { "Skill 资源越界" }
                when {
                    Files.isDirectory(file.toPath(), NOFOLLOW_LINKS) -> pending.add(file)
                    Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) -> { result += relative; require(result.size <= maxFiles) { "Skill 文件数超过 $maxFiles" } }
                    else -> throw IOException("Skill 资源不是普通文件")
                }
            }
        }
        return result.sorted()
    }

    private fun childDirectory(parent: File, name: String): File {
        val child = File(parent, name)
        if (!Files.exists(child.toPath(), NOFOLLOW_LINKS)) Files.createDirectory(child.toPath())
        require(Files.isDirectory(child.toPath(), NOFOLLOW_LINKS) && !Files.isSymbolicLink(child.toPath()) && child.canonicalFile.parentFile == parent) { "Skill 运行资源目录不安全" }
        return child.canonicalFile
    }

    private fun verifyCopy(existing: File, target: File, prepared: File, staging: File) {
        java.io.DataInputStream(openRegularFile(existing, target)).use { input ->
            java.io.DataInputStream(openRegularFile(prepared, staging)).use { expected ->
                val left = ByteArray(8192)
                val right = ByteArray(left.size)
                var remaining = prepared.length()
                while (remaining > 0) {
                    val count = minOf(left.size.toLong(), remaining).toInt()
                    input.readFully(left, 0, count)
                    expected.readFully(right, 0, count)
                    // The unused tail is identical from the previous full block or initial zeros.
                    require(left.contentEquals(right)) { "Skill 运行资源已变化，未覆盖" }
                    remaining -= count
                }
                require(input.read() == -1 && expected.read() == -1) { "Skill 运行资源已变化，未覆盖" }
            }
        }
    }

    private fun openRegularFile(file: File, directory: File): java.io.InputStream {
        require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) &&
            file.canonicalFile.toPath().startsWith(directory.canonicalFile.toPath())) { "Skill 资源路径不安全" }
        var parent = file.parentFile
        while (parent != directory) {
            require(parent != null && !Files.isSymbolicLink(parent.toPath())) { "Skill 资源路径不安全" }
            parent = parent.parentFile
        }
        return Channels.newInputStream(Files.newByteChannel(file.toPath(), setOf(StandardOpenOption.READ, NOFOLLOW_LINKS)))
    }
}
