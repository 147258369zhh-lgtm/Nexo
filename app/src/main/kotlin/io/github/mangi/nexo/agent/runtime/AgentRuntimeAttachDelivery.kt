package io.github.mangi.nexo.agent.runtime

/** Runtime-specific compatibility binding for the reusable run delivery state machine. */
internal typealias AgentRuntimeAttachDelivery =
    io.github.zhh_lgtm.nexo.run.AgentRunAttachDelivery<AgentEvent, AgentRuntimeWire.RunResult>
