package io.github.mangi.nexo.agent.capability

class ApiConnectorException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
