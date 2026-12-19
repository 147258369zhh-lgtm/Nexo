package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.core.AndroidAgentLogger

/** Keep the application-ID-pinned connection shared with all other Runtime clients. */
val RuntimeModelTasks = RuntimeModelTaskClient { AgentRuntimeClient(it, AndroidAgentLogger) }
