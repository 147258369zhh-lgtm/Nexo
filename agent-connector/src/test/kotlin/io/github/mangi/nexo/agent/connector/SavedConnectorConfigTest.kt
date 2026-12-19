package io.github.mangi.nexo.agent.connector

import org.junit.Assert.assertThrows
import org.junit.Test

class SavedConnectorConfigTest {
    @Test fun requiresProtocolTargetAndValidCredentialBinding() {
        val config = SavedConnectorConfig("one", "One", "jsonrpc", endpoint = "https://example.test")
        config.validate()
        for (invalid in listOf(
            config.copy(endpoint = ""),
            config.copy(protocol = "unix_socket"),
            config.copy(vaultEntryId = "id\nother"),
            config.copy(credentialRevision = -1L),
        )) {
            assertThrows(IllegalArgumentException::class.java) { invalid.validate() }
        }
    }
}
