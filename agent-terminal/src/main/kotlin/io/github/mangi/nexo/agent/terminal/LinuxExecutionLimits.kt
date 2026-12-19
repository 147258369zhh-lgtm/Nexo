package io.github.mangi.nexo.agent.terminal

import org.json.JSONObject

data class LinuxExecutionLimits(val cpuSeconds: Int = 300, val memoryMb: Int = 4096, val maxShells: Int = 4) {
    init { require(cpuSeconds in 1..3600 && memoryMb in 256..16384 && maxShells in 1..8) }
    /**
     * Per-process CPU limit is inherited by descendants. Virtual address space (ulimit -v) is
     * deliberately not capped on 64-bit ARM64 guests because OpenJDK, V8 (Node.js), Rust LLVM, and
     * Chromium reserve multi-gigabyte virtual mappings while using modest physical RSS.
     */
    fun command(command: String?, forDaemon: Boolean = false): String {
        if (forDaemon) return command ?: "exec /bin/sh"
        return "ulimit -t $cpuSeconds || exit 125; " +
            if (command == null) "exec /bin/sh" else command
    }
    fun json() = JSONObject().put("cpu_seconds", cpuSeconds).put("memory_mb", memoryMb).put("max_shells", maxShells)
}
