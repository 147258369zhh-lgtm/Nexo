package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import org.junit.Assert.*
import org.junit.Test

class McpPortableExportTest {
    private val http = McpServerSetting("one", "server", "https://example.org/mcp")
    private val local = http.copy(transportType = McpTransportType.STDIO, stdioCommand = "node")

    @Test fun exportDoesNotPublishCredentialsOrAnUnusedStdioEndpoint() {
        for (item in listOf(
            http.copy(url = "https://user:fixture@example.org/rpc"),
            http.copy(url = http.url + "?api_key=fixture"),
            http.copy(launchCommand = "API_KEY=fixture node app.js"),
            local.copy(stdioArguments = listOf("app.js", "--token", "fixture")),
            local.copy(stdioArguments = listOf("-H", "Authorization: Bearer fixture")),
        )) {
            val error = assertThrows(McpPortableConfigException::class.java) { McpPortableCodec.encode(listOf(item)) }
            assertFalse(error.message.orEmpty().contains("fixture"))
        }
        val exported = McpPortableCodec.encode(listOf(local.copy(url = http.url + "?token=fixture")))
        assertFalse(exported.contains("fixture"))
        assertEquals("node", McpPortableCodec.decode(exported).connections.single().stdioCommand)
    }

    @Test fun exportNeverSilentlyDropsConnectionsOrTruncatesACommand() {
        assertThrows(McpPortableConfigException::class.java) {
            McpPortableCodec.encode(List(McpPortableCodec.MAX_CONNECTIONS + 1) { http.copy(url = http.url + "/" + it) })
        }
        assertThrows(McpPortableConfigException::class.java) {
            McpPortableCodec.encode(listOf(http.copy(launchCommand = "x".repeat(8_001))))
        }
        assertThrows(McpPortableConfigException::class.java) {
            McpPortableCodec.encode(listOf(local.copy(stdioArguments = List(64) { "字".repeat(2_000) })))
        }
    }
}
