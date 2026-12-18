package io.github.mangi.nexo.agent.terminal

enum class LinuxExecutionBackend(val wireName: String) {
    CHROOT("chroot"),
    PROOT("proot"),
}

/** 一条共享文件夹配置：Android 侧目录 [sourcePath] 在 Linux 环境中出现在 /workspace/mounts/[name]。 */
data class SharedFolderMount(
    val name: String,
    val sourcePath: String,
)

data class VerifiedArtifact(
    val id: String,
    val version: String,
    val fileName: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
    /** 在官方地址前尝试的镜像；镜像只改变传输路径，完整大小和摘要校验仍以制品清单为准。 */
    val preferredUrls: List<String> = emptyList(),
    val fallbackUrls: List<String> = emptyList(),
)

data class VerifiedArtifactDownloadResult(
    val succeeded: Boolean,
    val failureSummary: String? = null,
)

enum class PackageProfileInstallStage {
    WAITING,
    CHECKING,
    DOWNLOADING,
    CHECKSUM,
    INSTALLING,
    VERIFYING,
    COMPLETE,
}

fun shellQuote(value: String): String =
    "'" + value.replace("'", "'\\''") + "'"
