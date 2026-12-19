package io.github.mangi.nexo.agent.tool

import android.view.Display
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease

/** Keep the frame, display lease, node identity and scaling metadata in one atomic snapshot. */
data class PublishedObservation(
    val elements: RootShellDeviceController.ElementObservation? = null,
    val coordinateSpace: RootShellDeviceController.CoordinateSpace? = null,
    val generation: Long? = null,
    val screenshot: AgentToolProtocol.ModelImage? = null,
    val observedAtElapsedRealtime: Long = 0L,
    val disconnectCount: Int = -1,
    val displayLease: VirtualDisplayLease? = null,
    val manualInputGeneration: Long = -1,
    val displayWidth: Int? = null,
    val displayHeight: Int? = null,
) {
    fun forInspection(activeDisplay: Int, activeLease: VirtualDisplayLease? = null): GuiTargetInspector.Observation {
        val observedDisplay = displayLease?.displayId ?: Display.DEFAULT_DISPLAY
        return if (activeDisplay == observedDisplay && activeLease == displayLease) {
            GuiTargetInspector.Observation(activeDisplay, coordinateSpace, elements)
        } else GuiTargetInspector.Observation(activeDisplay)
    }
}
