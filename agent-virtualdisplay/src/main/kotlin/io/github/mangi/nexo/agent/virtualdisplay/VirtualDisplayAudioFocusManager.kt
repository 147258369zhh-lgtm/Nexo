package io.github.mangi.nexo.agent.virtualdisplay

import android.content.Context
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.DeviceToolContract
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Prevent one display teardown from unmuting an app still used by a sibling display. */
internal object VirtualDisplayAudioFocusRegistry {
    private val lock = Any()
    private val references = mutableMapOf<String, Int>()
    private val executor = Executors.newSingleThreadExecutor { action ->
        Thread(action, "nexo-vd-audio-focus").apply { isDaemon = true }
    }

    fun acquire(packageName: String, apply: (muted: Boolean) -> Unit) {
        synchronized(lock) {
            val count = references[packageName] ?: 0
            references[packageName] = count + 1
            if (count == 0) executor.execute { runCatching { apply(true) } }
        }
    }

    fun release(packageName: String, apply: (muted: Boolean) -> Unit) {
        synchronized(lock) {
            val count = references[packageName] ?: return
            if (count <= 1) {
                references.remove(packageName)
                executor.execute { runCatching { apply(false) } }
            } else {
                references[packageName] = count - 1
            }
        }
    }
}

/** Session-scoped audio focus suppression so background VD apps stay silent. */
internal class VirtualDisplayAudioFocusManager(
    private val lock: ReentrantLock,
) {
    private val mutedPackages = linkedSetOf<String>()

    fun hasMutedPackagesLocked(): Boolean = mutedPackages.isNotEmpty()

    fun mutePackageAudioFocusIfPossible(
        context: Context,
        packageName: String,
        rootAvailable: () -> Boolean,
    ) {
        if (!rootAvailable() || !DeviceToolContract.validPackageName(packageName)) return
        val added = lock.withLock { mutedPackages.add(packageName) }
        if (!added) return
        VirtualDisplayAudioFocusRegistry.acquire(packageName) { muted ->
            applyPackageAudioFocus(context, packageName, rootAvailable, muted)
        }
    }

    fun restoreMutedPackages(
        context: Context?,
        fallbackContext: Context?,
        rootAvailable: () -> Boolean,
    ) {
        val toRestore = lock.withLock {
            val copy = mutedPackages.toList()
            mutedPackages.clear()
            copy
        }
        if (toRestore.isEmpty()) return
        val appContext = context?.applicationContext ?: fallbackContext
        for (pkg in toRestore) {
            VirtualDisplayAudioFocusRegistry.release(pkg) { muted ->
                if (appContext != null) applyPackageAudioFocus(appContext, pkg, rootAvailable, muted)
            }
        }
    }

    private fun applyPackageAudioFocus(
        context: Context,
        packageName: String,
        rootAvailable: () -> Boolean,
        muted: Boolean,
    ) {
        if (!rootAvailable() || !DeviceToolContract.validPackageName(packageName)) return
        val exec = BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = rootAvailable)
        try {
            val action = if (muted) "ignore" else "allow"
            exec.execute(
                "cmd appops set --user ${DeviceToolContract.appUserId(context)} ${DeviceToolContract.quote(packageName)} TAKE_AUDIO_FOCUS $action",
                timeoutMillis = 3_000L,
            )
        } catch (_: Throwable) {
            // Some ROMs do not expose this app-op.
        } finally {
            exec.close()
        }
    }
}
