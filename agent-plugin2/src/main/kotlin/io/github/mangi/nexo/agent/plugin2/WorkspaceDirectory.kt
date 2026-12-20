package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.terminal.WorkspaceDirectory

internal fun pluginWorkspaceDirectory() = WorkspaceDirectory {
    throw Plugin2InvocationDenied("检测到工作区外部符号链接越界", "PLUGIN2_WORKSPACE_PATH_ESCAPED")
}
