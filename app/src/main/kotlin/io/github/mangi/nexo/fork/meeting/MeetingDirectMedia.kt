package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.runtime.AgentExecutionPort
import io.github.mangi.nexo.agent.runtime.AgentRunCheckpointStore
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.NexoRunMapper
import io.github.mangi.nexo.agent.runtime.RuntimeDirectMediaActions
import io.github.mangi.nexo.core.AndroidAgentLogger

internal object MeetingDirectMedia : MeetingMediaRuns(
    store = MeetingRepository,
    controllerForRun = { AgentRunController() },
    checkpointsFor = { AgentRunCheckpointStore.list(it, NexoToolDescriptors::replayVerdict) },
    execute = { app, request, controller ->
        AgentExecutionPort.runSuspend(app, request, onEvent = {}, controller = controller)
    },
    sessionIdFor = { NexoRunMapper.canonicalSessionId(it).value },
    media = RuntimeDirectMediaActions,
    logger = AndroidAgentLogger,
)
