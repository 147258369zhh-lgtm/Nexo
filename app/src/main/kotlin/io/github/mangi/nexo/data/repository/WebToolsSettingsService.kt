package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.agent.control.NexoAppControlRegistry
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane

internal fun WebToolsSettingsService(context: Context) = WebToolsSettingsService(
    context, NexoAppControlRegistry.webToolsSettings,
) { id, parameters, source, execute ->
    NexoSettingsControlPlane.get(context.applicationContext).mutateOwnedSettingsFromUi(id, parameters, source, execute)
}
