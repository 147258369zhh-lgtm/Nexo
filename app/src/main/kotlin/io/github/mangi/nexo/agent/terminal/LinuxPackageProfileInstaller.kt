package io.github.mangi.nexo.agent.terminal

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** Target is fixed before waiting for the install lock; switching selection cannot retarget it. */
internal class LinuxPackageProfileInstaller(
    private val context: Context,
    private val distribution: LinuxDistribution,
    private val profile: LinuxPackageProfile,
    val backend: LinuxExecutionBackend = LinuxEnvironmentSettingsRepository.backend(context, distribution),
) {
    val rootfs: File = LinuxEnvironmentPaths.rootfsDir(context, distribution, backend)
    private val managedToolInstaller = PinnedLinuxToolInstaller(context)
    fun hasInstallationMarker(): Boolean = File(rootfs, profile.markerName).isFile
    fun isReady(): Boolean = linuxPackageProfileReady(rootfs, profile)
    suspend fun cachedStatus(): LinuxPackageProfileStatus = withContext(Dispatchers.IO) { LinuxPackageProfileStatus.read(File(rootfs, profile.markerName), profile.revision) }
    suspend fun status(): LinuxPackageProfileStatus = withContext(Dispatchers.IO) { probe(profile) }

    suspend fun install(force: Boolean = false, repair: Boolean = false, offlineOnly: Boolean = false, onProgress: suspend (PackageProfileInstallProgress) -> Unit = {}): PackageProfileInstallResult {
        // A global package lock can be held by a different screen/toolchain installation.
        onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.WAITING, profileId = profile.id))
        installMutex.lock()
        return try {
            if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath) || !File(rootfs, LinuxEnvironmentPaths.COMMON_TOOLS_MARKER).isFile)
                PackageProfileInstallResult.EnvironmentNotReady
            else withContext(Dispatchers.IO) { installLocked(profile, force, repair, offlineOnly, onProgress, mutableSetOf()) }
        } finally { installMutex.unlock() }
    }

    private suspend fun probe(target: LinuxPackageProfile): LinuxPackageProfileStatus {
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath) || !target.specs.containsKey(distribution))
            return LinuxPackageProfileStatus(false, null, System.currentTimeMillis())
        val result = runGuest(linuxProfileProbeScript(target, distribution), VERIFY_TIMEOUT_SECONDS)
        val status = LinuxPackageProfileStatus.fromProbe(result.exitCode, result.output)
        // Live status is read-only; it cannot race an installation marker replacement.
        return status
    }

    private suspend fun installLocked(target: LinuxPackageProfile, force: Boolean, repair: Boolean, offlineOnly: Boolean, onProgress: suspend (PackageProfileInstallProgress) -> Unit, visiting: MutableSet<String>): PackageProfileInstallResult {
        if (!visiting.add(target.id)) return PackageProfileInstallResult.Failed(PackageProfileInstallStage.CHECKING, target.id, reason = "Dependency cycle: ${target.id}")
        var currentStage = PackageProfileInstallStage.CHECKING
        suspend fun report(stage: PackageProfileInstallStage, detail: String? = null) {
            currentStage = stage
            onProgress(PackageProfileInstallProgress(stage, profileId = target.id, detail = detail))
        }
        suspend fun execute(command: String, initial: PackageProfileInstallStage, timeout: Long = INSTALL_TIMEOUT_SECONDS): PackageProfileInstallResult.Failed? {
            report(initial)
            val parser = LinuxPackageProgressParser(target.id, initial)
            val result = runGuest(command, timeout) { line ->
                parser.parse(line)?.let { parsed -> currentStage = parsed.stage; onProgress(parsed) }
            }
            return if (result.exitCode == 0) null else PackageProfileInstallResult.Failed(currentStage, target.id, result.exitCode, linuxPackageFailureReason(result))
        }
        try {
            report(PackageProfileInstallStage.CHECKING)
            if (!target.specs.containsKey(distribution)) return PackageProfileInstallResult.Failed(PackageProfileInstallStage.CHECKING, target.id, reason = "Unsupported distribution: ${distribution.wireName}")
            // Existing command readiness never implies that it is the newest upstream release.
            val alreadyReady = !force && !repair && probe(target).ready
            target.dependsOn?.let { dependency ->
                // Upgrading the requested capability must not reinstall a large, healthy dependency.
                val result = installLocked(dependency, false, false, offlineOnly, onProgress, visiting)
                if (result != PackageProfileInstallResult.Installed && result != PackageProfileInstallResult.AlreadyReady) return result
            }
            if (alreadyReady) {
                // A prior release or interrupted install may have working commands but no current marker.
                // Refresh that marker so the cache and visible live status agree on the next screen visit.
                report(PackageProfileInstallStage.VERIFYING)
                val verified = runGuest(linuxProfileProbeScript(target, distribution, writeMarker = true), VERIFY_TIMEOUT_SECONDS)
                if (!LinuxPackageProfileStatus.fromProbe(verified.exitCode, verified.output).ready)
                    return PackageProfileInstallResult.Failed(PackageProfileInstallStage.VERIFYING, target.id, verified.exitCode, linuxPackageFailureReason(verified))
                if (backend == LinuxExecutionBackend.CHROOT) {
                    UbuntuEnvironmentInstaller.normalizeSharedRootfsOwnership(context, rootfs)
                }
                if (target.id != "apk-analysis-java") {
                    LinuxOfflinePackageStore.recordProfileInstalled(context, distribution, target.id)
                }
                report(PackageProfileInstallStage.COMPLETE)
                return PackageProfileInstallResult.AlreadyReady
            }
            if (target.id == LinuxFridaClientProbe.PROFILE_ID) {
                if (runGuest("test -x /usr/bin/python3 && /usr/bin/python3 -c 'import venv'", 20).exitCode != 0) {
                    if (offlineOnly) {
                        val debCheck = LinuxOfflinePackageStore.verifyDebStoreForOfflineInstall(context, distribution)
                        if (debCheck.rejectedCount > 0 || debCheck.verifiedCount == 0) {
                            return PackageProfileInstallResult.Failed(PackageProfileInstallStage.CHECKING, target.id, reason = "Offline .deb verification failed")
                        }
                    }
                    execute(packageInstallScript(LinuxPackageSpec(packages = listOf("python3")), false, false, offlineOnly),
                        PackageProfileInstallStage.DOWNLOADING)?.let { return it }
                }
                LinuxFridaClientProbe.install(context, distribution, backend, rootfs, offlineOnly) { update ->
                    currentStage = update.stage
                    onProgress(update)
                }?.let { return it }
                if (backend == LinuxExecutionBackend.CHROOT) {
                    UbuntuEnvironmentInstaller.normalizeSharedRootfsOwnership(context, rootfs)
                }
                LinuxOfflinePackageStore.restoreStoreOwnership(context)
                LinuxOfflinePackageStore.sealDebStore(context, distribution)
                report(PackageProfileInstallStage.COMPLETE)
                return PackageProfileInstallResult.Installed
            }
            val spec = target.spec(distribution)
            // A healthy local native linker is sufficient for the verified Rust bundle. Do not
            // make the install depend on apt network availability just to redownload it.
            val rustLinkerReady = target.id == LinuxCapabilityCatalog.RUST.id &&
                runGuest(linuxRustLinkerProbe(), 30).exitCode == 0
            // Preserve a previous marker until the replacement has passed its live probes.
            if (spec.packages.isNotEmpty() && !rustLinkerReady) {
                if (offlineOnly) {
                    val debCheck = LinuxOfflinePackageStore.verifyDebStoreForOfflineInstall(context, distribution)
                    if (debCheck.rejectedCount > 0 || debCheck.verifiedCount == 0) {
                        return PackageProfileInstallResult.Failed(PackageProfileInstallStage.CHECKING, target.id, reason = "Offline .deb store unavailable or failed integrity verification")
                    }
                }
                execute(packageInstallScript(spec, force, repair, offlineOnly), PackageProfileInstallStage.DOWNLOADING)?.let { return it }
            }
            val managedTools = (listOfNotNull(spec.managedTool) + spec.managedTools).distinct()
            managedTools.forEach { tool ->
                val installed = managedToolInstaller.install(tool, distribution, rootfs, offlineOnly = offlineOnly, backend = backend,
                    onStage = { stage -> report(stage, tool.name) },
                    onProgress = { downloaded, total ->
                        currentStage = PackageProfileInstallStage.DOWNLOADING
                        onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.DOWNLOADING, downloaded, total, target.id, tool.name))
                    })
                if (!installed) return PackageProfileInstallResult.Failed(currentStage, target.id, reason = "${tool.name}: download, checksum or activation failed")
            }
            val snapshotFile = LinuxOfflinePackageStore.snapshotFile(context, target.id)
            val snapshotRestored = if (offlineOnly && snapshotItems(target.id).isNotEmpty() &&
                LinuxOfflinePackageStore.verifySnapshot(context, target.id, snapshotFile)) {
                val guestSnapshot = "${LinuxOfflinePackageStore.GUEST_STORE_PATH}/snapshots/${snapshotFile.name}"
                execute("set -e\ntar -xzf ${shellQuote(guestSnapshot)} -C /\n", PackageProfileInstallStage.INSTALLING) == null
            } else {
                false
            }
            if (!snapshotRestored) {
                val setup = setupScript(target, spec, offlineOnly)
                if (setup.isNotBlank()) execute(setup, PackageProfileInstallStage.INSTALLING)?.let { return it }
            }
            // Rust commits its marker in the same transaction as its verified launchers.
            if (target.id == LinuxCapabilityCatalog.RUST.id && managedTools == listOf(ManagedLinuxTool.RUST)) {
                if (backend == LinuxExecutionBackend.CHROOT) {
                    UbuntuEnvironmentInstaller.normalizeSharedRootfsOwnership(context, rootfs)
                }
                LinuxOfflinePackageStore.restoreStoreOwnership(context)
                LinuxOfflinePackageStore.sealDebStore(context, distribution)
                LinuxOfflinePackageStore.recordProfileInstalled(context, distribution, target.id)
                report(PackageProfileInstallStage.COMPLETE)
                return PackageProfileInstallResult.Installed
            }
            report(PackageProfileInstallStage.VERIFYING)
            val verified = runGuest(linuxProfileProbeScript(target, distribution, writeMarker = true), VERIFY_TIMEOUT_SECONDS)
            AndroidAgentLogger.info("Package profile distribution=${distribution.wireName} backend=${backend.wireName} profile=${target.id} exitCode=${verified.exitCode}")
            if (!LinuxPackageProfileStatus.fromProbe(verified.exitCode, verified.output).ready)
                return PackageProfileInstallResult.Failed(PackageProfileInstallStage.VERIFYING, target.id, verified.exitCode, linuxPackageFailureReason(verified))
            if (!offlineOnly) {
                captureVerifiedSnapshot(target.id, snapshotFile)
            }
            if (backend == LinuxExecutionBackend.CHROOT) {
                UbuntuEnvironmentInstaller.normalizeSharedRootfsOwnership(context, rootfs)
            }
            LinuxOfflinePackageStore.restoreStoreOwnership(context)
            LinuxOfflinePackageStore.sealDebStore(context, distribution)
            if (target.id != "apk-analysis-java") {
                LinuxOfflinePackageStore.recordProfileInstalled(context, distribution, target.id)
            }
            report(PackageProfileInstallStage.COMPLETE)
            return PackageProfileInstallResult.Installed
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: java.io.IOException) {
            return PackageProfileInstallResult.Failed(currentStage, target.id, reason = linuxPackageDiagnosticText(error.message.orEmpty()).ifBlank { error.javaClass.simpleName })
        } finally { visiting.remove(target.id) }
    }

    private suspend fun captureVerifiedSnapshot(profileId: String, snapshotFile: File) {
        val items = snapshotItems(profileId)
        if (items.isEmpty()) return
        val guestDir = "${LinuxOfflinePackageStore.GUEST_STORE_PATH}/snapshots"
        val guestDest = "$guestDir/${snapshotFile.name}"
        val script = buildString {
            appendLine("set -e")
            appendLine("mkdir -p ${shellQuote(guestDir)}")
            appendLine("set --")
            items.forEach { rel ->
                appendLine("for nexo_item in /${rel}; do if [ -e \"${'$'}nexo_item\" ] || [ -L \"${'$'}nexo_item\" ]; then set -- \"${'$'}@\" \"${'$'}{nexo_item#/}\"; fi; done")
            }
            appendLine("if [ \"${'$'}#\" -gt 0 ]; then tar -czf ${shellQuote("$guestDest.tmp")} -C / \"${'$'}@\" && mv -f ${shellQuote("$guestDest.tmp")} ${shellQuote(guestDest)}; fi")
        }
        val res = runGuest(script, 300)
        if (res.exitCode == 0) {
            LinuxOfflinePackageStore.restoreStoreOwnership(context)
            LinuxOfflinePackageStore.sealSnapshot(context, profileId, snapshotFile)
        }
    }

    private fun snapshotItems(profileId: String): List<String> = when (profileId) {
        "python" -> listOf("opt/nexo/python", "usr/local/bin/python*")
        "python_dev" -> listOf("opt/nexo/uv-tools", "usr/local/bin/pytest", "usr/local/bin/py.test", "usr/local/bin/ruff")
        "media" -> listOf("usr/local/bin/magick")
        "scientific" -> listOf("opt/nexo/scientific", "usr/local/bin/jupyter*", "opt/nexo/venv")
        "duckdb" -> listOf("opt/nexo/duckdb", "usr/local/bin/nexo-duckdb-python")
        "office_modern" -> listOf("opt/nexo/typst", "usr/local/bin/typst", "opt/nexo/venv")
        "media_pro" -> listOf("opt/nexo/venv", "usr/local/bin/yt-dlp", "usr/local/bin/gallery-dl")
        "data_modern" -> listOf("opt/nexo/venv", "usr/local/bin/nexo-duckdb", "usr/local/bin/duckdb")
        "dev_cli" -> listOf("opt/nexo/venv", "usr/local/bin/sqlite-utils", "usr/local/bin/datasette")
        "ai_web_service" -> listOf("opt/nexo/venv", "usr/local/bin/uvicorn", "usr/local/bin/jupyter-lab")
        "node_dev" -> listOf("usr/local/lib/node_modules/pnpm", "usr/local/lib/node_modules/typescript", "usr/local/bin/pn*", "usr/local/bin/tsc", "usr/local/bin/tsserver")
        "kimi" -> listOf("usr/local/lib/node_modules/@moonshot-ai", "usr/local/bin/kimi")
        "playwright_browser" -> listOf("opt/nexo/playwright", "opt/nexo/playwright-browsers", "usr/local/bin/chromium", "usr/local/bin/nexo-playwright-mcp")
        else -> emptyList()
    }

    private suspend fun runGuest(command: String, timeout: Long, onOutput: (suspend (String) -> Unit)? = null) = InstallerShellRunner.run(
        command = command,
        timeoutSeconds = timeout,
        environment = distribution.terminalEnvironment,
        linuxRootfsPath = rootfs.absolutePath,
        identity = if (backend == LinuxExecutionBackend.PROOT) "user" else "root",
        onOutput = onOutput,
        linuxBackend = backend,
    )

    private fun packageInstallScript(spec: LinuxPackageSpec, force: Boolean, repair: Boolean, offlineOnly: Boolean = false): String {
        val selectedId = LinuxSourceSettings.selectedId(context, distribution, LinuxSourceSettings.APT)
        val ordered = LinuxSourceSettings.ordered(context, distribution, LinuxSourceSettings.APT)
            .filter { it.kind == LinuxSourceSettings.APT }
        val mirrors = if (selectedId == "overseas") {
            ordered.map { DebianAptMirror(it.id, it.archiveUrl, it.securityUrl ?: it.archiveUrl) }
        } else {
            val custom = ordered.filter { it.id.startsWith("source-") }
                .map { DebianAptMirror(it.id, it.archiveUrl, it.securityUrl ?: it.archiveUrl) }
            val builtin = UbuntuEnvironmentScripts.defaultAptMirrors()
            val domestic = builtin.filterNot { it.id == "official" }
            val official = builtin.filter { it.id == "official" }
            (custom + domestic + official).distinctBy { it.id }
        }
        val script = UbuntuEnvironmentInstaller.aptMirrorScript(mirrors)
        return linuxPackageInstallScript(distribution, spec.packages, force, script, repair, offlineOnly)
    }

    private fun setupScript(target: LinuxPackageProfile, spec: LinuxPackageSpec, offlineOnly: Boolean = false): String {
        val script = spec.setupScript ?: return ""
        val cacheEnv = """
            if [ -d ${shellQuote("${LinuxOfflinePackageStore.GUEST_STORE_PATH}/cache")} ]; then
              export UV_CACHE_DIR=${shellQuote("${LinuxOfflinePackageStore.GUEST_STORE_PATH}/cache/uv")}
              export npm_config_cache=${shellQuote("${LinuxOfflinePackageStore.GUEST_STORE_PATH}/cache/npm")}
              export PIP_CACHE_DIR=${shellQuote("${LinuxOfflinePackageStore.GUEST_STORE_PATH}/cache/pip")}
              mkdir -p "${'$'}UV_CACHE_DIR" "${'$'}npm_config_cache" "${'$'}PIP_CACHE_DIR" 2>/dev/null || true
            fi
        """.trimIndent() + "\n"
        if (target.id == "python") {
            if (offlineOnly) {
                return cacheEnv + "set -e\nUV_OFFLINE=1 sh -e -c " + shellQuote(script) + "\n"
            }
            val mirrors = (LinuxSourceSettings.sourceUrls(context, distribution, LinuxSourceSettings.PYTHON) + listOf(
                "https://mirror.nju.edu.cn/github-release/astral-sh/python-build-standalone",
                "https://gh-proxy.com/https://github.com/astral-sh/python-build-standalone/releases/download",
            )).distinct()
            return buildString {
                append(cacheEnv)
                append("set -e\nfor nexo_source in ").append(mirrors.joinToString(" ") { shellQuote(it) }).append("; do\n")
                append("export UV_PYTHON_INSTALL_MIRROR=\"${'$'}nexo_source\"\nif sh -e -c ").append(shellQuote(script)).append("; then exit 0; fi\ndone\n")
                append("unset UV_PYTHON_INSTALL_MIRROR\n").append(script).append('\n')
            }
        }
        val npm = target.id in setOf("kimi", "node_dev", "playwright_browser")
        val pypi = target.id in setOf("python_dev", "duckdb", "office_modern", "media_pro", "data_modern", "dev_cli", "ai_web_service", "scientific")
        val kind = if (npm) LinuxSourceSettings.NPM else if (pypi) LinuxSourceSettings.PYPI else null
        if (kind == null) return cacheEnv + "set -e\n$script"
        val action = if (target.id == "kimi") "npm install -g --prefix /usr/local @moonshot-ai/kimi-code@latest" else script
        if (offlineOnly) {
            return if (npm) cacheEnv + "set -e\nnpm_config_offline=true sh -e -c " + shellQuote(action) + "\n"
            else cacheEnv + "set -e\nUV_OFFLINE=1 sh -e -c " + shellQuote(action) + "\n"
        }
        val defaults = if (npm) {
            listOf("https://registry.npmmirror.com", "https://registry.npmjs.org")
        } else {
            listOf("https://pypi.tuna.tsinghua.edu.cn/simple", "https://mirrors.aliyun.com/pypi/simple", "https://pypi.org/simple")
        }
        val urls = (LinuxSourceSettings.sourceUrls(context, distribution, kind) + defaults).distinct()
        val variable = if (npm) "npm_config_registry" else "UV_DEFAULT_INDEX"
        return buildString {
            append(cacheEnv)
            append("set -e\nfor nexo_source in ").append(urls.joinToString(" ") { shellQuote(it) }).append("; do\n")
            append("export ").append(variable).append("=\"${'$'}nexo_source\"\n")
            append("if sh -e -c ").append(shellQuote(action)).append("; then exit 0; fi\ndone\nexit 1\n")
        }
    }

    companion object {
        // TeX/font triggers under PRoot can be much slower than the package download itself.
        private const val INSTALL_TIMEOUT_SECONDS = 3600L
        private const val VERIFY_TIMEOUT_SECONDS = 300L
        private val installMutex = Mutex()
    }
}

/** Preserve an existing service policy and restore it even when APT fails. */
internal fun debianNoServiceStartScript(): String = """
    nexo_policy_backup=
    if [ -e /usr/sbin/policy-rc.d ]; then
      nexo_policy_backup=${'$'}(mktemp)
      cp -p /usr/sbin/policy-rc.d "${'$'}nexo_policy_backup"
    fi
    trap 'if [ -n "${'$'}nexo_policy_backup" ]; then cp -p "${'$'}nexo_policy_backup" /usr/sbin/policy-rc.d; rm -f "${'$'}nexo_policy_backup"; else rm -f /usr/sbin/policy-rc.d; fi' EXIT
    printf '#!/bin/sh\nexit 101\n' > /usr/sbin/policy-rc.d
    chmod 0755 /usr/sbin/policy-rc.d
""".trimIndent() + "\n"
