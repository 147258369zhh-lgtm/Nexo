package io.github.mangi.nexo.agent.device

enum class RootCommandRevocation(val code: String, val outcomeUnknown: Boolean, val message: String) {
    BEFORE_DISPATCH("ROOT_REVOKED", false, "Root 授权已撤销，命令未发送。"),
    AFTER_DISPATCH("ROOT_OUTCOME_UNKNOWN", true, "Root 授权已撤销，命令结果未知。请先核对状态，避免重试。"),
}

/** Only managed Root processes register here. A new grant uses a different lifetime. */
class RootExecutionLifetime {
    @Volatile var isRevoked = false
        private set

    private val processes = mutableSetOf<Process>()

    @Synchronized
    fun register(process: Process): Boolean {
        if (isRevoked) return false
        processes.add(process)
        return true
    }

    @Synchronized
    fun unregister(process: Process) {
        processes.remove(process)
    }

    @Synchronized
    fun revoke(): List<Process> {
        isRevoked = true
        return processes.toList().also { processes.clear() }
    }
}
