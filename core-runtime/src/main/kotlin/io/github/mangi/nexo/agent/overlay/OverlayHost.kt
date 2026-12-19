package io.github.mangi.nexo.agent.overlay

import io.github.mangi.nexo.core.NexoUiPresence
import java.util.EnumMap
import java.util.EnumSet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class OverlaySurface(
    val zPriority: Int,
    val supportsVoice: Boolean,
) {
    RUNNING_CAPSULE(10, false),
    VIRTUAL_DISPLAY_BAR(20, false),
    VOICE_ASSISTANT_PANEL(30, true),
}

/**
 * Single process-local coordinator for overlay mutual avoidance, foreground suppression,
 * gesture yield state, and voice-surface capability enforcement.
 */
class OverlayHost(
    private val isAppForeground: () -> Boolean = { NexoUiPresence.isForeground },
) {
    private data class Registration(
        val ownerId: String,
        val onSuppressedChanged: (Boolean) -> Unit,
        val onYieldChanged: (Boolean) -> Unit,
        var lastSuppressed: Boolean = false,
        var lastYielded: Boolean = false,
    )

    private val lock = ReentrantLock()
    private val registrations = EnumMap<OverlaySurface, LinkedHashMap<String, Registration>>(OverlaySurface::class.java)
    private val active = EnumSet.noneOf(OverlaySurface::class.java)
    private val yielded = EnumSet.noneOf(OverlaySurface::class.java)
    private val foregroundAllowed = EnumSet.noneOf(OverlaySurface::class.java)
    private var lastPolledForeground: Boolean = isAppForeground()
    private var foreground: Boolean = lastPolledForeground

    fun register(
        surface: OverlaySurface,
        ownerId: String,
        onSuppressedChanged: (Boolean) -> Unit = {},
        onYieldChanged: (Boolean) -> Unit = {},
    ) {
        val notifications = lock.withLock {
            val owners = registrations.getOrPut(surface) { linkedMapOf() }
            val currentSuppressed = isSuppressedLocked(surface)
            val currentYielded = surface in yielded
            owners[ownerId] = Registration(
                ownerId = ownerId,
                onSuppressedChanged = onSuppressedChanged,
                onYieldChanged = onYieldChanged,
                lastSuppressed = currentSuppressed,
                lastYielded = currentYielded,
            )
            buildList<() -> Unit> {
                if (currentSuppressed) add { onSuppressedChanged(true) }
                if (currentYielded) add { onYieldChanged(true) }
            }
        }
        notifications.forEach { it() }
    }

    fun unregister(surface: OverlaySurface, ownerId: String) {
        val notifications = lock.withLock {
            val owners = registrations[surface] ?: return
            if (owners.remove(ownerId) == null) return
            if (owners.isEmpty()) {
                registrations.remove(surface)
                active.remove(surface)
                yielded.remove(surface)
                foregroundAllowed.remove(surface)
                collectSuppressionNotificationsLocked()
            } else {
                emptyList()
            }
        }
        notifications.forEach { it() }
    }

    fun setActive(surface: OverlaySurface, active: Boolean) {
        val notifications = lock.withLock {
            val changed = if (active) this.active.add(surface) else this.active.remove(surface)
            if (!changed) emptyList() else collectSuppressionNotificationsLocked()
        }
        notifications.forEach { it() }
    }

    fun onForegroundChanged(foreground: Boolean) {
        val notifications = lock.withLock {
            lastPolledForeground = isAppForeground()
            this.foreground = foreground
            collectSuppressionNotificationsLocked()
        }
        notifications.forEach { it() }
    }

    fun setForegroundOverride(surface: OverlaySurface, allowInForeground: Boolean) {
        val notifications = lock.withLock {
            val changed = if (allowInForeground) {
                foregroundAllowed.add(surface)
            } else {
                foregroundAllowed.remove(surface)
            }
            if (!changed) emptyList() else collectSuppressionNotificationsLocked()
        }
        notifications.forEach { it() }
    }

    fun setYielded(surface: OverlaySurface, yielded: Boolean) {
        val notifications = lock.withLock {
            val changed = if (yielded) this.yielded.add(surface) else this.yielded.remove(surface)
            if (!changed) return
            registrations[surface]?.values.orEmpty().mapNotNull { entry ->
                if (entry.lastYielded != yielded) {
                    entry.lastYielded = yielded
                    { entry.onYieldChanged(yielded) }
                } else {
                    null
                }
            }
        }
        notifications.forEach { it() }
    }

    fun isSuppressed(surface: OverlaySurface): Boolean = lock.withLock {
        isSuppressedLocked(surface)
    }

    fun isYielded(surface: OverlaySurface): Boolean = lock.withLock {
        surface in yielded
    }

    fun activeSurfaces(): Set<OverlaySurface> = lock.withLock {
        active.toSet()
    }

    fun hasVoiceControls(surface: OverlaySurface): Boolean = surface.supportsVoice

    private fun currentForegroundLocked(): Boolean {
        val polled = isAppForeground()
        if (polled != lastPolledForeground) {
            lastPolledForeground = polled
            foreground = polled
        }
        return foreground
    }

    private fun isSuppressedLocked(surface: OverlaySurface): Boolean = when (surface) {
        OverlaySurface.VOICE_ASSISTANT_PANEL -> false
        OverlaySurface.RUNNING_CAPSULE,
        OverlaySurface.VIRTUAL_DISPLAY_BAR -> {
            OverlaySurface.VOICE_ASSISTANT_PANEL in active ||
                (currentForegroundLocked() && surface !in foregroundAllowed)
        }
    }

    private fun collectSuppressionNotificationsLocked(): List<() -> Unit> {
        val out = mutableListOf<() -> Unit>()
        for ((surface, owners) in registrations) {
            val suppressed = isSuppressedLocked(surface)
            for (entry in owners.values) {
                if (entry.lastSuppressed != suppressed) {
                    entry.lastSuppressed = suppressed
                    out += { entry.onSuppressedChanged(suppressed) }
                }
            }
        }
        return out
    }

    companion object {
        val shared = OverlayHost()
    }
}
