package io.github.mangi.nexo.agent.device

import java.io.IOException

/** Shared network, speech and model failure signal. No permission lookup or retry policy. */
class LocalNetworkAccessException(message: String, cause: IOException? = null) : IOException(message, cause) {
    companion object { const val CODE = "LOCAL_NETWORK_PERMISSION_REQUIRED" }
}
