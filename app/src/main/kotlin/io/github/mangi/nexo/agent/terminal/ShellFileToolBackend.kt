package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.FileToolWriteResult
import io.github.zhh_lgtm.nexo.workspace.files.FileToolStat
import io.github.zhh_lgtm.nexo.workspace.files.FileToolKind
import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import io.github.zhh_lgtm.nexo.workspace.files.FileToolDirectoryPage
import io.github.zhh_lgtm.nexo.workspace.files.FileToolBackend
import java.io.File
import java.security.MessageDigest

/** 文件操作在所选命名空间内执行，Linux 的链接不能交给 Android 宿主解析。 */
internal class ShellFileToolBackend(
    override val environment: String,
    override val identity: String,
    private val cwd: String,
    private val home: String,
    private val ensureActive: () -> Unit = {},
    private val mountedInput: MountedInput? = null,
    private val execute: (command: String, stdin: ByteArray?, maxOutputBytes: Int) -> OneShotShellResult,
) : FileToolBackend {
    data class MountedInput(val androidPath: String, val mapping: TerminalInputPathMapping.Input, val rootId: String, val fileId: String)

    override fun checkActive() = ensureActive()

    override fun resolve(path: String): String {
        checkActive()
        mountedInput?.let { input ->
            if (path != input.androidPath) fail("LINUX_INPUT_UNMAPPED", "文件不匹配本次运行的 Android 附件")
            return input.mapping.guestPath
        }
        if ('\u0000' in path || path.length > 4096) fail("INVALID_PATH", "文件路径无效或过长")
        val raw = path.ifEmpty { cwd }
        val absolute = when {
            raw == "~" -> home
            raw.startsWith("~/") -> "$home/${raw.removePrefix("~/")}"
            raw.startsWith('/') -> raw
            else -> "$cwd/$raw"
        }
        // 先让目标命名空间解析链接；提前折叠 link/.. 会改变内核实际访问的目录。
        // Frame the actual readlink output. Some su/guest launchers print status text
        // on stdout, which is not part of the path. POSIX paths cannot contain NUL.
        val result = run(
            "printf '\\000'; readlink -f -- ${shellQuote(absolute)}; rc=\$?; printf '\\000'; exit \"\$rc\"",
            maxOutputBytes = 8192, allowFailure = true,
        )
        return if (result.exitCode == 0) {
            val fields = decode(result.output).split('\u0000')
            fields.takeIf { it.size == 3 }?.get(1)?.takeIf { it.endsWith('\n') }
                ?.removeSuffix("\n")?.takeIf { it.startsWith('/') }
                ?: fail("FILE_METADATA_INVALID", "无法验证系统返回的规范路径，文件操作没有执行")
        } else absolute
    }

    override fun stat(path: String): FileToolStat {
        mountedInput?.let { input ->
            requireBoundPath(path, input)
            return statMountedInput(input.mapping, input.rootId, input.fileId)
        }
        val result = run(statScript(shellQuote(path), checkDirectoryAccess = true), maxOutputBytes = MAX_STAT_BYTES)
        return parseStat(path, decode(result.output))
    }

    fun statMountedInput(input: TerminalInputPathMapping.Input, rootId: String, fileId: String): FileToolStat {
        val path = shellQuote(input.guestPath)
        val command = "${mountedInputGuard(input, rootId, fileId)}\n${statScript(path)}"
        return parseStat(input.guestPath, decode(run(command, maxOutputBytes = MAX_STAT_BYTES).output), fileId)
    }

    private fun mountedInputGuard(input: TerminalInputPathMapping.Input, rootId: String, fileId: String): String {
        val root = shellQuote(input.guestRoot)
        val path = shellQuote(input.guestPath)
        return """
            [ "$(readlink -f -- $path)" = $path ] || exit 47
            [ "$(stat -Lc '%d:%i' -- $root)" = ${shellQuote(rootId)} ] || exit 47
            [ "$(stat -Lc '%d:%i' -- $path)" = ${shellQuote(fileId)} ] && [ -f $path ] || exit 47
            [ -r $path ] || exit 43
        """.trimIndent()
    }

    private fun requireBoundPath(path: String, input: MountedInput) {
        if (path != input.mapping.guestPath) fail("LINUX_INPUT_UNMAPPED", "文件不匹配本次运行的 Android 附件")
    }

    private fun statScript(quotedPath: String, checkDirectoryAccess: Boolean = false): String {
        val format = shellQuote("%s\n%d:%i:%s:%Y:%Z:%y:%z")
        return """
            nexo_format=$format
            if [ -L $quotedPath ]; then printf 'symlink\n'
            elif [ -f $quotedPath ]; then printf 'file\n'
            elif [ -d $quotedPath ]; then
              ${if (checkDirectoryAccess) "[ -r $quotedPath ] && [ -x $quotedPath ] || exit 43" else ""}
              printf 'directory\n'
              nexo_format=${shellQuote("%s\n%d:%i:%s:%Y:%Z:%y")}
            elif [ -e $quotedPath ]; then printf 'other\n'
            else exit 41; fi
            LC_ALL=C stat -c "${'$'}nexo_format" -- $quotedPath
        """.trimIndent()
    }

    private fun parseStat(path: String, output: String, expectedFileId: String? = null): FileToolStat {
        val fields = output.split('\n', limit = 3)
        val kind = FileToolKind.entries.firstOrNull { it.wireName == fields.firstOrNull() }
            ?: fail("FILE_METADATA_INVALID", "无法识别系统返回的文件类型")
        val size = fields.getOrNull(1)?.toLongOrNull()
            ?: fail("FILE_METADATA_INVALID", "无法识别系统返回的文件大小")
        val metadata = fields.getOrNull(2)?.trimEnd('\n').orEmpty()
        val versionFields = metadata.split(':', limit = 6)
        if (size < 0 || versionFields.size != 6 ||
            versionFields.take(2).any { !it.matches(Regex("[0-9]+")) } ||
            versionFields[2].toLongOrNull() != size ||
            versionFields[3].toLongOrNull() == null || versionFields[4].toLongOrNull() == null ||
            versionFields[5].isBlank() || '?' in metadata || '%' in metadata || '\n' in metadata
        ) fail("FILE_METADATA_INVALID", "系统返回的文件版本信息无效")
        if (expectedFileId != null && (kind != FileToolKind.FILE || versionFields.take(2).joinToString(":") != expectedFileId)) {
            fail("LINUX_INPUT_UNMAPPED", "附件的文件身份已变化，请重新选择附件")
        }
        // chown/chcon 会改变 ctime，目录翻页仅绑定目录身份、精确 mtime 与成员名。
        // 普通文件仍保留完整的 ctime、大小和时间戳，写入冲突检查不能减弱。
        val revision = if (kind == FileToolKind.DIRECTORY) {
            val id = digest(versionFields.take(2).joinToString(":").toByteArray())
            val modified = versionFields[5]
            "$id.${digest("${versionFields[3]}:$modified".toByteArray())}"
        } else digest(metadata.toByteArray())
        return FileToolStat(path, File(path).name.ifEmpty { "/" }, kind, size, revision)
    }

    override fun readBytes(path: String, offset: Long, limit: Int): ByteArray {
        if (offset < 0 || limit !in 1..MAX_READ_BYTES) fail("INVALID_ARGUMENT", "读取范围超出限制")
        val blockOffset = offset / BLOCK_BYTES
        val prefix = (offset % BLOCK_BYTES).toInt()
        val blocks = (prefix + limit + BLOCK_BYTES - 1) / BLOCK_BYTES
        val quoted = shellQuote(path)
        val range = "bs=$BLOCK_BYTES skip=$blockOffset count=$blocks"
        val command = mountedInput?.let { input ->
            requireBoundPath(path, input)
            val guard = mountedInputGuard(input.mapping, input.rootId, input.fileId)
            // Check the opened file before any content is sent back to the host.
            guard + "\n" + """
                exec 3<$quoted || exit 47
                [ -f /proc/self/fd/3 ] && [ "$(stat -Lc '%d:%i' -- /proc/self/fd/0 <&3)" = ${shellQuote(input.fileId)} ] || exit 47
                dd $range <&3
            """.trimIndent()
        } ?: "[ -f $quoted ] || exit 42; [ -r $quoted ] || exit 43; dd if=$quoted $range"
        val result = run(command, maxOutputBytes = blocks * BLOCK_BYTES)
        val from = prefix.coerceAtMost(result.output.size)
        return result.output.copyOfRange(from, (from + limit).coerceAtMost(result.output.size))
    }

    override fun sha256(file: FileToolStat): String {
        val quoted = shellQuote(file.path)
        val result = run("[ -f $quoted ] || exit 42; [ -r $quoted ] || exit 43; printf '\\000'; sha256sum < $quoted; rc=\$?; printf '\\000'; exit \"\$rc\"",
            maxOutputBytes = 1024)
        return Regex("[a-f0-9]{64}  -").matchEntire(result.output.toString(Charsets.UTF_8).split('\u0000').getOrNull(1)?.trim().orEmpty())
            ?.value?.take(64) ?: fail("FILE_DIGEST_INVALID", "系统没有返回完整的 SHA-256")
    }

    override fun list(path: String, offset: Int, limit: Int, expectedRevision: String?): FileToolDirectoryPage {
        if (offset < 0 || limit !in 1..200) fail("INVALID_ARGUMENT", "目录分页范围无效")
        return try {
            listOnce(path, offset, limit, expectedRevision)
        } catch (failure: FileToolException) {
            if (offset != 0 || expectedRevision != null || failure.code != "STALE_CURSOR") throw failure
            checkActive()
            listOnce(path, offset, limit, null)
        }
    }

    private fun listOnce(path: String, offset: Int, limit: Int, expectedRevision: String?): FileToolDirectoryPage {
        val before = stat(path)
        if (before.kind != FileToolKind.DIRECTORY) fail("NOT_DIRECTORY", "目标不是目录")
        if (expectedRevision != null && expectedRevision.substringBefore('#') != before.revision) {
            fail("STALE_CURSOR", "目录已变化，请从第一页重新读取")
        }
        val quoted = shellQuote(path)
        val result = run(
            "[ -r $quoted ] && [ -x $quoted ] || exit 43; " +
                "find $quoted -mindepth 1 -maxdepth 1 -print0",
            maxOutputBytes = MAX_DIRECTORY_BYTES,
        )
        if (result.output.isNotEmpty() && result.output.last() != 0.toByte()) {
            fail("DIRECTORY_TOO_LARGE", "目录枚举超过预算，请缩小目录范围")
        }
        val names = decode(result.output).split('\u0000').filter(String::isNotEmpty)
        if (names.size > MAX_DIRECTORY_ENTRIES) fail("DIRECTORY_TOO_LARGE", "目录条目过多，请缩小范围")
        val sorted = names.sorted()
        val revision = before.revision + "#" + digest(sorted.joinToString("\u0000").toByteArray())
        if (expectedRevision != null && '#' in expectedRevision && revision != expectedRevision) {
            fail("STALE_CURSOR", "目录成员已变化，请从第一页重新读取")
        }
        val selected = statPage(sorted.drop(offset).take(limit))
        val after = stat(path)
        if (after.revision.substringBefore('.') != before.revision.substringBefore('.')) {
            fail("DIRECTORY_REPLACED", "目录已被替换，请重新确认目录")
        }
        if (after.revision != before.revision) fail("STALE_CURSOR", "目录读取期间已变化，请重新读取")
        val next = (offset.toLong() + selected.size).coerceAtMost(sorted.size.toLong()).toInt()
        return FileToolDirectoryPage(selected, next, next < sorted.size, revision)
    }

    /** 一页条目的元数据共用一次命名空间；路径经 stdin 传入，避免撑满 exec 参数。 */
    private fun statPage(paths: List<String>): List<FileToolStat> {
        if (paths.isEmpty()) return emptyList()
        val script = buildString {
            append("nexo_file_stat() {\n")
            append(statScript("\"${'$'}1\""))
            append("\n}\n")
            paths.forEach { path ->
                append("nexo_file_stat ").append(shellQuote(path)).append(" || exit ${'$'}?\n")
                append("printf '\\000'\n")
            }
        }
        val result = run(
            "sh -s",
            stdin = script.toByteArray(Charsets.UTF_8),
            maxOutputBytes = minOf(paths.size * MAX_STAT_BYTES, MAX_DIRECTORY_BYTES),
        )
        val records = decode(result.output).split('\u0000')
        if (records.size != paths.size + 1 || records.last().isNotEmpty()) {
            fail("FILE_METADATA_INVALID", "目录条目元数据不完整，请重新读取")
        }
        return paths.mapIndexed { index, path -> parseStat(path, records[index]) }
    }

    override fun write(
        path: String,
        bytes: ByteArray,
        append: Boolean,
        expectedRevision: String?,
        expectedSha256: String?,
    ): FileToolWriteResult {
        if (bytes.size > MAX_READ_BYTES) fail("FILE_TOO_LARGE", "单次写入内容超过限制")
        if (expectedSha256 != null && !expectedSha256.matches(Regex("[a-f0-9]{64}"))) {
            fail("INVALID_ARGUMENT", "内容版本格式无效")
        }
        val quoted = shellQuote(path)
        val parent = shellQuote(File(path).parent ?: "/")
        expectedRevision?.let {
            if (stat(path).revision != it) fail("FILE_CHANGED", "文件已变化，请重新读取后编辑")
        }
        val hashCheck = expectedSha256?.let {
            "nexo_hash=${'$'}(sha256sum < $quoted) || exit 45; " +
                "[ \"${'$'}{nexo_hash%% *}\" = ${shellQuote(it)} ] || exit 44; "
        }.orEmpty()
        // 保留既有 inode 的属主、模式和 SELinux 标签；如实报告非原子写入。
        run(
            "mkdir -p -- $parent || exit 43; " +
                "if [ -e $quoted ] && [ ! -f $quoted ]; then exit 42; fi; " +
                hashCheck + "cat ${if (append) ">>" else ">"} $quoted",
            stdin = bytes,
            maxOutputBytes = 8192,
        )
        return FileToolWriteResult(stat(path), atomic = false)
    }

    override fun createDirectory(path: String): FileToolStat {
        val quoted = shellQuote(path)
        run("[ ! -e $quoted ] || exit 46; mkdir -- $quoted", maxOutputBytes = 8192)
        return stat(path)
    }

    override fun copy(source: String, destination: String): FileToolStat {
        val quotedSource = shellQuote(source)
        val quotedDestination = shellQuote(destination)
        run(
            "[ -e $quotedSource ] || exit 41; [ ! -L $quotedSource ] || exit 48; " +
                "[ ! -e $quotedDestination ] || exit 46; cp -R -- $quotedSource $quotedDestination",
            maxOutputBytes = 8192,
        )
        return stat(destination)
    }

    override fun move(source: String, destination: String): FileToolStat {
        val quotedSource = shellQuote(source)
        val quotedDestination = shellQuote(destination)
        run(
            "[ -e $quotedSource ] || exit 41; " +
                "[ ! -e $quotedDestination ] || exit 46; mv -- $quotedSource $quotedDestination",
            maxOutputBytes = 8192,
        )
        return stat(destination)
    }

    override fun delete(path: String, recursive: Boolean) {
        val quoted = shellQuote(path)
        val command = if (recursive) {
            "([ -e $quoted ] || [ -L $quoted ]) || exit 41; rm -rf -- $quoted"
        } else {
            "([ -e $quoted ] || [ -L $quoted ]) || exit 41; " +
                "if [ -d $quoted ]; then rmdir -- $quoted; else rm -f -- $quoted; fi"
        }
        run(command, maxOutputBytes = 8192)
    }

    private fun run(
        command: String,
        stdin: ByteArray? = null,
        maxOutputBytes: Int,
        allowFailure: Boolean = false,
    ): OneShotShellResult {
        checkActive()
        val result = execute(command, stdin, maxOutputBytes)
        result.rootRevocation?.let { throw FileToolException(it.code, it.message, it.outcomeUnknown) }
        checkActive()
        when (result.exitCode) {
            SHELL_STDIN_FAILED_EXIT_CODE -> fail("FILE_INPUT_FAILED", "文件写入内容未能完整传输，请重新读取并确认文件状态")
            -3 -> fail("CANCELLED", "文件操作已取消")
            -2 -> fail("FILE_TIMEOUT", "文件操作超时")
            -1 -> fail("FILE_PROCESS_FAILED", "无法启动文件操作")
            41 -> fail("FILE_NOT_FOUND", "文件不存在或当前身份无法访问")
            42 -> fail("NOT_REGULAR_FILE", "目标不是普通文件")
            43 -> fail("FILE_ACCESS_DENIED", "当前身份没有文件访问权限")
            44 -> fail("FILE_CHANGED", "文件内容已变化，请重新读取后编辑")
            45 -> fail("FILE_HASH_UNAVAILABLE", "当前环境无法验证文件内容版本")
            46 -> fail("DESTINATION_EXISTS", "目标位置已有同名文件或文件夹")
            47 -> fail("LINUX_INPUT_UNMAPPED", "当前 Linux 实例未绑定该输入")
            48 -> fail("SYMLINK_UNSUPPORTED", "为避免越过工作区边界，不复制符号链接")
            0 -> Unit
            else -> if (!allowFailure || result.exitCode != 1) fail("FILE_COMMAND_FAILED", "文件操作失败（exit=${result.exitCode}）")
        }
        if (result.outputTruncated) fail("FILE_OUTPUT_LIMIT", "文件操作结果超过预算，请缩小范围")
        return result
    }

    private fun decode(bytes: ByteArray): String = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        fail("UNSUPPORTED_ENCODING", "文件名或元数据不是有效 UTF-8")
    }

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fail(code: String, message: String): Nothing = throw FileToolException(code, message)

    private companion object {
        const val BLOCK_BYTES = 4096
        const val MAX_READ_BYTES = 512 * 1024
        const val MAX_DIRECTORY_BYTES = 1024 * 1024
        const val MAX_DIRECTORY_ENTRIES = 20_000
        const val MAX_STAT_BYTES = 8192
    }
}
