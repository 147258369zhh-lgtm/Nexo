package io.github.mangi.nexo.data.repository

import java.io.File
import java.security.MessageDigest

/** Shared by the terminal and the artifact ledger. Selecting an existing workspace never moves it. */
internal object WorkspacePaths {
    fun workspace(filesDir: File): File = directory(filesDir, "workspace")

    fun directory(filesDir: File, relative: String): File {
        val independent = File(filesDir, "terminal-user/$relative")
        val legacy = File(filesDir, "terminal/$relative")
        // 已有普通环境继续使用原位置；路径选择不读取 Root 授权，也不搬动已有数据。
        return if (!independent.exists() && legacy.exists()) legacy else independent
    }

    const val ROOT = ".nexo-output"

    fun relative(runId: String): String {
        require(runId.isNotBlank())
        val key = MessageDigest.getInstance("SHA-256").digest(runId.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "$ROOT/$key"
    }
}
