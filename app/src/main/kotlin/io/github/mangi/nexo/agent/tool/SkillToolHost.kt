package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.plugin2.GitHubPluginProject
import io.github.mangi.nexo.agent.skill.PublicGitHubSkillSource
import io.github.mangi.nexo.agent.skill.SkillIndexService
import io.github.mangi.nexo.agent.skill.SkillLoader
import io.github.mangi.nexo.agent.skill.SkillPackageInstaller
import io.github.mangi.nexo.agent.skill.SkillResourceReader
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import java.util.concurrent.ConcurrentHashMap

internal fun AgentSkillToolsHandler(
    context: Context,
    skillIndexService: SkillIndexService?,
    skillLoader: SkillLoader?,
    skillResourceReader: SkillResourceReader?,
    githubSkillSource: PublicGitHubSkillSource?,
    skillPackageInstaller: SkillPackageInstaller?,
    runAvailableSkillIds: Set<String>,
    pendingSkillConflict: PendingSkillConflictCapability?,
    preparedGitHubPlugins: ConcurrentHashMap<String, GitHubPluginProject>,
    terminalExecutionContext: TerminalExecutionContext,
    prepareWorkspace: () -> Unit,
    isClosed: () -> Boolean,
): AgentSkillToolsHandler = AgentSkillToolsHandler(
    context = context,
    skillIndexService = skillIndexService,
    skillLoader = skillLoader,
    skillResourceReader = skillResourceReader,
    githubSkillSource = githubSkillSource,
    skillPackageInstaller = skillPackageInstaller,
    runAvailableSkillIds = runAvailableSkillIds,
    pendingSkillConflict = pendingSkillConflict,
    terminalExecutionContext = terminalExecutionContext,
    prepareWorkspace = prepareWorkspace,
    isClosed = isClosed,
    inspectPlugins = GitHubPluginInspection(context, preparedGitHubPlugins, isClosed)::inspect,
)
