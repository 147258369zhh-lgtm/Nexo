package io.github.mangi.nexo.agent.terminal

import android.content.Context
import android.os.Build
import java.io.File
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Isolated CLI only. No Android server, process attachment or permission changes. */
object LinuxFridaClientProbe {
    const val PROFILE_ID = "frida_client"
    const val VERSION = "17.27.5"
    private const val INSTALL_ROOT = "/opt/nexo/frida-client"
    private const val PIP_WHEEL = "pip-25.3-py3-none-any.whl"

    // PyPI release wheels; fetch via Android networking and pass only verified files into the guest.
    private val wheels = listOf(
        VerifiedArtifact("frida", "17.27.5", "frida-17.27.5-cp37-abi3-manylinux1_x86_64.whl",
            "https://files.pythonhosted.org/packages/42/3b/fe7ab389cb7ac16400d58142c19648f35799121b347ede9ba5c79474f658/frida-17.27.5-cp37-abi3-manylinux1_x86_64.whl",
            "1fb0562cae8fa3e9231ba470391caf342b9eab86b37f9d35e69ba65b5837d8f1", 52_879_184L),
        VerifiedArtifact("frida", "17.27.5", "frida-17.27.5-cp37-abi3-manylinux2014_aarch64.whl",
            "https://files.pythonhosted.org/packages/33/c6/e513fbcd65edd1c1cf6800be9ac4198592e54af52aa32cf465097cca9d07/frida-17.27.5-cp37-abi3-manylinux2014_aarch64.whl",
            "cc90a16460da50f5d953f7869b64e693ca2174bfa5f1ad7e7784ac268be10e86", 38_554_743L),
        VerifiedArtifact("frida-tools", "14.13.2", "frida_tools-14.13.2-py3-none-any.whl",
            "https://files.pythonhosted.org/packages/8d/06/bec2d4c51fbe3c2770f2fb68411368815fa0e8bb30173759d189bb6a0c36/frida_tools-14.13.2-py3-none-any.whl",
            "98c43665a08702c2d100bd942ab0356602481f99767fe9fa398aa423f5814db6", 4_658_315L),
        VerifiedArtifact("colorama", "0.4.6", "colorama-0.4.6-py2.py3-none-any.whl",
            "https://files.pythonhosted.org/packages/d1/d6/3965ed04c63042e047cb6a3e6ed1a63a35087b6a609aa3a15ed8ac56c221/colorama-0.4.6-py2.py3-none-any.whl",
            "4f1d9991f5acc0ca119f9d443620b77f9d6b33703e51011c16baf57afb285fc6", 25_335L),
        VerifiedArtifact("prompt-toolkit", "3.0.52", "prompt_toolkit-3.0.52-py3-none-any.whl",
            "https://files.pythonhosted.org/packages/84/03/0d3ce49e2505ae70cf43bc5bb3033955d2fc9f932163e84dc0779cc47f48/prompt_toolkit-3.0.52-py3-none-any.whl",
            "9aac639a3bbd33284347de5ad8d68ecc044b91a762dc39b7c21095fcd6a19955", 391_431L),
        VerifiedArtifact("Pygments", "2.20.0", "pygments-2.20.0-py3-none-any.whl",
            "https://files.pythonhosted.org/packages/f4/7e/a72dd26f3b0f4f2bf1dd8923c85f7ceb43172af56d63c7383eb62b332364/pygments-2.20.0-py3-none-any.whl",
            "81a9e26dd42fd28a23a2d169d86d7ac03b46e2f8b59ed4698fb4785f946d0176", 1_231_151L),
        VerifiedArtifact("websockets", "13.1", "websockets-13.1-py3-none-any.whl",
            "https://files.pythonhosted.org/packages/56/27/96a5cd2626d11c8280656c6c71d8ab50fe006490ef9971ccd154e0c42cd2/websockets-13.1-py3-none-any.whl",
            "a9a396a6ad26130cdae92ae10c36af09d9bfe6cafe69670fd3b6da9b07b4044f", 152_134L),
        VerifiedArtifact("wcwidth", "0.2.13", "wcwidth-0.2.13-py2.py3-none-any.whl",
            "https://files.pythonhosted.org/packages/fd/84/fd2ba7aafacbad3c4201d395674fc6348826569da3c0937e75505ead3528/wcwidth-0.2.13-py2.py3-none-any.whl",
            "3da69048e4540d84af32131829ff948f1e022c1c6bdb8d6102117aac784f6859", 34_166L),
        VerifiedArtifact("pip", "25.3", "pip-25.3-py3-none-any.whl",
            "https://files.pythonhosted.org/packages/44/3c/d717024885424591d5376220b5e836c2d5293ce2011523c9de23ff7bf068/pip-25.3-py3-none-any.whl",
            "9655943313a94722b7774661c21049070f6bbb0a1516bf02f7c8d5d9201514cd", 1_778_622L),
    )

    fun artifacts(abi: String): List<VerifiedArtifact> = when (abi) {
        "arm64-v8a", "x86_64" -> wheels.filter { it.id != "frida" ||
            it.fileName.endsWith(if (abi == "arm64-v8a") "_aarch64.whl" else "_x86_64.whl") }
        else -> emptyList()
    }

    @Suppress("DEPRECATION")
    fun supports(distribution: LinuxDistribution, abis: List<String> = Build.SUPPORTED_ABIS.toList()): Boolean =
        (distribution == LinuxDistribution.UBUNTU || distribution == LinuxDistribution.DEBIAN) &&
            abis.any { it == "arm64-v8a" || it == "x86_64" }

    @Suppress("DEPRECATION")
    fun profile(backend: LinuxExecutionBackend): LinuxPackageProfile {
        val spec = LinuxPackageSpec(
            checks = listOf(LinuxPackageCheck("frida", "(\n${linuxFridaClientProbeScript(backend, plainVersion = true)}\n)")),
        )
        return LinuxPackageProfile(
            id = PROFILE_ID,
            markerName = ".nexo-profile-frida-client-ready",
            revision = 1,
            specs = mapOf(LinuxDistribution.UBUNTU to spec, LinuxDistribution.DEBIAN to spec),
            displayName = "Frida",
            isOptional = true,
        )
    }

    suspend fun install(context: Context, distribution: LinuxDistribution, backend: LinuxExecutionBackend,
        rootfs: File, offlineOnly: Boolean = false, onProgress: suspend (PackageProfileInstallProgress) -> Unit): PackageProfileInstallResult.Failed? {
        val abi = Build.SUPPORTED_ABIS.firstOrNull { artifacts(it).isNotEmpty() }
        if (!supports(distribution) || abi == null) {
            return PackageProfileInstallResult.Failed(PackageProfileInstallStage.CHECKING, PROFILE_ID, reason = "Unsupported Linux guest ABI")
        }
        val manifest = artifacts(abi)
        val id = UUID.randomUUID().toString()
        LinuxOfflinePackageStore.prepareStoreLayout(context)
        val local = LinuxOfflinePackageStore.fridaDir(context).apply { mkdirs() }
        val staging = "$INSTALL_ROOT/install-$id"
        val guestWheels = "$staging/wheels"
        val hostWheels = File(rootfs, guestWheels.removePrefix("/"))
        val downloader = VerifiedArtifactDownloader()
        suspend fun guest(script: String, timeout: Long) = InstallerShellRunner.run(
            command = script,
            timeoutSeconds = timeout,
            environment = distribution.terminalEnvironment,
            linuxRootfsPath = rootfs.absolutePath,
            identity = if (backend == LinuxExecutionBackend.PROOT) "user" else "root",
            linuxBackend = backend,
        )
        fun failure(stage: PackageProfileInstallStage, detail: String, result: InstallerCommandResult? = null) =
            PackageProfileInstallResult.Failed(stage, PROFILE_ID, result?.exitCode,
                listOfNotNull(detail, result?.let(::linuxPackageFailureReason)?.takeIf(String::isNotBlank)).joinToString(": "))
        try {
            for (wheel in manifest) {
                val dest = File(local, wheel.fileName)
                if (downloader.verify(wheel, dest)) {
                    onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.DOWNLOADING, wheel.sizeBytes, wheel.sizeBytes, PROFILE_ID, wheel.id))
                    continue
                }
                if (offlineOnly) {
                    return failure(PackageProfileInstallStage.DOWNLOADING, "Offline package store missing ${wheel.id}")
                }
                onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.DOWNLOADING, 0, wheel.sizeBytes, PROFILE_ID, wheel.id))
                if (!downloader.download(wheel, dest, onProgress = { done, total ->
                        onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.DOWNLOADING, done, total, PROFILE_ID, wheel.id))
                    })) return failure(PackageProfileInstallStage.DOWNLOADING, "Could not verify ${wheel.id}")
            }
            onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.INSTALLING, profileId = PROFILE_ID))
            val prepare = guest("mkdir -p /usr/local/bin ${shellQuote(staging)} ${shellQuote(guestWheels)} && chmod 0755 ${shellQuote(staging)}", 30)
            if (prepare.exitCode != 0) return failure(PackageProfileInstallStage.INSTALLING, "Frida staging", prepare)
            if (backend == LinuxExecutionBackend.PROOT) {
                if (!local.copyRecursively(hostWheels, overwrite = true)) {
                    return failure(PackageProfileInstallStage.INSTALLING, "Frida wheel transfer failed")
                }
            } else {
                val transfer = InstallerShellRunner.run("""
                    ${AndroidBusyBox.discoveryScript()}
                    [ -n "${'$'}nexo_busybox" ] || exit 127
                    "${'$'}nexo_busybox" cp -rf ${shellQuote(local.absolutePath)}/. ${shellQuote(hostWheels.absolutePath)}/
                """.trimIndent(), 120, TerminalEnvironment.ANDROID, identity = "root")
                if (transfer.exitCode != 0) return failure(PackageProfileInstallStage.INSTALLING, "Frida wheel transfer", transfer)
            }
            val prepared = guest(installScript(staging, manifest), 180)
            if (prepared.exitCode != 0) return failure(PackageProfileInstallStage.INSTALLING, "Frida wheel install", prepared)
            onProgress(PackageProfileInstallProgress(PackageProfileInstallStage.VERIFYING, profileId = PROFILE_ID))
            val launcher = "$staging/launcher"
            val launchScript = "#!/bin/sh\nexec $staging/venv/bin/frida \"${'$'}@\"\n"
            val profile = profile(backend)
            val marker = "$staging/readiness"
            val probe = linuxProfileProbeScript(profile, distribution, writeMarker = true, markerPath = marker)
            val activation = linuxVerifiedGuestActivation(staging, listOf(launcher to "/usr/local/bin/frida"),
                verify = "(\n$probe\n)", marker = marker to "/${profile.markerName}")
            val activated = withContext(NonCancellable) {
                guest("printf %s ${shellQuote(launchScript)} > $launcher && chmod 0755 $launcher || exit 76\n$activation", 120)
            }
            if (activated.exitCode != 0) return failure(PackageProfileInstallStage.VERIFYING, "Frida client", activated)
            LinuxOfflinePackageStore.recordProfileInstalled(context, distribution, PROFILE_ID)
            return null
        } finally {
            withContext(NonCancellable) {
                guest("""
                    if [ -d ${shellQuote(staging)} ]; then
                        for nexo_backup in $staging/.activate.*; do [ ! -d "${'$'}nexo_backup" ] || exit 0; done
                        if grep -Fq ${shellQuote("$staging/venv/bin/frida")} /usr/local/bin/frida 2>/dev/null; then
                            rm -rf ${shellQuote(guestWheels)}
                        else
                            rm -rf ${shellQuote(staging)}
                        fi
                    fi
                """.trimIndent(), 30)
            }
        }
    }

    internal fun installScript(staging: String, manifest: List<VerifiedArtifact>): String {
        val requirements = manifest.filterNot { it.id == "pip" }
            .joinToString("\n", postfix = "\n") { "${it.id}==${it.version} --hash=sha256:${it.sha256}" }
        return """
            set -e
            umask 022
            cd ${shellQuote(staging)}
            printf %s ${shellQuote(requirements)} > requirements.txt
            /usr/bin/python3 -m venv --without-pip venv
            PIP_CONFIG_FILE=/dev/null PYTHONPATH="${'$'}PWD/wheels/$PIP_WHEEL" venv/bin/python -m pip --isolated install \
                --no-index --find-links wheels --no-cache-dir --no-input --only-binary=:all: \
                --require-hashes -r requirements.txt
        """.trimIndent()
    }
}

internal fun linuxFridaClientProbeScript(backend: LinuxExecutionBackend, plainVersion: Boolean = false): String {
    val check = """
        export LANG=C.UTF-8 LC_ALL=C.UTF-8 PYTHONDONTWRITEBYTECODE=1
        case $(getconf GNU_LIBC_VERSION 2>/dev/null) in 'glibc '*) ;; *) exit 70;; esac
        nexo_frida=$(command -v frida) || exit 72
        nexo_output=$("${'$'}nexo_frida" --version 2>&1) || exit 73
        nexo_version=$(printf '%s\n' "${'$'}nexo_output" | awk '/^[0-9]+[.][0-9]+[.][0-9]+([[:alnum:].+-]*)$/ { print; exit }')
        [ -n "${'$'}nexo_version" ] || exit 73
        printf '${if (plainVersion) "" else "NEXO_VERSION=frida: "}%s\n' "${'$'}nexo_version"
    """.trimIndent()
    // The existing chroot transport is privileged; the client version check itself must not be.
    return if (backend == LinuxExecutionBackend.CHROOT) {
        "exec /usr/sbin/runuser -u nobody -- /bin/sh -c ${shellQuote(check)}"
    } else check
}
