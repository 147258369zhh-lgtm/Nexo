package io.github.mangi.nexo.agent.terminal

import android.content.Context
import org.json.JSONObject

object LinuxExecutionSettings {
    private const val PREFS = "nexo_linux_resources"
    fun read(context: Context): LinuxExecutionLimits {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return LinuxExecutionLimits(prefs.getInt("cpu_seconds", 300).coerceIn(1, 3600), prefs.getInt("memory_mb", 4096).coerceIn(256, 16384),
            prefs.getInt("max_shells", 4).coerceIn(1, 8))
    }
    fun save(context: Context, value: JSONObject) {
        val limits = LinuxExecutionLimits(value.getInt("cpu_seconds"), value.getInt("memory_mb"), value.getInt("max_shells"))
        check(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("cpu_seconds", limits.cpuSeconds)
            .putInt("memory_mb", limits.memoryMb).putInt("max_shells", limits.maxShells).commit()) { "Linux 资源设置未保存" }
    }
    fun memoryPressure(context: Context): Boolean {
        val info = android.app.ActivityManager.MemoryInfo()
        context.getSystemService(android.app.ActivityManager::class.java)?.getMemoryInfo(info)
        return info.totalMem > 0 && (info.lowMemory || info.availMem < maxOf(info.threshold, 256L * 1024 * 1024))
    }
}
