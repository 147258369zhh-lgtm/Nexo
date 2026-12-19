package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation

internal fun AgentRunController(instructionParent: AgentRunController? = null) = AgentRunController(
    approvals = NexoAppControlConfirmation,
    resolveEffect = { name, arguments ->
        NexoToolDescriptors.effects.resolveEffectiveClass(
            name, arguments, NexoToolDescriptors.describe(name), allowFixedTerminalRead = true,
        )
    },
    replayVerdict = NexoToolDescriptors::replayVerdict,
    instructionParent = instructionParent,
)
