package io.github.mangi.nexo.fork.meeting

import android.app.ActivityManager
import android.content.Context

object MeetingLoadLimit {
    fun current(context: Context, requested: Int): Int {
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
        val vm = Runtime.getRuntime()
        return choose(requested, vm.maxMemory() - (vm.totalMemory() - vm.freeMemory()),
            memory.availMem - memory.threshold, memory.lowMemory, vm.availableProcessors())
    }

    /** Leave space for the host, the rendered transcript and a pending database transaction. */
    fun choose(requested: Int, heap: Long, available: Long, low: Boolean, cores: Int): Int {
        if (low) return 1
        val mib = 1024L * 1024L
        val heapSlots = ((heap / mib - 40) / 32).coerceIn(1, 8).toInt()
        val systemSlots = (available / mib / 160).coerceIn(1, 8).toInt()
        return minOf(requested.coerceIn(1, 8), heapSlots, systemSlots, (cores - 1).coerceAtLeast(1))
    }
}
