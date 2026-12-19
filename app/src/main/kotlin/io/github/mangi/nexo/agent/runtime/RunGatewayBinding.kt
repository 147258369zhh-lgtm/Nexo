package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.application.model.NexoModelCatalog

internal fun runtimeGateway(context: Context): AndroidRunGateway =
    AndroidRunGateway.get(context, AgentRuntimeService, NexoModelCatalog::resolveRuntimeConfig)
