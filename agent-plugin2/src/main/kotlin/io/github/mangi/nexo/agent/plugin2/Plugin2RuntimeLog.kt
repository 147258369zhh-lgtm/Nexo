package io.github.mangi.nexo.agent.plugin2

data class Plugin2LogEntry(
    val timestamp: Long,
    val level: String,
    val message: String,
)

class Plugin2RuntimeLog {
    private val logs = mutableMapOf<String, ArrayDeque<Plugin2LogEntry>>()

    fun logsFor(pluginId: String): List<Plugin2LogEntry> =
        synchronized(logs) { logs[pluginId]?.toList().orEmpty() }

    fun clearLogs(pluginId: String) {
        synchronized(logs) { logs.remove(pluginId) }
    }

    fun appendLog(pluginId: String, level: String, message: String) {
        synchronized(logs) {
            val entries = logs.getOrPut(pluginId) { ArrayDeque(MAX_LOGS_PER_PLUGIN) }
            if (entries.size >= MAX_LOGS_PER_PLUGIN) entries.removeFirst()
            entries.addLast(Plugin2LogEntry(System.currentTimeMillis(), level, message.take(800)))
        }
    }

    private companion object {
        const val MAX_LOGS_PER_PLUGIN = 200
    }
}
