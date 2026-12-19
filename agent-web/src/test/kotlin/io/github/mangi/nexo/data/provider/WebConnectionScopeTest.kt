package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.data.model.CustomWebFetchConfig
import io.github.mangi.nexo.data.model.CustomWebSearchConfig
import io.github.mangi.nexo.data.model.WebToolsSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import io.github.mangi.nexo.data.model.WebToolBackend
import io.github.mangi.nexo.data.model.WebToolsCredentials
import io.github.mangi.nexo.data.repository.WebToolsValidationFailure
import io.github.mangi.nexo.data.repository.validateWebToolsConfiguration
import org.junit.Assert.assertThrows

class WebConnectionScopeTest {
    @Test fun validateSharedCredentialAfterEndpointOrAccountChanges() {
        val settings = WebToolsSettings(
            searchBackend = WebToolBackend.CUSTOM,
            fetchBackend = WebToolBackend.CUSTOM,
            customSearch = CustomWebSearchConfig(url = "https://example.com/search?q={{query}}"),
            customFetch = CustomWebFetchConfig(url = "https://example.com/read?url={{url}}"),
            customFetchSearchAccountOrigin = "https://example.com/",
        )
        val credentials = WebToolsCredentials(customSearchApiKey = "fixture")
        validateWebToolsConfiguration(settings, credentials, false)
        assertThrows(WebToolsValidationFailure::class.java) {
            validateWebToolsConfiguration(settings, WebToolsCredentials(), false)
        }
        assertThrows(WebToolsValidationFailure::class.java) {
            val other = settings.customFetch.copy(url = "https://other.example/read")
            validateWebToolsConfiguration(settings.copy(customFetch = other), credentials, false)
        }
    }

    @Test fun shareOnlySameFixedHttpsOriginAndBearerMode() {
        val settings = WebToolsSettings(
            customSearch = CustomWebSearchConfig(url = "https://example.com/search?q={{query}}"),
            customFetch = CustomWebFetchConfig(url = "https://example.com/read?url={{url}}"),
        )
        assertEquals("https://example.com/", webSearchReadSharedOrigin(settings))
        for (target in listOf("https://other.example/read", "http://example.com/read", "https://example.com:444/read",
                "https://{{url}}/read", "https://example.com@other.example/read", "https://example.com\\@other.example/read")) {
            assertNull(target, webSearchReadSharedOrigin(settings.copy(customFetch = settings.customFetch.copy(url = target))))
        }
        assertNull(webSearchReadSharedOrigin(settings.copy(customFetch = settings.customFetch.copy(headersText = "Authorization: separate"))))
    }
}
