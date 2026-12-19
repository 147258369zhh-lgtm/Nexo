package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend
import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import java.io.File
import org.json.JSONObject

object OnDeviceWorkspaceRead {
    val fileReads = setOf("read_file", "stat_file", "list_directory", "glob_files", "grep_files", "file_sha256")

    fun execute(filesDir: File, projectPath: String?, name: String, args: JSONObject, checkActive: () -> Unit): String {
        require(name in fileReads)
        val files = filesDir.canonicalFile
        val privateRoot = TerminalPrivateStorage.workspace(files)
        val root = projectPath?.let(::File) ?: privateRoot
        fun denied() = JSONObject().put("ok", false).put("code", "ON_DEVICE_WORKSPACE_REQUIRED").toString()
        if (privateRoot.canonicalFile != privateRoot || root.canonicalFile != root || !root.toPath().startsWith(privateRoot.toPath()) ||
            args.optString("environment", "android") != "android" || args.optString("identity", "user") != "user" ||
            args.optBoolean("android_input") || "://" in args.optString("cwd") || "://" in args.optString("path")) return denied()
        val base = LocalFileToolBackend(RuntimeFileTransferLimits, root, confinedRoot = root)
        return try {
            val cwd = File(base.resolve(args.optString("cwd")))
            FileToolDispatcher.execute(LocalFileToolBackend(RuntimeFileTransferLimits, cwd, home = root, confinedRoot = root,
                isCancelled = { checkActive(); false }), name, args)
        } catch (failure: FileToolException) {
            JSONObject().put("ok", false).put("code", failure.code).toString()
        }
    }
}
