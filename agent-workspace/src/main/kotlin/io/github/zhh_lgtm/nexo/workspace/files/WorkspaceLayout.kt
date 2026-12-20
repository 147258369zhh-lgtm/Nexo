package io.github.zhh_lgtm.nexo.workspace.files

import java.io.File
import java.security.MessageDigest

/** Shared private storage selection and guest mounts for terminal and project workspaces. */
object WorkspaceLayout {
    const val LINUX_WORKSPACE_PATH = "/workspace"
    const val LINUX_INPUTS_PATH = "/nexo-inputs"

    const val OUTPUT_ROOT = ".nexo-output"

    fun outputRelative(runId: String): String {
        require(runId.isNotBlank())
        val key = MessageDigest.getInstance("SHA-256").digest(runId.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "$OUTPUT_ROOT/$key"
    }

    fun workspacePath(filesDir: File?): String = filesDir?.let { workspace(it).absolutePath }
        ?: File(System.getProperty("java.io.tmpdir"), "nexo-terminal-workspace").absolutePath

    fun workspace(filesDir: File): File = directory(filesDir, "workspace")

    fun directory(filesDir: File, relative: String): File {
        val independent = File(filesDir, "terminal-user/$relative")
        val legacy = File(filesDir, "terminal/$relative")
        // 已有普通环境继续使用原位置；路径选择不读取 Root 授权，也不搬动已有数据。
        return if (!independent.exists() && legacy.exists()) legacy else independent
    }
}
