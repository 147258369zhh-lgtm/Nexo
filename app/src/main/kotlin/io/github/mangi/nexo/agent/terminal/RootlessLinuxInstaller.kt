package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.agent.cli.NexoCliScriptDeployer
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.ensureActive
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import kotlin.coroutines.coroutineContext

internal class RootlessInstallFailure(val code: String, override val message: String) : IOException(message)

/** rootfs 的归属始终是 App UID；解包不创建设备节点，也不跟随归档中的链接写文件。 */
internal object RootlessLinuxInstaller {
    private const val MAX_EXPANDED_BYTES = 3L * 1024 * 1024 * 1024
    private const val MAX_ENTRIES = 200_000

    suspend fun extract(archive: File, destination: File, xz: Boolean, stripComponents: Int = 0) {
        require(destination.mkdirs() || destination.isDirectory)
        val root = destination.canonicalFile
        val links = mutableListOf<Triple<File, String, Boolean>>()
        var bytes = 0L
        var entries = 0
        archive.inputStream().buffered().use { raw ->
            val compressed = if (xz) XZInputStream(raw, 128 * 1024) else GZIPInputStream(raw)
            TarArchiveInputStream(compressed).use { tar ->
                while (true) {
                    coroutineContext.ensureActive()
                    val entry = tar.nextEntry ?: break
                    require(++entries <= MAX_ENTRIES) { "归档条目过多" }
                    val path = normalizedArchivePath(entry.name, stripComponents) ?: continue
                    val target = safePath(root, path)
                    require(entry.size >= 0 && entry.size <= MAX_EXPANDED_BYTES - bytes) { "归档展开大小超限" }
                    bytes += entry.size
                    when {
                        entry.isDirectory -> {
                            require(target.mkdirs() || target.isDirectory)
                            target.setReadable(true, true)
                            target.setWritable(true, true)
                            if (!target.setExecutable(true, false)) target.setExecutable(true, true)
                        }
                        entry.isSymbolicLink || entry.isLink -> links += Triple(target, entry.linkName, entry.isLink)
                        entry.isFile -> {
                            require(target.parentFile!!.mkdirs() || target.parentFile!!.isDirectory)
                            require(!Files.isSymbolicLink(target.toPath()))
                            if (entries % 64 == 1 || entry.size >= 1024L * 1024L) {
                                val available = root.usableSpace
                                if (available > 0 && entry.size + 16L * 1024 * 1024 > available) {
                                    throw RootlessInstallFailure("INSUFFICIENT_STORAGE", "存储空间不足，请清理内部存储后重试")
                                }
                            }
                            target.outputStream().use { output ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                var remaining = entry.size
                                while (remaining > 0) {
                                    coroutineContext.ensureActive()
                                    val count = tar.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                    if (count < 0) throw IOException("归档内容不完整")
                                    output.write(buffer, 0, count)
                                    remaining -= count
                                }
                            }
                            require(target.setReadable(true, true) && target.setWritable(true, true))
                            if (entry.mode and 0b001001001 != 0) require(target.setExecutable(true, false) || target.setExecutable(true, true))
                        }
                        entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO -> Unit
                        else -> throw IOException("不支持的归档条目")
                    }
                }
            }
        }
        // 链接最后落盘；归档后续条目无法借链接覆盖环境外的文件。
        val pendingHardlinks = links.filter { it.third }.toMutableList()
        while (pendingHardlinks.isNotEmpty()) {
            var resolved = false
            val iterator = pendingHardlinks.iterator()
            while (iterator.hasNext()) {
                coroutineContext.ensureActive()
                val (target, linkName) = iterator.next()
                val source = safePath(root, requireNotNull(normalizedArchivePath(linkName, stripComponents)))
                if (!source.isFile || Files.isSymbolicLink(source.toPath())) continue
                require(target.parentFile!!.mkdirs() || target.parentFile!!.isDirectory)
                require(!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) { "重复归档路径" }
                createHardlinkOrFallback(target, source)
                iterator.remove()
                resolved = true
            }
            require(resolved) { "归档硬链接目标不存在或形成循环" }
        }
        links.filterNot { it.third }.forEach { (target, linkName) ->
            coroutineContext.ensureActive()
            require('\u0000' !in linkName && linkName.isNotEmpty())
            val source = if (linkName.startsWith('/')) File(root, linkName.removePrefix("/")) else File(target.parentFile, linkName)
            val normalized = source.toPath().normalize()
            require(normalized.startsWith(root.toPath())) { "归档链接越界" }
            require(target.parentFile!!.mkdirs() || target.parentFile!!.isDirectory)
            require(!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) { "重复归档路径" }
            Files.createSymbolicLink(target.toPath(), target.parentFile!!.toPath().relativize(normalized))
        }
    }

    private fun normalizedArchivePath(raw: String, strip: Int): String? {
        require(!raw.startsWith('/') && '\u0000' !in raw) { "归档路径无效" }
        val segments = raw.split('/').filter { it.isNotEmpty() && it != "." }
        require(segments.none { it == ".." }) { "归档路径越界" }
        return segments.drop(strip).joinToString("/").takeIf { it.isNotEmpty() }
    }

    private fun safePath(root: File, relative: String): File {
        val path = File(root, relative).canonicalFile
        require(path.toPath().startsWith(root.toPath()) && path != root) { "归档路径越界" }
        return path
    }

    @Suppress("DEPRECATION")
    suspend fun installBase(
        artifact: VerifiedArtifact,
        archive: File,
        rootfs: File,
        distribution: LinuxDistribution,
        aptMirrors: List<DebianAptMirror> = emptyList(),
    ): Boolean {
        val staging = File(rootfs.parentFile, "rootfs.installing")
        try {
            if (!staging.parentFile!!.mkdirs() && !staging.parentFile!!.isDirectory) throw RootlessInstallFailure("INSTALL_DIRECTORY_UNAVAILABLE", "无法创建环境目录，请检查内部存储")
            val available = staging.parentFile!!.usableSpace
            if (available in 1 until 512L * 1024 * 1024) throw RootlessInstallFailure("INSUFFICIENT_STORAGE", "安装 Linux 至少需要 512 MB 可用内部存储，请清理后重试")
            if (Files.exists(staging.toPath(), LinkOption.NOFOLLOW_LINKS) && !deleteTreeNoFollow(staging)) throw RootlessInstallFailure("STAGING_CLEANUP_FAILED", "无法清理未完成安装，请重启 Nexo 后重试")
            val isXz = archive.name.endsWith(".tar.xz", ignoreCase = true)
            val stripComponents = if (distribution == LinuxDistribution.DEBIAN && isXz) 1 else 0
            extract(archive, staging, xz = isXz, stripComponents = stripComponents)
            listOf(
                "proc", "sys", "dev", "dev/shm", "workspace", "storage/emulated/0",
                "tmp", "usr/local/bin", "root", "etc/apt/apt.conf.d", "etc/apt/sources.list.d",
                "etc/dpkg/dpkg.cfg.d", "etc/profile.d", "etc/uv", "usr/sbin",
                LinuxOfflinePackageStore.GUEST_STORE_PATH.removePrefix("/"),
            ).forEach { File(staging, it).mkdirs() }
            ensureSdcardSymlink(staging)
            File(staging, "etc/resolv.conf").apply {
                Files.deleteIfExists(toPath())
                writeText("nameserver 223.5.5.5\nnameserver 119.29.29.29\nnameserver 1.1.1.1\n")
            }
            val effectiveMirrors = aptMirrors.ifEmpty { UbuntuEnvironmentInstaller.defaultAptMirrors() }
            File(staging, "etc/apt/sources.list").delete()
            File(staging, "etc/apt/sources.list.d/ubuntu.sources").delete()
            File(staging, "etc/apt/sources.list.d/nexo-ubuntu.sources").writeText(
                UbuntuEnvironmentInstaller.deb822SourcesText(effectiveMirrors.first().archiveBaseUrl),
            )
            File(staging, "etc/dpkg/dpkg.cfg.d/99nexo-rootless").writeText(ROOTLESS_DPKG_CONF)
            File(staging, "etc/apt/apt.conf.d/99nexo-rootless").writeText(ROOTLESS_APT_CONF)
            File(staging, "usr/sbin/policy-rc.d").apply { writeText("#!/bin/sh\nexit 101\n"); setExecutable(true, false) }
            File(staging, "etc/profile.d/nexo-env.sh").writeText(UbuntuEnvironmentInstaller.nexoEnvProfileScript())
            File(staging, "etc/environment").writeText(UbuntuEnvironmentInstaller.etcEnvironmentText())
            File(staging, "etc/pip.conf").writeText(UbuntuEnvironmentInstaller.pipConfText())
            File(staging, "etc/uv/uv.toml").writeText(UbuntuEnvironmentInstaller.uvTomlText())
            File(staging, "etc/npmrc").writeText(UbuntuEnvironmentInstaller.npmrcText())
            File(staging, "usr/local/bin/nexo-apt").apply {
                writeText(UbuntuEnvironmentInstaller.aptMirrorScript(effectiveMirrors) + "\n")
                setExecutable(true, false)
            }
            File(staging, "usr/local/bin/nexo").apply {
                writeText(NexoCliScriptDeployer.renderPosixScript())
                setExecutable(true, false)
            }
            val result = InstallerShellRunner.run(
                command = "/bin/sh -c ':'",
                timeoutSeconds = 20,
                environment = distribution.terminalEnvironment,
                linuxRootfsPath = staging.absolutePath,
                identity = "user",
                linuxBackend = LinuxExecutionBackend.PROOT,
            )
            if (result.exitCode != 0) {
                val tail = result.output.trim().takeLast(240).takeIf(String::isNotBlank)
                val baseMsg = "免 Root Linux（PRoot）启动校验失败（退出码 ${result.exitCode}）"
                throw RootlessInstallFailure(
                    "PROOT_START_FAILED",
                    if (tail != null) "$baseMsg：$tail" else "$baseMsg，请确认设备架构支持 PRoot 或尝试切换到 Root chroot 模式",
                )
            }
            File(staging, LinuxEnvironmentPaths.READY_MARKER).writeText(
                "version=${artifact.version}\ndistribution=${distribution.wireName}\nsha256=${artifact.sha256}\nbackend=proot\n",
            )
            if (Files.exists(rootfs.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)) {
                    throw RootlessInstallFailure("ENVIRONMENT_ALREADY_EXISTS", "已保留原环境目录，无法覆盖；请先导出所需文件再处理未完成的环境")
                }
                if (!deleteTreeNoFollow(rootfs)) {
                    throw RootlessInstallFailure("STAGING_CLEANUP_FAILED", "无法清理未完成的环境目录，请重启应用后重试")
                }
            }
            if (!staging.renameTo(rootfs)) throw RootlessInstallFailure("ENVIRONMENT_ACTIVATION_FAILED", "无法启用新环境，请检查内部存储空间后重试")
            return true
        } finally {
            if (Files.exists(staging.toPath(), LinkOption.NOFOLLOW_LINKS)) deleteTreeNoFollow(staging)
        }
    }

    internal fun createHardlinkOrFallback(
        target: File,
        source: File,
        linkAction: (java.nio.file.Path, java.nio.file.Path) -> Unit = { dst, src -> Files.createLink(dst, src) },
    ) {
        val linked = try {
            linkAction(target.toPath(), source.toPath())
            true
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (linked) return

        val symlinked = try {
            val relative = target.parentFile!!.toPath().relativize(source.toPath())
            Files.createSymbolicLink(target.toPath(), relative)
            true
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (symlinked) return

        source.copyTo(target, overwrite = false)
        require(target.setReadable(true, true) && target.setWritable(true, true))
        if (source.canExecute()) {
            require(target.setExecutable(true, false) || target.setExecutable(true, true))
        }
    }

    internal fun deleteTreeNoFollow(target: File): Boolean {
        val path = target.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        return try {
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.deleteIfExists(path)
                } catch (_: java.nio.file.AccessDeniedException) {
                    target.parentFile?.setWritable(true, true)
                    Files.deleteIfExists(path)
                }
                true
            } else {
                target.setReadable(true, true)
                target.setWritable(true, true)
                target.setExecutable(true, true)
                var allDeleted = true
                Files.newDirectoryStream(path).use { stream ->
                    for (child in stream) {
                        if (!deleteTreeNoFollow(child.toFile())) allDeleted = false
                    }
                }
                if (allDeleted) Files.deleteIfExists(path)
                !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
            }
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    internal const val ROOTLESS_DPKG_CONF: String = "force-unsafe-io\n"
    internal const val ROOTLESS_APT_CONF: String =
        "APT::Sandbox::User \"root\";\n" +
            "Acquire::Retries \"4\";\n" +
            "Acquire::http::Timeout \"25\";\n" +
            "Acquire::https::Timeout \"25\";\n" +
            "Acquire::http::Pipeline-Depth \"0\";\n" +
            "Dpkg::Options { \"--force-confdef\"; \"--force-confold\"; \"--force-unsafe-io\"; };\n"

    internal fun ensureSdcardSymlink(rootfs: File) {
        val sdcard = File(rootfs, "sdcard").toPath()
        Files.deleteIfExists(sdcard)
        Files.createSymbolicLink(sdcard, java.nio.file.Paths.get("/storage/emulated/0"))
    }
}
