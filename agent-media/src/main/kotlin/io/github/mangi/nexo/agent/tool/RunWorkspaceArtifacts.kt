package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges
import io.github.mangi.nexo.data.repository.RunArtifactCapture
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest

class RunWorkspaceArtifacts(
    internal val context: Context,
    internal val identity: () -> RunRequest?,
    internal val artifactSubjectType: String?,
    internal val artifactSubjectId: String?,
    internal val mountedPath: String,
    internal val linuxRootfs: () -> String?,
    internal val bus: () -> ArtifactBus,
    internal val capture: RunArtifactCapture,
    internal val endpoints: ArtifactBusEndpointBridges,
)
