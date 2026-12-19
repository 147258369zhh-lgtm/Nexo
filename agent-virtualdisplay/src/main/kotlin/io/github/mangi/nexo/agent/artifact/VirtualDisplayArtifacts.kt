package io.github.mangi.nexo.agent.artifact

import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandle
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleIds
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactInspectionMethod

fun projectActiveVirtualDisplay(
    bus: ArtifactBus,
    snapshot: VirtualDisplaySnapshot = VirtualDisplayController.snapshots.value,
): ArtifactHandle? {
    if (!snapshot.active) return null
    val displayId = snapshot.displayId
    val label = snapshot.appName.ifBlank { snapshot.packageName.ifBlank { "Virtual Display #$displayId" } }
    return bus.register(
        ArtifactHandle(
            id = ArtifactHandleIds.format(ArtifactHandleKind.VIRTUAL_DISPLAY, "display-$displayId"),
            kind = ArtifactHandleKind.VIRTUAL_DISPLAY,
            label = label,
            uriOrPath = "virtual-display://$displayId",
            preferredInspection = ArtifactInspectionMethod.ACCESSIBILITY_TREE,
            metadata = buildMap {
                put("displayId", displayId.toString())
                put("width", snapshot.width.toString())
                put("height", snapshot.height.toString())
                if (snapshot.packageName.isNotBlank()) put("packageName", snapshot.packageName)
            },
        ),
    )
}
