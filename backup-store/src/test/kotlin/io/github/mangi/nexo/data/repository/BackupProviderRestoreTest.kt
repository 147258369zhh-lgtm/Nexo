package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.db.ProviderEntity
import io.github.mangi.nexo.data.model.ProviderAuthModes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BackupProviderRestoreTest {
    @Test
    fun pendingOAuthRestoreDropsBothKeyFieldsAndDisablesConnectionBeforeCleanup() {
        val provider = ProviderEntity(
            id = "oauth", type = "openai", name = "Test", baseUrl = "",
            isEnabled = true, isBuiltIn = false, sortOrder = 1, systemPrompt = null,
            customHeadersJson = "{}", customBodyJson = "{}", createdAt = 0, endpointMode = "",
            hostedWebSearchEnabled = false, anthropicVersion = "",
            authMode = ProviderAuthModes.OPENAI_CHATGPT, apiKey = "ignored", apiKeyCiphertext = "ignored",
        )
        val pending = provider.forDatabaseRestore(ProviderApiKeyCipher { error("OAuth must not access the keystore") })
        assertEquals(provider.id, pending.id)
        assertEquals(ProviderAuthModes.API_KEY, pending.authMode)
        assertEquals("", pending.apiKey)
        assertEquals("", pending.apiKeyCiphertext)
        assertFalse(pending.isEnabled)
    }
}
