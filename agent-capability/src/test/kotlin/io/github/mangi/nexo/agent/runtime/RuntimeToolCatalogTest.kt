package io.github.mangi.nexo.agent.runtime

import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeToolCatalogTest {
    private val warnings = mutableListOf<String>()
    private val catalog = RuntimeToolCatalog(
        bindMcp = { error("unexpected binding") },
        currentController = { error("unexpected controller lookup") },
        recipientCurrent = { error("unexpected recipient lookup") },
        apiService = { error("unexpected API lookup") },
        dao = { error("unexpected peer lookup") },
        custodian = { error("unexpected secret lookup") },
        warn = { key, _ -> warnings += key },
    )

    @Test fun localOnlyDoesNotLoadExternalInventories() {
        val run = RunLifecycle().apply { requireOnDeviceProcessing() }
        var loads = 0
        runBlocking {
            catalog.load(RuntimeEnvironment.getApplication(), run) {
                loads++
                error("unexpected MCP lookup")
            }
        }
        assertEquals(0, loads)
        assertEquals(emptyList<String>(), warnings)
    }

    @Test fun cancellationStopsDiscoveryBeforeOtherConnectors() {
        val cancellation = CancellationException("stop")
        assertSame(cancellation, assertThrows(CancellationException::class.java) {
            runBlocking { catalog.load(RuntimeEnvironment.getApplication(), RunLifecycle()) { throw cancellation } }
        })
        assertEquals(emptyList<String>(), warnings)
    }

    @Test fun ordinaryFailuresAreReportedIndependentlyInLoadOrder() {
        runBlocking {
            catalog.load(RuntimeEnvironment.getApplication(), RunLifecycle()) { error("MCP unavailable") }
        }
        assertEquals(
            listOf("mcp", "api", "a2a", "mail", "cloud_drive").map { "agent_" + it + "_snapshot_failed" },
            warnings,
        )
    }
}
