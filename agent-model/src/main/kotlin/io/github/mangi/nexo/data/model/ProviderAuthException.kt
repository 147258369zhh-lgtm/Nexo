package io.github.mangi.nexo.data.model

class ProviderAuthException(val code: String, message: String) : RuntimeException(message)
