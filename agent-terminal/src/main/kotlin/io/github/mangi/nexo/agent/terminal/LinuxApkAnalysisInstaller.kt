package io.github.mangi.nexo.agent.terminal

import android.content.Context
import android.os.Build
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

enum class ApkAnalysisInstallStage {
    CHECKING,
    DOWNLOADING,
    PREPARING,
    INSTALLING_JAVA,
    ACTIVATING,
    VERIFYING,
    COMPLETE,
}

data class ApkAnalysisInstallProgress(
    val stage: ApkAnalysisInstallStage,
    val artifactName: String? = null,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
)

sealed interface ApkAnalysisInstallResult {
    data object AlreadyReady : ApkAnalysisInstallResult
    data object EnvironmentNotReady : ApkAnalysisInstallResult
    data class InsufficientSpace(val requiredBytes: Long, val availableBytes: Long) : ApkAnalysisInstallResult
    data object Installed : ApkAnalysisInstallResult
    data class Failed(val stage: ApkAnalysisInstallStage, val failure: LinuxInstallFailure) : ApkAnalysisInstallResult
}

enum class LinuxInstallFailureKind {
    DOWNLOAD, EXTRACTION, DEPENDENCY, SETUP, PROBE, SHELL_UNAVAILABLE, TIMEOUT,
}

data class LinuxInstallFailure(
    val kind: LinuxInstallFailureKind,
    val subject: String,
    val exitCode: Int? = null,
    val detail: String? = null,
) {
    fun reason(): String = listOfNotNull("$subject: ${kind.name}", detail).joinToString(": ")
}

private fun linuxApkCommandFailureKind(exitCode: Int?, kind: LinuxInstallFailureKind): LinuxInstallFailureKind =
    when (exitCode) {
        -1 -> LinuxInstallFailureKind.SHELL_UNAVAILABLE
        -2 -> LinuxInstallFailureKind.TIMEOUT
        else -> kind
    }

private fun InstallerCommandResult.apkFailure(kind: LinuxInstallFailureKind, subject: String): LinuxInstallFailure? =
    if (exitCode == 0) null else LinuxInstallFailure(
        linuxApkCommandFailureKind(exitCode, kind), subject, exitCode,
        linuxPackageFailureReason(this).ifBlank { null },
    )

fun linuxApkAnalysisReady(rootfs: File): Boolean {
    val marker = File(rootfs, LinuxEnvironmentPaths.APK_ANALYSIS_MARKER)
    if (!marker.isFile) return false
    return runCatching {
        marker.useLines { lines ->
            lines.any { line -> line.trim() == "profile=${LinuxEnvironmentPaths.APK_ANALYSIS_REVISION}" }
        }
    }.getOrDefault(false)
}

@Suppress("DEPRECATION")
internal fun linuxApkAnalysisRuntimePackage(distribution: LinuxDistribution): String = when (distribution) {
    LinuxDistribution.UBUNTU, LinuxDistribution.DEBIAN -> "openjdk-21-jre-headless"
}

@Suppress("DEPRECATION")
internal fun linuxApkAnalysisSupportPackages(distribution: LinuxDistribution): List<String> = when (distribution) {
    LinuxDistribution.UBUNTU, LinuxDistribution.DEBIAN -> listOf("openjdk-21-jre-headless", "zipalign", "apksigner")
}

private const val APK_ANALYSIS_SYSTEM_JAVA = "/usr/bin/java"
private val APK_ANALYSIS_JAVA_CANDIDATES = listOf(APK_ANALYSIS_SYSTEM_JAVA, "/usr/local/bin/java")
private const val APK_ANALYSIS_HOME = "/opt/nexo/apk-analysis/current"
private val APK_ANALYSIS_COMMANDS = listOf("jadx", "apktool", "smali", "baksmali")
private val APK_ANALYSIS_EXPORTED_COMMANDS = APK_ANALYSIS_COMMANDS + "aapt2"

/** 为当前 Linux 发行版安装 Java 分析工具及 ARM64 AAPT2 / zipalign / apksigner，支持 APK 解码与回编译。 */
class LinuxApkAnalysisInstaller(
    private val context: Context,
    private val distribution: LinuxDistribution,
    private val artifactDownloader: VerifiedArtifactDownloader = VerifiedArtifactDownloader(),
    private val backend: LinuxExecutionBackend = LinuxEnvironmentSettingsRepository.backend(context, distribution),
) {
    private val rootfs = LinuxEnvironmentPaths.rootfsDir(context, distribution, backend)

    fun hasInstallationMarker(): Boolean = File(rootfs, LinuxEnvironmentPaths.APK_ANALYSIS_MARKER).isFile

    fun isReady(): Boolean = linuxApkAnalysisReady(rootfs)

    /** Read-only, live readiness of the installed launchers, not just of their cached marker. */
    suspend fun status(): LinuxPackageProfileStatus = withContext(Dispatchers.IO) {
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)) {
            return@withContext LinuxPackageProfileStatus(false, null, System.currentTimeMillis())
        }
        val result = runGuest(probeScript())
        LinuxPackageProfileStatus.fromProbe(result.exitCode, result.output)
    }

    suspend fun install(
        force: Boolean = false,
        offlineOnly: Boolean = false,
        onProgress: suspend (ApkAnalysisInstallProgress) -> Unit = {},
    ): ApkAnalysisInstallResult {
        installMutex.lock()
        return try {
            installLocked(force, offlineOnly, onProgress)
        } finally {
            installMutex.unlock()
        }
    }

    private suspend fun installLocked(
        force: Boolean,
        offlineOnly: Boolean,
        onProgress: suspend (ApkAnalysisInstallProgress) -> Unit,
    ): ApkAnalysisInstallResult = withContext(Dispatchers.IO) {
        onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.CHECKING))
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath) ||
            !File(rootfs, LinuxEnvironmentPaths.COMMON_TOOLS_MARKER).isFile
        ) {
            return@withContext ApkAnalysisInstallResult.EnvironmentNotReady
        }
        if (!force && isReady()) {
            onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.VERIFYING))
            if (status().ready) {
                LinuxOfflinePackageStore.recordApkAnalysisInstalled(context, distribution)
                return@withContext ApkAnalysisInstallResult.AlreadyReady
            }
        }
        val availableBytes = rootfs.parentFile?.usableSpace ?: context.filesDir.usableSpace
        if (availableBytes < MIN_AVAILABLE_BYTES) {
            return@withContext ApkAnalysisInstallResult.InsufficientSpace(
                requiredBytes = MIN_AVAILABLE_BYTES,
                availableBytes = availableBytes,
            )
        }

        LinuxOfflinePackageStore.prepareStoreLayout(context)
        val requiredArtifacts = ARTIFACTS + listOfNotNull(aapt2ArtifactForAbis())
        val downloadedArtifacts = linkedMapOf<VerifiedArtifact, File>()
        for (artifact in requiredArtifacts) {
            coroutineContext.ensureActive()
            val target = LinuxOfflinePackageStore.toolFile(context, artifact)
            if (artifactDownloader.verify(artifact, target)) {
                onProgress(
                    ApkAnalysisInstallProgress(
                        stage = ApkAnalysisInstallStage.DOWNLOADING,
                        artifactName = artifact.id,
                        downloadedBytes = artifact.sizeBytes,
                        totalBytes = artifact.sizeBytes,
                    ),
                )
                downloadedArtifacts[artifact] = target
                continue
            }
            if (offlineOnly) {
                return@withContext ApkAnalysisInstallResult.Failed(
                    ApkAnalysisInstallStage.DOWNLOADING,
                    LinuxInstallFailure(LinuxInstallFailureKind.DOWNLOAD, "${artifact.id} ${artifact.version}", detail = "Offline package store missing verified archive"),
                )
            }
            onProgress(
                ApkAnalysisInstallProgress(
                    stage = ApkAnalysisInstallStage.DOWNLOADING,
                    artifactName = artifact.id,
                    totalBytes = artifact.sizeBytes,
                ),
            )
            val downloaded = artifactDownloader.download(LinuxSourceSettings.resolveArtifact(context, distribution, artifact, LinuxSourceSettings.TOOL_ARCHIVE), target) { downloadedBytes, totalBytes ->
                onProgress(
                    ApkAnalysisInstallProgress(
                        stage = ApkAnalysisInstallStage.DOWNLOADING,
                        artifactName = artifact.id,
                        downloadedBytes = downloadedBytes,
                        totalBytes = totalBytes,
                    ),
                )
            }
            if (!downloaded) {
                return@withContext ApkAnalysisInstallResult.Failed(
                    ApkAnalysisInstallStage.DOWNLOADING,
                    LinuxInstallFailure(LinuxInstallFailureKind.DOWNLOAD, "${artifact.id} ${artifact.version}"),
                )
            }
            downloadedArtifacts[artifact] = target
        }

        coroutineContext.ensureActive()
        onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.PREPARING))
        val staging = LinuxEnvironmentPaths.profileStagingDir(context, "$PROFILE_ID-${UUID.randomUUID()}")
        try {
            prepareStaging(staging, downloadedArtifacts)?.let {
                return@withContext ApkAnalysisInstallResult.Failed(ApkAnalysisInstallStage.PREPARING, it)
            }

            onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.INSTALLING_JAVA))
            val javaPath = findInstalledJava()
            val hasSigningTools =
                runGuest("command -v zipalign >/dev/null 2>&1 && command -v apksigner >/dev/null 2>&1").exitCode == 0
            val effectiveJava = if (javaPath != null && hasSigningTools) {
                javaPath
            } else {
                installJava(offlineOnly)?.let {
                    return@withContext ApkAnalysisInstallResult.Failed(ApkAnalysisInstallStage.INSTALLING_JAVA, it)
                }
                javaPath ?: APK_ANALYSIS_SYSTEM_JAVA
            }

            onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.ACTIVATING))
            activateStaging(staging, effectiveJava, onProgress)?.let { result ->
                return@withContext result
            }

            if (backend == LinuxExecutionBackend.CHROOT) {
                UbuntuEnvironmentInstaller.normalizeSharedRootfsOwnership(context, rootfs)
            }
            LinuxOfflinePackageStore.restoreStoreOwnership(context)
            LinuxOfflinePackageStore.sealDebStore(context, distribution)
            LinuxOfflinePackageStore.recordApkAnalysisInstalled(context, distribution)
            onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.COMPLETE))
            ApkAnalysisInstallResult.Installed
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun prepareStaging(
        staging: File,
        artifacts: Map<VerifiedArtifact, File>,
    ): LinuxInstallFailure? = try {
        check(staging.mkdirs())
        val jadxArchive = artifacts.getValue(JADX_ARTIFACT)
        check(extractJadx(jadxArchive, staging))
        val libraryDir = File(staging, "lib").apply { check(mkdirs()) }
        artifacts.getValue(APKTOOL_ARTIFACT).copyTo(File(libraryDir, "apktool.jar"), overwrite = true)
        artifacts.getValue(SMALI_ARTIFACT).copyTo(File(libraryDir, "smali.jar"), overwrite = true)
        artifacts.getValue(BAKSMALI_ARTIFACT).copyTo(File(libraryDir, "baksmali.jar"), overwrite = true)
        val binDir = File(staging, "bin").apply { check(mkdirs()) }
        File(binDir, "jadx").writeText(JADX_WRAPPER)
        File(binDir, "apktool").writeText(APKTOOL_WRAPPER)
        File(binDir, "smali").writeText(javaJarWrapper("smali.jar"))
        File(binDir, "baksmali").writeText(javaJarWrapper("baksmali.jar"))
        artifacts[aapt2ArtifactForAbis()]?.let { aapt2File ->
            val dest = File(binDir, "aapt2")
            aapt2File.copyTo(dest, overwrite = true)
            dest.setExecutable(true, false)
        }
        null
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (throwable: Throwable) {
        AndroidAgentLogger.warn(
            "APK analysis profile action=prepare outcome=failed errorType=${throwable.safeLogType()}",
        )
        staging.deleteRecursively()
        LinuxInstallFailure(LinuxInstallFailureKind.EXTRACTION, "APK analysis staging", detail = throwable.safeLogType())
    }

    private fun extractJadx(archive: File, staging: File): Boolean {
        val targets = mapOf(
            "lib/jadx-$JADX_VERSION-all.jar" to File(staging, "jadx/lib/jadx-$JADX_VERSION-all.jar"),
            "LICENSE" to File(staging, "licenses/jadx-LICENSE"),
        )
        val extracted = mutableSetOf<String>()
        var extractedBytes = 0L
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = targets[entry.name]
                if (target != null) {
                    check(!entry.isDirectory && extracted.add(entry.name))
                    target.parentFile?.mkdirs()
                    target.outputStream().buffered().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            extractedBytes += count.toLong()
                            check(extractedBytes <= MAX_JADX_EXTRACTED_BYTES)
                            output.write(buffer, 0, count)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
        return extracted == targets.keys
    }

    private suspend fun findInstalledJava(): String? {
        val result = runGuest(linuxApkJavaSelection())
        return if (result.exitCode == 0) {
            result.output.lineSequence().map(String::trim).firstOrNull { it in APK_ANALYSIS_JAVA_CANDIDATES }
        } else null
    }

    private suspend fun installJava(offlineOnly: Boolean = false): LinuxInstallFailure? {
        val supportPackages = linuxApkAnalysisSupportPackages(distribution)
        // APK tools need a JRE plus zipalign/apksigner on Debian. Do not replace an existing independent JDK.
        val runtime = LinuxPackageProfile(
            id = "apk-analysis-java",
            markerName = ".nexo-apk-analysis-java-ready",
            revision = 2,
            specs = mapOf(distribution to LinuxPackageSpec(
                packages = supportPackages,
                checks = listOf(LinuxPackageCheck(APK_ANALYSIS_SYSTEM_JAVA, linuxApkJavaProbe())),
            )),
        )
        return when (val result = LinuxPackageProfileInstaller(context, distribution, runtime, backend).install(repair = !offlineOnly, offlineOnly = offlineOnly)) {
            PackageProfileInstallResult.Installed, PackageProfileInstallResult.AlreadyReady -> null
            PackageProfileInstallResult.EnvironmentNotReady ->
                LinuxInstallFailure(LinuxInstallFailureKind.DEPENDENCY, "Java", detail = "Environment not ready")
            is PackageProfileInstallResult.DependencyMissing ->
                LinuxInstallFailure(LinuxInstallFailureKind.DEPENDENCY, result.profileId, detail = "Dependency missing")
            is PackageProfileInstallResult.Failed -> LinuxInstallFailure(
                kind = linuxApkCommandFailureKind(result.exitCode, LinuxInstallFailureKind.DEPENDENCY),
                subject = supportPackages.joinToString("+"),
                exitCode = result.exitCode,
                detail = result.stage.name + (result.reason?.let { linuxPackageDiagnosticText(it) }
                    ?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
            )
        }
    }

    private suspend fun activateStaging(
        staging: File,
        javaPath: String,
        onProgress: suspend (ApkAnalysisInstallProgress) -> Unit,
    ): ApkAnalysisInstallResult.Failed? {
        fun failed(stage: ApkAnalysisInstallStage, failure: LinuxInstallFailure) = ApkAnalysisInstallResult.Failed(stage, failure)
        val pending = "/opt/nexo/apk-analysis.installing-${UUID.randomUUID()}"
        val pendingTools = "$pending/tools"
        val hostPending = File(rootfs, pendingTools.removePrefix("/"))
        try {
            val mkdir = runGuest("mkdir -p $pending /opt/nexo/apk-analysis /usr/local/bin")
            mkdir.apkFailure(LinuxInstallFailureKind.SETUP, "APK analysis staging")?.let {
                return failed(ApkAnalysisInstallStage.ACTIVATING, it)
            }
            if (backend == LinuxExecutionBackend.PROOT) {
                if (!staging.renameTo(hostPending) && !staging.copyRecursively(hostPending)) {
                    throw IOException("Cannot copy APK analysis staging directory")
                }
            } else {
                val moved = InstallerShellRunner.run("""
                    ${AndroidBusyBox.discoveryScript()}
                    [ -n "${'$'}nexo_busybox" ] || exit 127
                    "${'$'}nexo_busybox" mv ${shellQuote(staging.absolutePath)} ${shellQuote(hostPending.absolutePath)}
                """.trimIndent(), 120, TerminalEnvironment.ANDROID, identity = "root")
                moved.apkFailure(LinuxInstallFailureKind.SETUP, "APK analysis staging")?.let {
                    return failed(ApkAnalysisInstallStage.ACTIVATING, it)
                }
            }

            val marker = "$pending/readiness"
            val script = buildString {
                appendLine("set -e")
                appendLine("printf %s ${shellQuote(linuxApkJavaWrapper(javaPath))} > $pendingTools/bin/java || exit 76")
                appendLine("chmod 0755 $pendingTools/bin/* || exit 76")
                APK_ANALYSIS_EXPORTED_COMMANDS.forEach { name ->
                    val launcher = "#!/bin/sh\nexec $APK_ANALYSIS_HOME/bin/$name \"${'$'}@\"\n"
                    appendLine("if [ -x $pendingTools/bin/$name ]; then printf %s ${shellQuote(launcher)} > $pending/$name && chmod 0755 $pending/$name || exit 76; fi")
                }
                val activeLinks = APK_ANALYSIS_EXPORTED_COMMANDS.filter {
                    it != "aapt2" || aapt2ArtifactForAbis() != null
                }
                append(linuxVerifiedGuestActivation(
                    pending,
                    listOf(pendingTools to APK_ANALYSIS_HOME) + activeLinks.map { "$pending/$it" to "/usr/local/bin/$it" },
                    verify = "printf '%s\\n' NEXO_APK_VERIFYING\n" + probeScript() + "\n" + markerScript(marker),
                    marker = marker to "/${LinuxEnvironmentPaths.APK_ANALYSIS_MARKER}",
                ))
            }
            // Once swapping starts, finish the bounded verify/rollback transaction even if the caller is cancelled.
            val result = withContext(NonCancellable) {
                runGuest(script, timeout = 240) { line ->
                    if (line == "NEXO_APK_VERIFYING") onProgress(ApkAnalysisInstallProgress(ApkAnalysisInstallStage.VERIFYING))
                }
            }
            val verifying = result.output.lineSequence().any { it == "NEXO_APK_VERIFYING" } || result.exitCode in 81..87
            val subject = when (result.exitCode) {
                81 -> "Java"
                82 -> "jadx"
                83 -> "apktool"
                84 -> "smali"
                85 -> "baksmali"
                86 -> "APK analysis readiness marker"
                87 -> "aapt2"
                else -> "APK analysis activation"
            }
            AndroidAgentLogger.info("APK analysis transaction distribution=${distribution.wireName} exitCode=${result.exitCode}")
            return result.apkFailure(if (verifying) LinuxInstallFailureKind.PROBE else LinuxInstallFailureKind.SETUP, subject)?.let {
                failed(if (verifying) ApkAnalysisInstallStage.VERIFYING else ApkAnalysisInstallStage.ACTIVATING, it)
            }
        } catch (error: IOException) {
            return failed(ApkAnalysisInstallStage.ACTIVATING, LinuxInstallFailure(
                LinuxInstallFailureKind.SETUP, "APK analysis staging", detail = error.safeLogType(),
            ))
        } finally {
            withContext(NonCancellable) {
                runGuest("""
                    for nexo_backup in $pending/.activate.*; do [ ! -d "${'$'}nexo_backup" ] || exit 0; done
                    rm -rf $pending
                """.trimIndent())
            }
        }
    }

    private fun probeScript(): String = linuxApkAnalysisProbe(
        bin = "/usr/local/bin",
        java = "$APK_ANALYSIS_HOME/bin/java",
        versions = ARTIFACTS.associate { it.id to it.version },
    )

    private fun markerScript(marker: String): String = """
        printf '%s\n' 'profile=${LinuxEnvironmentPaths.APK_ANALYSIS_REVISION}' \
          'jadx=$JADX_VERSION' 'apktool=$APKTOOL_VERSION' 'smali=$SMALI_VERSION' 'baksmali=$SMALI_VERSION' \
          > ${shellQuote(marker)} && chmod 0644 ${shellQuote(marker)} || exit 86
    """.trimIndent()

    private suspend fun runGuest(
        command: String,
        timeout: Long = 90,
        onOutput: (suspend (String) -> Unit)? = null,
    ): InstallerCommandResult = InstallerShellRunner.run(
        command, timeout, distribution.terminalEnvironment, rootfs.absolutePath,
        identity = if (backend == LinuxExecutionBackend.PROOT) "user" else "root",
        onOutput = onOutput,
        linuxBackend = backend,
    )

    companion object {
        private const val PROFILE_ID = "apk-analysis"
        private const val JADX_VERSION = "1.5.7"
        private const val APKTOOL_VERSION = "3.0.3"
        private const val SMALI_VERSION = "3.0.10"
        private const val MAX_JADX_EXTRACTED_BYTES = 128L * 1024L * 1024L
        internal const val MIN_AVAILABLE_BYTES = 768L * 1024L * 1024L

        private val installMutex = Mutex()
        private val GITHUB_PROXY_PREFIXES = listOf(
            "https://gh-proxy.com/",
        )

        val JADX_ARTIFACT = githubReleaseArtifact(
            id = "jadx",
            version = JADX_VERSION,
            fileName = "jadx-$JADX_VERSION.zip",
            repository = "skylot/jadx",
            tag = "v$JADX_VERSION",
            sha256 = "1755e4242ade71a077438723689f404079592ec7764a3a0572f98fef94ebcbf3",
            sizeBytes = 74_766_896L,
        )
        val APKTOOL_ARTIFACT = githubReleaseArtifact(
            id = "apktool",
            version = APKTOOL_VERSION,
            fileName = "apktool_$APKTOOL_VERSION.jar",
            repository = "iBotPeaches/Apktool",
            tag = "v$APKTOOL_VERSION",
            sha256 = "dbf930b076c6b9be08d57c449cacefc3bdd6b71ebd59b3066fc0e1f5b14f9423",
            sizeBytes = 15_478_013L,
        )
        internal val SMALI_ARTIFACT = githubReleaseArtifact(
            id = "smali",
            version = SMALI_VERSION,
            fileName = "smali-$SMALI_VERSION-fat-release.jar",
            repository = "baksmali/smali",
            tag = SMALI_VERSION,
            sha256 = "32fa0e88a6c397b3922201adf5f3e534fbaed5a663c71d0c558c3ddce0af844a",
            sizeBytes = 5_384_623L,
        )
        internal val BAKSMALI_ARTIFACT = githubReleaseArtifact(
            id = "baksmali",
            version = SMALI_VERSION,
            fileName = "baksmali-$SMALI_VERSION-fat-release.jar",
            repository = "baksmali/smali",
            tag = SMALI_VERSION,
            sha256 = "37ae4a41a8886e15c20b8362fa4250f96bbdb55e1a608199ad8b5dff068b588f",
            sizeBytes = 4_447_943L,
        )
        val AAPT2_ARM64_ARTIFACT = githubReleaseArtifact(
            id = "aapt2",
            version = "1.1.0",
            fileName = "aapt2-arm64-v8a",
            repository = "ReVanced/aapt2",
            tag = "v1.1.0",
            sha256 = "7e5ae2e1f62fc24cab14072555ffd0a1a7e1ce27e82cc1008967b835b6d8df5b",
            sizeBytes = 4_693_752L,
        )
        val AAPT2_X86_64_ARTIFACT = githubReleaseArtifact(
            id = "aapt2",
            version = "1.1.0",
            fileName = "aapt2-x86_64",
            repository = "ReVanced/aapt2",
            tag = "v1.1.0",
            sha256 = "46d2244c3c574979ecae452c8a32e0a25ac0184bfe29a3d805821e36401ecdcb",
            sizeBytes = 4_993_552L,
        )
        internal fun aapt2ArtifactForAbis(abis: List<String> = Build.SUPPORTED_ABIS.toList()): VerifiedArtifact? =
            abis.firstNotNullOfOrNull { abi ->
                when (abi) {
                    "arm64-v8a" -> AAPT2_ARM64_ARTIFACT
                    "x86_64" -> AAPT2_X86_64_ARTIFACT
                    else -> null
                }
            }
        internal val ARTIFACTS = listOf(
            JADX_ARTIFACT,
            APKTOOL_ARTIFACT,
            SMALI_ARTIFACT,
            BAKSMALI_ARTIFACT,
        )

        private fun githubReleaseArtifact(
            id: String,
            version: String,
            fileName: String,
            repository: String,
            tag: String,
            sha256: String,
            sizeBytes: Long,
        ): VerifiedArtifact {
            val officialUrl = "https://github.com/$repository/releases/download/$tag/$fileName"
            return VerifiedArtifact(
                id = id,
                version = version,
                fileName = fileName,
                url = officialUrl,
                sha256 = sha256,
                sizeBytes = sizeBytes,
                preferredUrls = GITHUB_PROXY_PREFIXES.map { prefix -> prefix + officialUrl },
            )
        }

        internal val APKTOOL_WRAPPER = """
            #!/bin/sh
            case "${'$'}{1:-}" in
              b|build)
                nexo_has_aapt=0
                for nexo_arg in "${'$'}@"; do
                  case "${'$'}nexo_arg" in
                    -a|--aapt|--aapt=*) nexo_has_aapt=1 ;;
                  esac
                done
                if [ "${'$'}nexo_has_aapt" = 0 ] && [ -x $APK_ANALYSIS_HOME/bin/aapt2 ]; then
                  nexo_cmd="${'$'}1"
                  shift
                  exec $APK_ANALYSIS_HOME/bin/java -jar $APK_ANALYSIS_HOME/lib/apktool.jar "${'$'}nexo_cmd" --aapt $APK_ANALYSIS_HOME/bin/aapt2 "${'$'}@"
                fi
                ;;
            esac
            exec $APK_ANALYSIS_HOME/bin/java -jar $APK_ANALYSIS_HOME/lib/apktool.jar "${'$'}@"
        """.trimIndent() + "\n"

        internal val JADX_WRAPPER = """
            #!/bin/sh
            exec $APK_ANALYSIS_HOME/bin/java -cp $APK_ANALYSIS_HOME/jadx/lib/jadx-$JADX_VERSION-all.jar jadx.cli.JadxCLI "${'$'}@"
        """.trimIndent() + "\n"

        private fun javaJarWrapper(fileName: String): String =
            "#!/bin/sh\nexec $APK_ANALYSIS_HOME/bin/java -jar $APK_ANALYSIS_HOME/lib/$fileName \"${'$'}@\"\n"
    }
}

/** Prefer system Java, but reuse a healthy Nexo Java when it is the only usable runtime. */
internal fun linuxApkJavaSelection(candidates: List<String> = APK_ANALYSIS_JAVA_CANDIDATES): String = buildString {
    appendLine("export LANG=C.UTF-8 LC_ALL=C.UTF-8")
    for (java in candidates) {
        appendLine("if (\n${linuxApkJavaProbe(java)}\n) >/dev/null 2>&1; then")
        appendLine("  printf '%s\\n' ${shellQuote(java)}; exit 0")
        appendLine("fi")
    }
    appendLine("exit 81")
}

internal fun linuxApkJavaWrapper(java: String): String =
    "#!/bin/sh\nexec ${shellQuote(java)} \"${'$'}@\"\n"

internal fun linuxApkJavaProbe(java: String = APK_ANALYSIS_SYSTEM_JAVA): String = """
    nexo_java=$(${shellQuote(java)} -version 2>&1) || { printf '%s\n' "${'$'}nexo_java"; exit 81; }
    nexo_java_version=$(printf '%s\n' "${'$'}nexo_java" | awk -F '"' '/^(openjdk|java) version "/ {print ${'$'}2; exit}')
    nexo_java_major=${'$'}{nexo_java_version%%.*}
    [ "${'$'}nexo_java_major" -ge 11 ] 2>/dev/null || { printf 'Java 11+ required: %s\n' "${'$'}nexo_java"; exit 81; }
    printf 'NEXO_VERSION=java: %s\n' "${'$'}nexo_java_version"
""".trimIndent()

internal fun linuxApkAnalysisProbe(bin: String, java: String, versions: Map<String, String>): String = buildString {
    appendLine("export LANG=C.UTF-8 LC_ALL=C.UTF-8")
    appendLine(linuxApkJavaProbe(java))
    APK_ANALYSIS_COMMANDS.forEachIndexed { index, name ->
        val version = versions.getValue(name)
        val prefix = if (name == "smali" || name == "baksmali") "$name $version" else version
        val failure = 82 + index
        appendLine("nexo_output=$(${shellQuote("$bin/$name")} --version 2>&1) || { printf '%s\\n' \"${'$'}nexo_output\"; exit $failure; }")
        // Select an exact release line; warning banners and another version must not certify this bundle.
        appendLine("nexo_version=$(printf '%s\\n' \"${'$'}nexo_output\" | awk -v expected=${shellQuote(prefix)} '${'$'}0 == expected || index(${'$'}0, expected \" (\") == 1 { print; exit }')")
        appendLine("[ -n \"${'$'}nexo_version\" ] || { printf 'Unexpected %s version: %s\\n' ${shellQuote(name)} \"${'$'}nexo_output\"; exit $failure; }")
        appendLine("printf 'NEXO_VERSION=%s: %s\\n' ${shellQuote(name)} ${shellQuote(version)}")
    }
    appendLine("nexo_aapt2_out=$(${shellQuote("$bin/aapt2")} version 2>&1) || { printf '%s\\n' \"${'$'}nexo_aapt2_out\"; exit 87; }")
    appendLine("printf '%s\\n' \"${'$'}nexo_aapt2_out\" | grep -Fq 'aapt' || { printf 'Unexpected aapt2 version: %s\\n' \"${'$'}nexo_aapt2_out\"; exit 87; }")
    appendLine("printf 'NEXO_VERSION=aapt2: %s\\n' \"${'$'}nexo_aapt2_out\"")
}.trimEnd()
