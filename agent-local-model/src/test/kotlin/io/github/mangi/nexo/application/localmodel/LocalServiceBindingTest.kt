package io.github.mangi.nexo.application.localmodel

import io.github.mangi.nexo.data.repository.LocalModelServiceDiscovery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalServiceBindingTest {
    @Test fun discoverySkipsUnavailableAndEmptyEndpointsAndBindsOnlyTheBestMatch() = runBlocking {
        val probes = mutableListOf<String>()
        val bindings = mutableListOf<Pair<String, String>>()
        val label = attachLocalService("Qwen Instruct", { url ->
            probes.add(url)
            when (probes.size) {
                1 -> throw java.io.IOException("offline")
                2 -> LocalModelServiceDiscovery(emptyList(), 0, url)
                else -> LocalModelServiceDiscovery(listOf("llama", "qwen-small"), 0, url)
            }
        }) { endpoint, id -> bindings.add(endpoint to id) }

        assertEquals(listOf(
            "http://127.0.0.1:11434/v1",
            "http://127.0.0.1:1234/v1",
            "http://127.0.0.1:8080/v1",
        ), probes)
        assertEquals(listOf(probes.last() to "qwen-small"), bindings)
        assertEquals("llama.cpp · qwen-small", label)
    }

    @Test fun cancellationDuringBindingDoesNotProbeAnotherEndpoint() = runBlocking {
        var calls = 0
        val cancelled = CancellationException("user")
        val result = runCatching {
            attachLocalService("model", { url ->
                calls++
                LocalModelServiceDiscovery(listOf("model"), 0, url)
            }) { _, _ -> throw cancelled }
        }
        assertSame(cancelled, result.exceptionOrNull())
        assertEquals(1, calls)
    }

    @Test fun failureReturnsTheLastBindingErrorAfterAllServicesWereTried() = runBlocking {
        val errors = mutableListOf<Exception>()
        val result = runCatching {
            attachLocalService("model", { url -> LocalModelServiceDiscovery(listOf("model"), 0, url) }) { url, _ ->
                throw IllegalStateException(url).also { errors.add(it) }
            }
        }
        assertEquals(3, errors.size)
        assertSame(errors.last(), result.exceptionOrNull())
    }
}
