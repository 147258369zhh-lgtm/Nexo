package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import java.io.File

data class Plugin2Record(
    val id: String,
    val version: String,
    val enabled: Boolean,
    val approved: Boolean,
    val sourceKind: String, // "dev" | "zip"
    val sourcePath: String,
    val installDir: String,
    val installedAt: Long,
    val updatedAt: Long,
    val consecutiveFailures: Int = 0,
    val trippedReason: String? = null,
    val manifest: Plugin2Manifest,
    val trustTier: PluginTrustTier = PluginTrustTier.resolveFromSourceKind(sourceKind),
    val auditDigest: String = "",
) {
    fun isOperational(safeMode: Boolean): Boolean =
        !safeMode && enabled && approved && trippedReason == null

    fun resolveInstallFile(relativePath: String): File {
        val root = File(installDir).canonicalFile
        val target = File(root, relativePath).canonicalFile
        require(target.toPath().startsWith(root.toPath())) { "非法插件文件路径：$relativePath" }
        return target
    }
}
