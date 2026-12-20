package io.github.mangi.nexo.application.model

import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelCatalogCredentialsTest {
    @Test fun enabledModelsKeepProviderOrderAndRequireExplicitCredentialReadiness() {
        val first = Model("key", "model", "name")
        val provider = OpenAiCompatibleProviderSetting("p", "name", "", models = listOf(
            first.copy(id = "disabled", isEnabled = false), first, first.copy(id = "second"),
        ))
        val snapshot = ModelCatalogSnapshot(
            providers = listOf(
                provider.copy(id = "unknown"), provider.copy(id = "off", isEnabled = false),
                provider, provider.copy(id = "denied"), provider.copy(id = "last"),
            ),
            credentialReady = mapOf("off" to true, "p" to true, "denied" to false, "last" to true),
        )
        assertEquals(listOf("p/key", "p/second", "last/key", "last/second"),
            snapshot.enabledModelsWithCredentials().map { it.provider.id + "/" + it.model.id }.toList())
    }
}
