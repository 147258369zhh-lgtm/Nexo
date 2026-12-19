package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.CustomBody
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderAuthModes
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderModelEditsTest {
    @Test fun changingOriginCannotTransferTheSavedKeyOrAccount() {
        val provider = CustomProviderSetting("id", "Test", "https://example.invalid/v1", apiKey = "old")
        val other = provider.copy(baseUrl = "https://second.invalid/v1")
        requireSafeConnectionUpdate(provider, provider.copy(baseUrl = "https://EXAMPLE.invalid:443/v2"))
        requireSafeConnectionUpdate(provider, other.copy(apiKey = "new"))
        listOf(other, other.copy(apiKey = " old "), provider.copy(baseUrl = "http://example.invalid/v1"),
            provider.copy(baseUrl = "https://example.invalid:8443/v1")).forEach { changed ->
            assertThrows(IllegalArgumentException::class.java) { requireSafeConnectionUpdate(provider, changed) }
        }
        val oauth = provider.copy(authMode = ProviderAuthModes.OPENAI_CHATGPT, apiKey = "")
        assertThrows(IllegalArgumentException::class.java) {
            requireSafeConnectionUpdate(oauth, oauth.copy(baseUrl = other.baseUrl))
        }
    }

    @Test fun explicitKeyReplacementDoesNotAuthorizeMovingPrivateOverrides() {
        val provider = CustomProviderSetting("id", "Test", "https://example.invalid/v1", apiKey = "old")
        val headers = listOf(CustomHeader("Authorization", "private"))
        val body = listOf(CustomBody("account", JsonPrimitive("private")))
        val model = Model("row", "wire", "Chat")
        listOf(
            provider.copy(customHeaders = headers),
            provider.copy(customBody = body),
            provider.copy(systemPrompt = "private"),
            provider.copy(models = listOf(model.copy(customHeaders = headers))),
            provider.copy(models = listOf(model.copy(customBody = body))),
        ).forEach { current ->
            requireSafeConnectionUpdate(current, current.copy(apiKey = "new"))
            assertThrows(IllegalArgumentException::class.java) {
                requireSafeConnectionUpdate(current, current.copy(baseUrl = "https://second.invalid", apiKey = "new"))
            }
        }
    }

    @Test fun localIdsAreUniqueAcrossProvidersAndNamesAreDeduplicated() {
        val first = newProviderModels(emptyList(), listOf("chat", "CHAT", " chat ")).single()
        val second = newProviderModels(emptyList(), listOf("chat")).single()
        assertNotEquals(first.id, second.id)
        assertNotEquals(first.id, first.modelId)
        assertEquals("chat", first.modelId)
        assertEquals(first.modelId, second.modelId)
        assertTrue(newProviderModels(listOf(first), listOf("chat", first.id)).isEmpty())
    }

    @Test fun batchDeletePrefersExactRowKeysBeforeMatchingWireNames() {
        val existing = listOf(
            Model("wire", "a", "A"),
            Model("keep", "WIRE", "Keep"),
            Model("remove", "third", "Third"),
        )
        assertEquals(setOf("wire", "remove"), selectedModelRows(existing, setOf("wire", "THIRD")))
        assertEquals(setOf("keep"), selectedModelRows(existing, setOf("WIRE")))
    }

    @Test fun discoveryKeepsLocalOverridesDeduplicatesRemoteNamesAndRespectsEnableLimit() {
        val local = Model("stored", "chat", "Custom", isEnabled = false, sortOrder = 5)
        val new = Model("stored", "new", "New")
        val merged = mergeDiscoveredModels(
            listOf(local), listOf(local.copy(modelId = "CHAT"), new, new.copy(modelId = "NEW"), Model("2", "more", "More")),
            emptySet(), 1,
        )
        assertEquals(listOf("chat", "new", "more"), merged.map { it.modelId })
        assertEquals(local, merged.first())
        assertNotEquals("stored", merged[1].id)
        assertTrue(merged[1].isEnabled)
        assertFalse(merged.last().isEnabled)
        assertEquals(listOf(5, 6, 7), merged.map { it.sortOrder })
    }
}
