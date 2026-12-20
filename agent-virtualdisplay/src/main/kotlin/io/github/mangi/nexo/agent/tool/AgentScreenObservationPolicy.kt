package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplaySnapshot

/** Pure validity decisions for a published screen observation; the host owns all state and timing. */
object AgentScreenObservationPolicy {
    const val CLOUD_OCR_MAX_AGE_MILLIS = 30_000L

    fun validateCloudOcr(
        currentId: String?,
        requestedId: String?,
        hasScreenshot: Boolean,
        observedAtElapsedRealtime: Long,
        nowElapsedRealtime: Long,
    ): String? {
        when (ObservationReferencePolicy.validate(currentId, requestedId)) {
            ObservationReferencePolicy.Status.NO_OBSERVATION -> return "NO_OBSERVATION"
            ObservationReferencePolicy.Status.ID_REQUIRED -> return "OBSERVATION_ID_REQUIRED"
            ObservationReferencePolicy.Status.STALE -> return "STALE_OBSERVATION"
            ObservationReferencePolicy.Status.MATCH -> Unit
        }
        if (!hasScreenshot) return "SCREENSHOT_REQUIRED"
        val ageMillis = nowElapsedRealtime - observedAtElapsedRealtime
        if (observedAtElapsedRealtime <= 0L || ageMillis !in 0..CLOUD_OCR_MAX_AGE_MILLIS) return "STALE_OBSERVATION"
        return null
    }

    fun isPublishedObservationOnCurrentDisplay(
        publishedLease: VirtualDisplayLease?,
        activeDisplayId: Int,
        activeLease: VirtualDisplayLease?,
        virtualDisplayEnabled: () -> Boolean,
        currentSnapshot: (VirtualDisplayLease) -> VirtualDisplaySnapshot?,
        publishedManualInputGeneration: Long,
        publishedWidth: Int?,
        publishedHeight: Int?,
    ): Boolean {
        if (publishedLease == null) return !CanvasRoutingPolicy.isVirtualDisplay(activeDisplayId)
        if (activeDisplayId != publishedLease.displayId || activeLease != publishedLease || !virtualDisplayEnabled()) return false
        val snapshot = currentSnapshot(publishedLease) ?: return false
        return snapshot.lease == publishedLease && !snapshot.userControlling && !snapshot.needsIntervention &&
            publishedManualInputGeneration == snapshot.manualInputGeneration &&
            publishedWidth == snapshot.width && publishedHeight == snapshot.height
    }
}
