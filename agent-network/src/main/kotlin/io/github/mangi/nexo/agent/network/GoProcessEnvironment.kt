package io.github.mangi.nexo.agent.network

object GoProcessEnvironment {
    const val MEMORY_LIMIT = "64MiB"
    const val GC_PERCENT = "50"

    fun applyTo(environment: MutableMap<String, String>) {
        environment["GOMEMLIMIT"] = MEMORY_LIMIT
        environment["GOGC"] = GC_PERCENT
    }
}
