package io.github.mangi.nexo.agent.device

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentFileImportNameTest {
    @Test
    fun importNameIsOneComponentAndPreservesShortExtensionWhenTruncated() {
        assertEquals("a_b_c", AgentFileReferenceGateway.safeImportName("a/b\\c"))
        assertEquals("imported-file", AgentFileReferenceGateway.safeImportName(".."))
        assertEquals("x".repeat(76) + ".pdf", AgentFileReferenceGateway.safeImportName("x".repeat(200) + ".pdf"))
    }
}
