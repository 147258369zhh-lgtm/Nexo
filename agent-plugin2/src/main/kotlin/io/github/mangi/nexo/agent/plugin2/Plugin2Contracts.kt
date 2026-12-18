package io.github.mangi.nexo.agent.plugin2

open class Plugin2InvocationDenied(
    message: String,
    val code: String = "PLUGIN2_INVOCATION_DENIED",
) : IllegalStateException(message)
