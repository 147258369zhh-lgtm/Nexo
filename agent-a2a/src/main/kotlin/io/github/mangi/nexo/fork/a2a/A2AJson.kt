package io.github.mangi.nexo.fork.a2a

import kotlinx.serialization.json.Json

val A2A_JSON = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}
