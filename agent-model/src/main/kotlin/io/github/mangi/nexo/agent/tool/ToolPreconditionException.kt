package io.github.mangi.nexo.agent.tool

class ToolPreconditionException(
    val code: String,
    message: String,
) : IllegalArgumentException(message)
