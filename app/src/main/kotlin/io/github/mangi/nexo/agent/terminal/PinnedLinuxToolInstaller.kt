package io.github.mangi.nexo.agent.terminal

import android.content.Context
import android.os.Build
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class ManagedLinuxTool {
    UV,
    NODE,
    GO,
    RUST,
    JDK,
    MAVEN,
    GRADLE,
}

internal class PinnedLinuxToolInstaller(
    private val context: Context,
) {
    private val downloader = VerifiedArtifactDownloader()

    suspend fun install(
        tool: ManagedLinuxTool,
        distribution: LinuxDistribution,
        rootfs: File,
        offlineOnly: Boolean = false,
        backend: LinuxExecutionBackend = LinuxEnvironmentPaths.backendOf(rootfs.absolutePath),
        onStage: suspend (PackageProfileInstallStage) -> Unit = {},
        onProgress: suspend (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Boolean {
        val artifact = PinnedLinuxToolArtifacts.artifactFor(
            tool = tool,
            distribution = distribution,
            abis = Build.SUPPORTED_ABIS.toList(),
        )?.let { LinuxSourceSettings.resolveArtifact(context, distribution, it, when(tool) {
            ManagedLinuxTool.UV -> LinuxSourceSettings.UV; ManagedLinuxTool.NODE -> LinuxSourceSettings.NODE
            ManagedLinuxTool.GO -> LinuxSourceSettings.GO; ManagedLinuxTool.RUST -> LinuxSourceSettings.RUST_DIST; ManagedLinuxTool.JDK -> LinuxSourceSettings.JDK
            ManagedLinuxTool.MAVEN -> LinuxSourceSettings.MAVEN; ManagedLinuxTool.GRADLE -> LinuxSourceSettings.GRADLE
        }) } ?: return false
        LinuxOfflinePackageStore.prepareStoreLayout(context)
        val archive = LinuxOfflinePackageStore.toolFile(context, artifact)
        return try {
            if (downloader.verify(artifact, archive)) {
                onProgress(artifact.sizeBytes, artifact.sizeBytes)
            } else if (offlineOnly) {
                return false
            } else {
                onProgress(0, artifact.sizeBytes)
                if (!downloader.download(artifact, archive,
                        onVerifying = { onStage(PackageProfileInstallStage.CHECKSUM) }, onProgress = onProgress)) return false
            }
            coroutineContext.ensureActive()
            onStage(PackageProfileInstallStage.INSTALLING)
            val activated = activate(tool, distribution, artifact, archive, rootfs, backend, onStage)
            if (activated && backend == LinuxExecutionBackend.CHROOT) {
                UbuntuEnvironmentInstaller.normalizeSharedRootfsOwnership(context, rootfs)
            }
            activated
        } catch (error: java.io.IOException) {
            if (tool == ManagedLinuxTool.RUST) throw error
            false
        } catch (error: IllegalArgumentException) {
            if (tool == ManagedLinuxTool.RUST) throw java.io.IOException(error.message, error)
            false
        }
    }

    private suspend fun activate(
        tool: ManagedLinuxTool,
        distribution: LinuxDistribution,
        artifact: VerifiedArtifact,
        archive: File,
        rootfs: File,
        backend: LinuxExecutionBackend,
        onStage: suspend (PackageProfileInstallStage) -> Unit,
    ): Boolean {
        if (tool == ManagedLinuxTool.RUST) return activateRust(distribution, artifact, archive, rootfs, backend, onStage)
        if (tool != ManagedLinuxTool.UV && tool != ManagedLinuxTool.NODE) {
            return activateSdk(tool, distribution, artifact, archive, rootfs, backend)
        }
        if (backend == LinuxExecutionBackend.PROOT) {
            return activateRootless(tool, artifact, archive, rootfs)
        }
        val command = when (tool) {
            ManagedLinuxTool.UV -> uvActivationCommand(artifact, archive, rootfs)
            ManagedLinuxTool.NODE -> nodeActivationCommand(artifact, archive, rootfs)
            else -> return false
        }
        val result = InstallerShellRunner.run(
            command = command,
            timeoutSeconds = 180,
            environment = TerminalEnvironment.ANDROID,
        )
        AndroidAgentLogger.info(
            "Managed Linux tool action=activate tool=${tool.name.lowercase()} version=${artifact.version} " +
                "outcome=${if (result.exitCode == 0) "succeeded" else "failed"} " +
                "exitCode=${result.exitCode} outputChars=${result.output.length}",
        )
        return result.exitCode == 0
    }

    private suspend fun activateRootless(tool: ManagedLinuxTool, artifact: VerifiedArtifact, archive: File, rootfs: File): Boolean {
        val installVersion = artifact.version + "-" + java.util.UUID.randomUUID()
        val name = tool.name.lowercase()
        val versions = File(rootfs, "opt/nexo/$name")
        val target = File(versions, installVersion)
        val staging = File(rootfs, "opt/nexo/$name.installing-$installVersion")
        try {
            if (staging.exists() && !RootlessLinuxInstaller.deleteTreeNoFollow(staging)) return false
            RootlessLinuxInstaller.extract(archive, staging, xz = tool == ManagedLinuxTool.NODE, stripComponents = 1)
            require(versions.mkdirs() || versions.isDirectory)
            if (!staging.renameTo(target)) return false
            val localBin = File(rootfs, "usr/local/bin").apply { mkdirs() }
            when (tool) {
                ManagedLinuxTool.UV -> listOf("uv", "uvx").forEach { command ->
                    val temporary = File(localBin, "$command.$installVersion.tmp")
                    temporary.writeText(uvWrapper(installVersion, command)); require(temporary.setExecutable(true, false))
                    java.nio.file.Files.move(temporary.toPath(), File(localBin, command).toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
                ManagedLinuxTool.GO, ManagedLinuxTool.RUST, ManagedLinuxTool.JDK, ManagedLinuxTool.MAVEN, ManagedLinuxTool.GRADLE -> return false
                ManagedLinuxTool.NODE -> listOf("node", "npm", "npx").forEach { command ->
                    val link = File(localBin, command).toPath()
                    val temporaryLink = File(localBin, "$command.$installVersion.tmp").toPath()
                    java.nio.file.Files.createSymbolicLink(temporaryLink, java.nio.file.Paths.get("../../../opt/nexo/node/${installVersion}/bin/$command"))
                    java.nio.file.Files.move(temporaryLink, link, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
            }
            return true
        } finally {
            if (staging.exists()) RootlessLinuxInstaller.deleteTreeNoFollow(staging)
        }
    }

    private suspend fun activateSdk(
        tool: ManagedLinuxTool,
        distribution: LinuxDistribution,
        artifact: VerifiedArtifact,
        archive: File,
        rootfs: File,
        backend: LinuxExecutionBackend,
    ): Boolean {
        val name = tool.name.lowercase()
        val installVersion = artifact.version + "-" + java.util.UUID.randomUUID()
        val staging = File(rootfs, "opt/nexo/$name.installing-$installVersion")
        val guestTarget = "/opt/nexo/$name/$installVersion"
        val guestStaging = "/opt/nexo/$name.installing-$installVersion"
        if(backend == LinuxExecutionBackend.PROOT) {
            if(staging.exists() && !RootlessLinuxInstaller.deleteTreeNoFollow(staging)) return false
            if(tool == ManagedLinuxTool.GRADLE) LinuxSdkZipExtractor.extract(archive, staging)
            else RootlessLinuxInstaller.extract(archive, staging, xz = false, stripComponents = 1)
        } else {
            val extract = InstallerShellRunner.run("""
                ${AndroidBusyBox.discoveryScript()}
                [ -n "${'$'}nexo_busybox" ] || exit 127
                "${'$'}nexo_busybox" rm -rf ${shellQuote(staging.absolutePath)}
                "${'$'}nexo_busybox" mkdir -p ${shellQuote(staging.absolutePath)} || exit 66
                ${if(tool == ManagedLinuxTool.GRADLE) "\"${'$'}nexo_busybox\" unzip -q ${shellQuote(archive.absolutePath)} -d ${shellQuote(staging.absolutePath + ".zip")} && \"${'$'}nexo_busybox\" mv ${shellQuote(staging.absolutePath + ".zip/gradle-" + artifact.version)}/* ${shellQuote(staging.absolutePath)} && \"${'$'}nexo_busybox\" rm -rf ${shellQuote(staging.absolutePath + ".zip")} || exit 67" else "\"${'$'}nexo_busybox\" tar -xzf ${shellQuote(archive.absolutePath)} -C ${shellQuote(staging.absolutePath)} --strip-components=1 || exit 67"}
            """.trimIndent(), 180, TerminalEnvironment.ANDROID)
            if(extract.exitCode != 0) return false
        }
        val binaries = when(tool) {
            ManagedLinuxTool.GO -> listOf("go", "gofmt")
            ManagedLinuxTool.JDK -> listOf("java", "javac", "jar", "javadoc", "jshell", "jlink", "jpackage")
            ManagedLinuxTool.MAVEN -> listOf("mvn", "mvnDebug")
            ManagedLinuxTool.GRADLE -> listOf("gradle")
            else -> return false
        }
        val installCommand = "mkdir -p /opt/nexo/$name && mv $guestStaging $guestTarget || exit 70"
        val testCommand = when(tool) { ManagedLinuxTool.GO -> "$guestTarget/bin/go version"; ManagedLinuxTool.MAVEN -> javaBuildEnvironment() + "\n$guestTarget/bin/mvn --version"; ManagedLinuxTool.GRADLE -> javaBuildEnvironment() + "\n$guestTarget/bin/gradle --version --no-daemon"; else -> managedJavaEnvironment() + "\n$guestTarget/bin/java --version && $guestTarget/bin/javac --version" }
        val wrappers = binaries.joinToString("\n") { command ->
            val env = when(tool) {
                ManagedLinuxTool.GO -> "export GOROOT=$guestTarget\n"
                ManagedLinuxTool.JDK -> "export JAVA_HOME=$guestTarget\n" + managedJavaEnvironment() + "\n"
                ManagedLinuxTool.MAVEN, ManagedLinuxTool.GRADLE -> javaBuildEnvironment() + "\n"
                else -> ""
            }
            "printf %s ${shellQuote("#!/bin/sh\n" + env + "exec $guestTarget/bin/$command \"${'$'}@\"\n")} > /usr/local/bin/$command.$installVersion.tmp && chmod 0755 /usr/local/bin/$command.$installVersion.tmp && mv -f /usr/local/bin/$command.$installVersion.tmp /usr/local/bin/$command || exit 71"
        }
        val environment = distribution.terminalEnvironment
        val guestIdentity = if (backend == LinuxExecutionBackend.PROOT) "user" else "root"
        val verified = InstallerShellRunner.run("$installCommand\nchmod 0755 ${binaries.joinToString(" ") { "$guestTarget/bin/$it" }} || exit 71\n$testCommand || exit 72", 300, environment, rootfs.absolutePath, identity = guestIdentity, linuxBackend = backend)
        if(verified.exitCode != 0 || !verified.output.contains(artifact.version.substringBeforeLast(".0.3"))) return false
        val activated = InstallerShellRunner.run("mkdir -p /usr/local/bin\n$wrappers\nrm -rf $guestStaging", 60, environment, rootfs.absolutePath, identity = guestIdentity, linuxBackend = backend)
        return activated.exitCode == 0
    }

    private suspend fun activateRust(
        distribution: LinuxDistribution,
        artifact: VerifiedArtifact,
        archive: File,
        rootfs: File,
        backend: LinuxExecutionBackend,
        onStage: suspend (PackageProfileInstallStage) -> Unit,
    ): Boolean {
        val id = artifact.version + "-" + java.util.UUID.randomUUID()
        val staging = "/opt/nexo/rust.installing-$id"
        val packed = "$staging/rust.tar.xz"
        val source = "$staging/source"
        val target = "/opt/nexo/rust/$id"
        val hostArchive = File(rootfs, packed.removePrefix("/"))
        suspend fun guest(command: String, seconds: Long) = InstallerShellRunner.run(
            command, seconds, distribution.terminalEnvironment, rootfs.absolutePath,
            identity = if (backend == LinuxExecutionBackend.PROOT) "user" else "root",
            linuxBackend = backend,
        )
        fun requireSuccess(result: InstallerCommandResult, step: String) {
            if (result.exitCode != 0) throw java.io.IOException(
                "Rust $step (${result.exitCode}): " + linuxPackageFailureReason(result),
            )
        }
        try {
            requireSuccess(guest("mkdir -p $source /opt/nexo/rust /usr/local/bin", 30), "staging")
            if (backend == LinuxExecutionBackend.PROOT) {
                archive.copyTo(hostArchive, overwrite = true)
            } else {
                requireSuccess(InstallerShellRunner.run("""
                    ${AndroidBusyBox.discoveryScript()}
                    [ -n "${'$'}nexo_busybox" ] || exit 127
                    "${'$'}nexo_busybox" cp ${shellQuote(archive.absolutePath)} ${shellQuote(hostArchive.absolutePath)}
                """.trimIndent(), 300, TerminalEnvironment.ANDROID, identity = "root"), "staging")
            }
            requireSuccess(guest(linuxRustInstallScript(packed, source, target), 1800), "extract/install")
            onStage(PackageProfileInstallStage.VERIFYING)
            val wrappers = RUST_COMMANDS.joinToString("\n") { command ->
                "printf %s ${shellQuote(linuxRustWrapper(target, command))} > $staging/$command && chmod 0755 $staging/$command || exit 71"
            }
            val profile = LinuxCapabilityCatalog.RUST
            val marker = "$staging/readiness"
            val profileProbe = linuxProfileProbeScript(profile, distribution, writeMarker = true, markerPath = marker)
            val activate = linuxVerifiedGuestActivation(
                staging, RUST_COMMANDS.map { "$staging/$it" to "/usr/local/bin/$it" },
                verify = linuxRustProbe("/usr/local/bin", artifact.version, staging) + "(\n$profileProbe\n)",
                marker = marker to "/${profile.markerName}",
            )
            coroutineContext.ensureActive()
            val activated = withContext(NonCancellable) { guest("$wrappers\n$activate", 300) }
            requireSuccess(activated, "verification/activation")
            return true
        } finally {
            withContext(NonCancellable) {
                guest("""
                    for nexo_backup in $staging/.activate.*; do [ ! -d "${'$'}nexo_backup" ] || exit 0; done
                    for nexo_cmd in ${RUST_COMMANDS.joinToString(" ")}; do
                      if grep -Fq ${shellQuote("$target/bin/")} "/usr/local/bin/${'$'}nexo_cmd" 2>/dev/null; then
                        nexo_active=1
                      fi
                    done
                    if [ "${'$'}{nexo_active:-0}" = 0 ]; then rm -rf $target; fi
                    rm -rf $staging
                """.trimIndent(), 120)
            }
        }
    }

    private fun managedJavaEnvironment(): String = """
        if [ -z "${'$'}{JAVA_TOOL_OPTIONS:-}" ]; then
          export JAVA_TOOL_OPTIONS='-Xmx768m -Xms32m -XX:MaxMetaspaceSize=256m -XX:+UseSerialGC -XX:ActiveProcessorCount=2 -XX:ReservedCodeCacheSize=128m'
        fi
    """.trimIndent()

    private fun javaBuildEnvironment(): String = """
        nexo_java_home=${'$'}(sed -n 's/^export JAVA_HOME=//p' /usr/local/bin/java 2>/dev/null | head -n 1)
        if [ -z "${'$'}nexo_java_home" ]; then
          nexo_javac=${'$'}(command -v javac) || exit 73
          nexo_java_home=${'$'}(dirname "${'$'}(dirname "${'$'}(readlink -f "${'$'}nexo_javac")")")
        fi
        [ -x "${'$'}nexo_java_home/bin/java" ] || exit 73
        export JAVA_HOME="${'$'}nexo_java_home"
    """.trimIndent() + "\n" + managedJavaEnvironment()

    private fun uvActivationCommand(
        artifact: VerifiedArtifact,
        archive: File,
        rootfs: File,
    ): String {
        val installVersion = artifact.version + "-" + java.util.UUID.randomUUID()
        val target = File(rootfs, "opt/nexo/uv/${installVersion}")
        val staging = File(rootfs, "opt/nexo/uv.installing-$installVersion")
        val versionsRoot = target.parentFile!!
        val uvWrapper = uvWrapper(installVersion, "uv")
        val uvxWrapper = uvWrapper(installVersion, "uvx")
        val uvPath = File(rootfs, "usr/local/bin/uv")
        val uvxPath = File(rootfs, "usr/local/bin/uvx")
        return """
            ${AndroidBusyBox.discoveryScript()}
            [ -n "${'$'}nexo_busybox" ] || exit 127
            nexo_archive=${shellQuote(archive.absolutePath)}
            nexo_staging=${shellQuote(staging.absolutePath)}
            nexo_target=${shellQuote(target.absolutePath)}
            "${'$'}nexo_busybox" rm -rf "${'$'}nexo_staging"
            "${'$'}nexo_busybox" mkdir -p "${'$'}nexo_staging" || exit 66
            "${'$'}nexo_busybox" tar -xzf "${'$'}nexo_archive" -C "${'$'}nexo_staging" --strip-components=1 || exit 67
            "${'$'}nexo_busybox" mkdir -p ${shellQuote(versionsRoot.parentFile!!.absolutePath)} ${shellQuote(File(rootfs, "usr/local/bin").absolutePath)} || exit 66
            "${'$'}nexo_busybox" mkdir -p ${shellQuote(versionsRoot.absolutePath)} || exit 66
            "${'$'}nexo_busybox" mv "${'$'}nexo_staging" "${'$'}nexo_target" || exit 69
            "${'$'}nexo_busybox" chmod 0755 "${'$'}nexo_target/uv" "${'$'}nexo_target/uvx" || exit 70
            printf %s ${shellQuote(uvWrapper)} > ${shellQuote(uvPath.absolutePath + "." + installVersion + ".tmp")} || exit 71
            printf %s ${shellQuote(uvxWrapper)} > ${shellQuote(uvxPath.absolutePath + "." + installVersion + ".tmp")} || exit 71
            "${'$'}nexo_busybox" chmod 0755 ${shellQuote(uvPath.absolutePath + "." + installVersion + ".tmp")} ${shellQuote(uvxPath.absolutePath + "." + installVersion + ".tmp")} || exit 71
            "${'$'}nexo_busybox" mv -f ${shellQuote(uvPath.absolutePath + "." + installVersion + ".tmp")} ${shellQuote(uvPath.absolutePath)} || exit 71
            "${'$'}nexo_busybox" mv -f ${shellQuote(uvxPath.absolutePath + "." + installVersion + ".tmp")} ${shellQuote(uvxPath.absolutePath)} || exit 71
        """.trimIndent()
    }

    private fun uvWrapper(version: String, command: String): String = """
        #!/bin/sh
        export UV_PYTHON_INSTALL_DIR=/opt/nexo/python
        export UV_PYTHON_BIN_DIR=/usr/local/bin
        export UV_PYTHON_INSTALL_BIN=1
        export UV_TOOL_DIR=/opt/nexo/uv-tools
        export UV_TOOL_BIN_DIR=/usr/local/bin
        exec /opt/nexo/uv/$version/$command "${'$'}@"
    """.trimIndent() + "\n"

    private fun nodeActivationCommand(
        artifact: VerifiedArtifact,
        archive: File,
        rootfs: File,
    ): String {
        val installVersion = artifact.version + "-" + java.util.UUID.randomUUID()
        val target = File(rootfs, "opt/nexo/node/${installVersion}")
        val staging = File(rootfs, "opt/nexo/node.installing-$installVersion")
        val versionsRoot = target.parentFile!!
        val localBin = File(rootfs, "usr/local/bin")
        return """
            ${AndroidBusyBox.discoveryScript()}
            [ -n "${'$'}nexo_busybox" ] || exit 127
            nexo_archive=${shellQuote(archive.absolutePath)}
            nexo_staging=${shellQuote(staging.absolutePath)}
            nexo_target=${shellQuote(target.absolutePath)}
            "${'$'}nexo_busybox" rm -rf "${'$'}nexo_staging"
            "${'$'}nexo_busybox" mkdir -p "${'$'}nexo_staging" || exit 66
            "${'$'}nexo_busybox" tar -xJf "${'$'}nexo_archive" -C "${'$'}nexo_staging" --strip-components=1 || exit 67
            "${'$'}nexo_busybox" mkdir -p ${shellQuote(versionsRoot.parentFile!!.absolutePath)} ${shellQuote(localBin.absolutePath)} || exit 66
            "${'$'}nexo_busybox" mkdir -p ${shellQuote(versionsRoot.absolutePath)} || exit 66
            "${'$'}nexo_busybox" mv "${'$'}nexo_staging" "${'$'}nexo_target" || exit 69
            "${'$'}nexo_busybox" ln -sfn ${shellQuote("/opt/nexo/node/${installVersion}/bin/node")} ${shellQuote(File(localBin, "node." + installVersion + ".tmp").absolutePath)} || exit 71
            "${'$'}nexo_busybox" mv -f ${shellQuote(File(localBin, "node." + installVersion + ".tmp").absolutePath)} ${shellQuote(File(localBin, "node").absolutePath)} || exit 71
            "${'$'}nexo_busybox" ln -sfn ${shellQuote("/opt/nexo/node/${installVersion}/bin/npm")} ${shellQuote(File(localBin, "npm." + installVersion + ".tmp").absolutePath)} || exit 71
            "${'$'}nexo_busybox" mv -f ${shellQuote(File(localBin, "npm." + installVersion + ".tmp").absolutePath)} ${shellQuote(File(localBin, "npm").absolutePath)} || exit 71
            "${'$'}nexo_busybox" ln -sfn ${shellQuote("/opt/nexo/node/${installVersion}/bin/npx")} ${shellQuote(File(localBin, "npx." + installVersion + ".tmp").absolutePath)} || exit 71
            "${'$'}nexo_busybox" mv -f ${shellQuote(File(localBin, "npx." + installVersion + ".tmp").absolutePath)} ${shellQuote(File(localBin, "npx").absolutePath)} || exit 71
        """.trimIndent()
    }
}

private val RUST_COMMANDS = listOf("rustc", "cargo", "rustdoc")

internal fun linuxRustInstallScript(archive: String, source: String, target: String): String = """
    set -e
    tar -xJf ${shellQuote(archive)} --strip-components=1 -C ${shellQuote(source)}
    rm -f ${shellQuote(archive)}
    cd ${shellQuote(source)}
    bash ./install.sh --prefix=${shellQuote(target)} --without=rust-docs --disable-ldconfig
""".trimIndent()

internal fun linuxRustWrapper(target: String, command: String): String = """
    #!/bin/sh
    export CARGO_HOME="${'$'}{CARGO_HOME:-/opt/nexo/cargo}"
    export PATH=$target/bin:${'$'}PATH
    exec $target/bin/$command "${'$'}@"
""".trimIndent() + "\n"

/** Check the installed system compiler, headers, build tools and linker without updating package indexes. */
internal fun linuxRustLinkerProbe(): String = """
    set -e
    command -v pkg-config >/dev/null 2>&1
    command -v make >/dev/null 2>&1
    command -v ld >/dev/null 2>&1
    nexo_c_tmp=$(mktemp -d /tmp/nexo-rust-linker.XXXXXX)
    trap 'rm -rf "${'$'}nexo_c_tmp"' EXIT
    printf '%s\n' '#include <stdio.h>' 'int main(void) { return puts("Nexo") < 0; }' > "${'$'}nexo_c_tmp/main.c"
    cc "${'$'}nexo_c_tmp/main.c" -o "${'$'}nexo_c_tmp/main"
    "${'$'}nexo_c_tmp/main" >/dev/null
""".trimIndent()

/** Exercise rustc, Cargo build, stdlib, native linker and loader offline without network I/O. */
internal fun linuxRustProbe(bin: String, version: String, scratch: String): String = buildString {
    RUST_COMMANDS.forEach { name ->
        appendLine("nexo_version=$(${shellQuote("$bin/$name")} --version 2>&1) || { printf '%s\\n' \"${'$'}nexo_version\"; exit 72; }")
        appendLine("case \"${'$'}nexo_version\" in ${shellQuote("$name $version")} | ${shellQuote("$name $version ")}*) ;; *) printf 'Unexpected %s version: %s\\n' ${shellQuote(name)} \"${'$'}nexo_version\"; exit 72;; esac")
    }
    appendLine("printf '%s\\n' 'fn main() {}' > ${shellQuote("$scratch/smoke.rs")}")
    appendLine("${shellQuote("$bin/rustc")} ${shellQuote("$scratch/smoke.rs")} -o ${shellQuote("$scratch/smoke")} || exit 72")
    appendLine("${shellQuote("$scratch/smoke")} || exit 72")
    val cargoDir = "$scratch/cargo_smoke"
    appendLine("mkdir -p ${shellQuote("$cargoDir/src")} || exit 72")
    appendLine("printf '%s\\n' '[package]' 'name = \"nexo_smoke\"' 'version = \"0.1.0\"' 'edition = \"2021\"' > ${shellQuote("$cargoDir/Cargo.toml")}")
    appendLine("printf '%s\\n' 'fn main() { println!(\"nexo_cargo_ok\"); }' > ${shellQuote("$cargoDir/src/main.rs")}")
    appendLine("${shellQuote("$bin/cargo")} build --offline --quiet --manifest-path ${shellQuote("$cargoDir/Cargo.toml")} || exit 72")
    appendLine("nexo_cargo_out=$(${shellQuote("$cargoDir/target/debug/nexo_smoke")}) || exit 72")
    appendLine("[ \"${'$'}nexo_cargo_out\" = 'nexo_cargo_ok' ] || exit 72")
}

internal object PinnedLinuxToolArtifacts {
    private const val UV_VERSION = "0.13.10"
    private const val NODE_VERSION = "26.13.1"
    private const val GITHUB_PROXY_PREFIX = "https://gh-proxy.com/"

    fun artifactFor(
        tool: ManagedLinuxTool,
        distribution: LinuxDistribution,
        abis: List<String>,
    ): VerifiedArtifact? = when (tool) {
        ManagedLinuxTool.UV -> uvArtifact(distribution, abis)
        ManagedLinuxTool.NODE -> nodeArtifact(distribution, abis)
        ManagedLinuxTool.GO, ManagedLinuxTool.RUST, ManagedLinuxTool.JDK, ManagedLinuxTool.MAVEN, ManagedLinuxTool.GRADLE -> LinuxSdkArtifacts.artifactFor(tool, distribution, abis)
    }

    private fun uvArtifact(
        distribution: LinuxDistribution,
        abis: List<String>,
    ): VerifiedArtifact? {
        val libc = "gnu"
        return abis.firstNotNullOfOrNull { abi ->
            when (abi) {
                "arm64-v8a" -> uvArtifact(
                    architecture = "aarch64",
                    libc = libc,
                    sha256 = "14590f644805a6234ffe071154340669e38137f38e60aa9629690119704107d2",
                    sizeBytes = 16_275_135L,
                )
                "x86_64" -> uvArtifact(
                    architecture = "x86_64",
                    libc = libc,
                    sha256 = "bf65ac1a0af10f92c522d91ac096c7c0a39657647b155577e7836c2cbbb4526c",
                    sizeBytes = 17_113_138L,
                )
                else -> null
            }
        }
    }

    private fun uvArtifact(
        architecture: String,
        libc: String,
        sha256: String,
        sizeBytes: Long,
    ): VerifiedArtifact {
        val fileName = "uv-$architecture-unknown-linux-$libc.tar.gz"
        val officialUrl = "https://github.com/astral-sh/uv/releases/download/$UV_VERSION/$fileName"
        return VerifiedArtifact(
            id = "uv-$architecture-$libc",
            version = UV_VERSION,
            fileName = fileName,
            url = officialUrl,
            sha256 = sha256,
            sizeBytes = sizeBytes,
            preferredUrls = listOf(GITHUB_PROXY_PREFIX + officialUrl),
        )
    }

    @Suppress("DEPRECATION")
    private fun nodeArtifact(
        distribution: LinuxDistribution,
        abis: List<String>,
    ): VerifiedArtifact? {
        if (distribution != LinuxDistribution.UBUNTU && distribution != LinuxDistribution.DEBIAN) return null
        return abis.firstNotNullOfOrNull { abi ->
            when (abi) {
                "arm64-v8a" -> nodeArtifact(
                    architecture = "arm64",
                    sha256 = "89e1853138db51e8b82d3e98ba9c0d3f2956a28e5e55ea1b7e12d25aae92d5dd",
                    sizeBytes = 33_053_848L,
                )
                "x86_64" -> nodeArtifact(
                    architecture = "x64",
                    sha256 = "5c063e46bab0fbc1c17cc445d7ff129cbdcd0471be6ed83b6ab864f8143bc864",
                    sizeBytes = 34_093_052L,
                )
                else -> null
            }
        }
    }

    private fun nodeArtifact(
        architecture: String,
        sha256: String,
        sizeBytes: Long,
    ): VerifiedArtifact {
        val fileName = "node-v$NODE_VERSION-linux-$architecture.tar.xz"
        return VerifiedArtifact(
            id = "node-$architecture",
            version = NODE_VERSION,
            fileName = fileName,
            url = "https://nodejs.org/download/release/v$NODE_VERSION/$fileName",
            sha256 = sha256,
            sizeBytes = sizeBytes,
            preferredUrls = listOf("https://cdn.npmmirror.com/binaries/node/v$NODE_VERSION/$fileName"),
        )
    }
}
