package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.control.NexoAppControlEvents
import io.github.mangi.nexo.agent.control.NexoControlException
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.tool.ToolPreconditionException

internal val pluginDirectory = Plugin2Directory(
    runtime = { Plugin2RuntimeManager.get(it) },
    navigate = NexoAppControlEvents::navigate,
    failure = ::NexoControlException,
)

internal val Plugin2AgentTool = Plugin2AgentCommands(
    runtime = { Plugin2RuntimeManager.get(it) },
    captureActiveCheck = {
        val controller = RuntimeInvocationScope.controller
        fun checkActive() {
            controller?.throwIfCancelled()
            check(controller?.instructionsPending != true && controller?.isWorkflowTerminal != true) { "任务已更改" }
        }
        ::checkActive
    },
    inspectPage = { context, args -> Plugin2PageInspector.inspect(context, args) },
    openPage = { context, pluginId, page ->
        try {
            pluginDirectory.openPluginPage(context, pluginId, page)
        } catch (err: NexoControlException) {
            throw ToolPreconditionException(err.code, err.message)
        }
    },
)

internal val pluginControls = Plugin2ControlProvider(
    listPlugins = pluginDirectory::listPlugins,
    getPlugin = pluginDirectory::getPlugin,
    openPluginPage = pluginDirectory::openPluginPage,
    executeTool = { context, args -> Plugin2AgentTool.execute(context, args) },
)
