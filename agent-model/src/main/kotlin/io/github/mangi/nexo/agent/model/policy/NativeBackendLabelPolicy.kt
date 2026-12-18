package io.github.mangi.nexo.agent.model.policy

object NativeBackendLabelPolicy {
    fun normalize(backend: String): String {
        val lower = backend.trim().lowercase()
        return when {
            "npu" in lower || "hexagon" in lower || "qnn" in lower -> "npu"
            "gpu" in lower || "opencl" in lower -> "gpu"
            lower.startsWith("cpu") -> lower
            else -> lower.ifBlank { "unknown" }
        }
    }
}
