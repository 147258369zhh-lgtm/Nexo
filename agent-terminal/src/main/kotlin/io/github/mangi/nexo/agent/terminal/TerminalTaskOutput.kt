package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout

/** 仅标记本轮命令的交付目录，不改变 cwd 或用户指定的目标路径。 */
object TerminalTaskOutput {
    const val ROOT = WorkspaceLayout.OUTPUT_ROOT

    fun relative(runId: String): String = WorkspaceLayout.outputRelative(runId)

    fun command(command: String, runId: String?, workspace: String): String {
        if (command.isBlank()) return command
        val setup = if (runId.isNullOrBlank()) "unset NEXO_OUTPUT_DIR" else {
            val path = workspace.trimEnd('/') + "/" + relative(runId)
            "export NEXO_OUTPUT_DIR=" + shellQuote(path)
        }
        // 持久终端每条命令都重置变量，重置失败不能沿用前一个任务的目录。
        return "$setup && {\n$command\n}"
    }
}
