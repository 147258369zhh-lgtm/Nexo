package io.github.mangi.nexo.application.tasks

import io.github.mangi.nexo.agent.runtime.AgentBoundaryStore
import io.github.mangi.nexo.agent.skill.SkillRuntime
import io.github.mangi.nexo.fork.projects.ProjectRepository
import io.github.mangi.nexo.fork.tasks.TaskExecutionTrace
import io.github.mangi.nexo.fork.tasks.currentTaskWakeupPlan
import io.github.mangi.nexo.fork.tasks.openAutomationStore

internal val AutomationTaskReads = AutomationQueries(
    storage = ::openAutomationStore,
    trace = TaskExecutionTrace,
    wakeupPlan = ::currentTaskWakeupPlan,
    subjects = { context ->
        ProjectRepository.fileSubjectOptions(context).map { AutomationQueries.MemoryOption(it.type, it.id, it.title) }
    },
    skills = { context ->
        SkillRuntime.createIndexService(context).listInstalledSkills()
            .filter { it.enabled }.map { AutomationQueries.SkillOption(it.id, it.name) }
    },
    groups = { AgentBoundaryStore.groups },
)
