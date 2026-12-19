package io.github.mangi.nexo.agent.capability

import android.app.Application
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.data.repository.McpSecretStore
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ApiConnectorAuthorizationTest {
    private val app = RuntimeEnvironment.getApplication()
    private val store = ApiConnectorStore(app)
    private val secrets = McpSecretStore(app, { "test key unavailable" }) {
        SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    }
    private val key = apiConnectorSecretKey("bound")
    private val connector = ApiConnectorDefinition(
        "bound", "Bound", baseUrl = "https://api.example.org/v1",
        authType = ApiConnectorAuthType.BEARER, sourceUrl = "https://spec.example.org/spec",
        allowPrivateEndpoints = true,
    )
    private val oauth = connector.copy(
        authType = ApiConnectorAuthType.OAUTH2,
        oauth = ApiOAuth2Configuration("https://auth.example.org/start", "https://auth.example.org/token", "client"),
    )
    private val grant = JSONObject().put("accessToken", "fixture").put("refreshToken", "refresh")
        .put("clientSecret", "confidential").toString()

    @Before fun reset() {
        store.save(emptyList())
        secrets.clear(key)
    }

    private fun service(target: String = connector.baseUrl, onFetch: () -> Unit = {}): ApiConnectorService {
        val spec = """{"openapi":"3.0.0","servers":[{"url":"$target"}],"paths":{"/read":{"get":{"operationId":"read"}}}}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            onFetch()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(spec.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return ApiConnectorService(
            app, client, store, secrets, vaultRepository = CredentialVaultRepository(dao = { error("unexpected vault") }),
            recipientCurrent = { true },
        )
    }

    @Test fun switchingAwayFromOAuthNeverReusesTheBundleAsAnApiKey() {
        store.upsert(oauth)
        secrets.setBearerToken(key, grant)
        val service = service()
        for (mode in listOf(ApiConnectorAuthType.HEADER, ApiConnectorAuthType.BEARER)) {
            assertEquals("CREDENTIAL_REQUIRED", assertThrows(ApiConnectorException::class.java) {
                service.updateConnectorConfig("bound", "Bound", mode, "X-Key")
            }.code)
            assertEquals(oauth, store.load().single())
            assertEquals(grant, secrets.bearerToken(key))
        }
        service.updateConnectorConfig("bound", "Bound", ApiConnectorAuthType.HEADER, "X-Key", "new")
        service.updateConnectorConfig("bound", "Renamed", ApiConnectorAuthType.HEADER, "X-Key")
        assertEquals("new", secrets.bearerToken(key))
    }

    @Test fun staleCredentialInputCannotBindAfterConnectorReplacement() {
        store.upsert(connector)
        val stale = store.load().single()
        val service = service()
        store.upsert(connector.copy(baseUrl = "https://replacement.example.org/v2"))
        val failure = assertThrows(ApiConnectorException::class.java) {
            service.updateCredential(stale, "stale-token")
        }
        assertEquals("CONNECTOR_CHANGED", failure.code)
        assertNull(secrets.bearerToken(key))
        assertEquals("https://replacement.example.org/v2", store.load().single().baseUrl)
    }

    @Test fun staleCredentialInputCannotSurviveAuthModeSwitch() {
        store.upsert(connector)
        val stale = store.load().single()
        val service = service()
        service.updateConnectorConfig("bound", "Bound", ApiConnectorAuthType.HEADER, "X-Key", "replacement")
        val switched = store.load().single()
        assertEquals(ApiConnectorAuthType.HEADER, switched.authType)
        assertThrows(ApiConnectorException::class.java) {
            service.updateCredential(stale, "old-token")
        }
        assertEquals("replacement", secrets.bearerToken(key))
    }

    @Test fun lateDownloadCannotReviveDeletedOrDisabledConnections() {
        store.upsert(connector)
        for (remove in listOf(false, true)) {
            val service = service {
                if (remove) store.delete("bound") else store.upsert(connector.copy(enabled = false))
            }
            assertEquals("CONNECTOR_CHANGED", assertThrows(ApiConnectorException::class.java) {
                runBlocking { service.reimportOpenApi("bound") }
            }.code)
            if (remove) assertTrue(store.load().isEmpty()) else assertEquals(false, store.load().single().enabled)
        }
    }

    @Test fun boundGrantNeverMovesToAnotherOriginAndPathChangesStayAllowed() {
        for (source in listOf(connector, connector.copy(authType = ApiConnectorAuthType.HEADER), oauth)) {
            store.upsert(source)
            secrets.setBearerToken(key, if (source == oauth) grant else "token")
            for (target in listOf("https://other.example.org", "http://api.example.org", "https://api.example.org:8443")) {
                assertEquals("CREDENTIAL_ORIGIN_CHANGED", assertThrows(ApiConnectorException::class.java) {
                    runBlocking { service(target).reimportOpenApi("bound") }
                }.code)
                assertEquals(source, store.load().single())
            }
            runBlocking { service("https://API.example.org:443/v2").reimportOpenApi("bound") }
            assertTrue(store.load().single().baseUrl.endsWith("/v2"))
        }
    }

    @Test fun disconnectedOrAnonymousConnectionCanAdoptANewOrigin() {
        for (source in listOf(connector, oauth, connector.copy(authType = ApiConnectorAuthType.NONE))) {
            store.upsert(source)
            runBlocking { service("https://other.example.org").reimportOpenApi("bound") }
            assertEquals("https://other.example.org", store.load().single().baseUrl)
            assertNull(secrets.encryptedSnapshot(key))
        }
    }
}
