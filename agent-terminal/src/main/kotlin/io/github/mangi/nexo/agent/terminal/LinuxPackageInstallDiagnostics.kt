package io.github.mangi.nexo.agent.terminal

private const val UNSUPPORTED_INSTALL_PROTOCOL = "旧版 Linux 安装输出协议不受支持，请更新 Nexo Linux 环境。"

fun isLegacyLinuxPackageLine(raw: String): Boolean =
    raw.contains("NEXA_", ignoreCase = true) &&
        linuxPackageDiagnosticText(raw, Int.MAX_VALUE).startsWith("NEXA_", ignoreCase = true)

/** Package-manager output is evidence, not an estimate based on how long a task has run. */
internal class LinuxPackageProgressParser(private val profileId: String, initialStage: PackageProfileInstallStage = PackageProfileInstallStage.CHECKING) {
    var stage: PackageProfileInstallStage = initialStage
        private set

    fun parse(raw: String): PackageProfileInstallProgress? {
        val line = linuxPackageDiagnosticText(raw, 320)
        if (line.isBlank()) return null
        if (isLegacyLinuxPackageLine(raw)) {
            return PackageProfileInstallProgress(
                stage,
                profileId = profileId,
                detail = UNSUPPORTED_INSTALL_PROTOCOL,
            )
        }
        if (line.startsWith("NEXO_STAGE=")) {
            stage = runCatching { PackageProfileInstallStage.valueOf(line.substringAfter('=')) }.getOrNull() ?: return null
            return PackageProfileInstallProgress(stage, profileId = profileId)
        }
        val apt = Regex("^(dlstatus|pmstatus):([^:]*):([0-9.]+):(.*)$").matchEntire(line)
        if (apt != null) {
            stage = if (apt.groupValues[1] == "dlstatus") PackageProfileInstallStage.DOWNLOADING else PackageProfileInstallStage.INSTALLING
            return PackageProfileInstallProgress(stage, profileId = profileId, detail = apt.groupValues[4],
                percent = apt.groupValues[3].toDoubleOrNull()?.toInt()?.coerceIn(0, 100))
        }
        val apk = Regex("^(\\d+)/(\\d+)$").matchEntire(line)
        if (apk != null) {
            val done = apk.groupValues[1].toLongOrNull() ?: return null
            val total = apk.groupValues[2].toLongOrNull()?.takeIf { it > 0 } ?: return null
            // APK progress-fd reports installed bytes plus package counts, not network bytes.
            stage = PackageProfileInstallStage.INSTALLING
            return PackageProfileInstallProgress(stage, profileId = profileId, percent = (done.toDouble() * 100 / total).toInt().coerceIn(0, 100))
        }
        val next = when {
            line.startsWith("Get:") || line.startsWith("fetch ") || line.startsWith("Downloading ") -> PackageProfileInstallStage.DOWNLOADING
            line.contains("Verifying", ignoreCase = true) || line.contains("Checking SHA", ignoreCase = true) -> PackageProfileInstallStage.CHECKSUM
            Regex("^\\(\\d+/\\d+\\) (Installing|Upgrading|Reinstalling|Purging|Downgrading)").containsMatchIn(line) ||
                line.startsWith("Unpacking ") || line.startsWith("Setting up ") || line.startsWith("Processing triggers ") ||
                line.startsWith("Executing ") -> PackageProfileInstallStage.INSTALLING
            else -> stage
        }
        stage = next
        return PackageProfileInstallProgress(stage, profileId = profileId, detail = line)
    }
}

/** Do not display registry credentials or control characters from configurable repositories. */
fun linuxPackageDiagnosticText(value: String, limit: Int = 1200): String = value
    .replace(Regex("\\u001B\\[[0-?]*[ -/]*[@-~]"), "")
    .replace(Regex("(https?://)[^\\s/@]+:[^\\s/@]+@"), "$1[redacted]@")
    .replace(Regex("(?i)(token|password|api_key|access_token)=([^\\s&]+)"), "$1=[redacted]")
    .filter { it == '\n' || it == '\t' || !it.isISOControl() }
    .trim().takeLast(limit)

internal fun linuxPackageFailureReason(result: InstallerCommandResult): String {
    if (result.output.lineSequence().any { it.trim() == "NEXO_LINUX_MOUNT_FAILED" }) {
        return "Linux 环境挂载失败，请检查 Root 权限与挂载支持。"
    }
    if (result.output.lineSequence().any(::isLegacyLinuxPackageLine)) {
        return UNSUPPORTED_INSTALL_PROTOCOL
    }
    val rawLines = result.output.lineSequence().map { linuxPackageDiagnosticText(it, 400) }.filter(String::isNotBlank).toList()
    val lines = rawLines.map { it.removePrefix("NEXO_ERROR=") }.filterNot { it.startsWith("NEXO_") }
    val errors = lines.filter { line ->
        Regex("(?i)(error|failed|unable|cannot|no space|permission denied|not found|unsatisfiable|breaks:|conflicts:|requires:|missing|not available)").containsMatchIn(line)
    }
    return (if (errors.isNotEmpty()) errors.takeLast(4) else lines.takeLast(4)).joinToString("\n").takeLast(1200)
}

/** Force is passed through the same mirror/recovery transaction instead of a second unobserved command. */
fun linuxPackageInstallScript(
    distribution: LinuxDistribution,
    packages: List<String>,
    force: Boolean,
    mirrorScript: String,
    repair: Boolean = false,
    offlineOnly: Boolean = false,
): String = buildString {
    val helper = "/usr/local/bin/nexo-apt"
    val arguments = packages.joinToString(" ", transform = ::shellQuote)
    append("set -e\nexport LANG=C.UTF-8 LC_ALL=C.UTF-8 DEBIAN_FRONTEND=noninteractive\n")
    append(debianNoServiceStartScript())
    append("printf %s ").append(shellQuote(mirrorScript)).append(" > ").append(helper).append("\nchmod 0755 ").append(helper).append('\n')
    append("printf 'NEXO_STAGE=DOWNLOADING\\n'\n")
    append(helper).append(" install ")
    if (offlineOnly) append("--offline ")
    if (force || repair) append("--reinstall ")
    append("-o Dpkg::Use-Pty=0 -o APT::Status-Fd=2 ")
    append(arguments).append('\n')
}
