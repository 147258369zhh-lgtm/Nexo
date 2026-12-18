package io.github.mangi.nexo.ui.components

import androidx.compose.runtime.compositionLocalOf
import io.github.mangi.nexo.agent.runtime.WorkflowCommand

internal val LocalWorkflowContinuation = compositionLocalOf<(WorkflowCommand) -> Boolean> { { false } }
