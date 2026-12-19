package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpProtocolMode
import java.net.InetAddress
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.Challenge
import okhttp3.FormBody
import okhttp3.Request
import okio.Buffer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpOAuthClientTest {
    @Test fun discoveryUsesChallengeAndValidatesBothBindings() = runBlocking {
        val wire = Fixture()
        val client = McpOAuthClient(wire)
        val challenge = Challenge("Bearer", mapOf("resource_metadata" to PRM, "scope" to "tools:read tools:write"))
        wire.replies[RESOURCE] = McpOAuthResponse(401, challenges = listOf(challenge))
        val provider = client.discover(RESOURCE, registration, client.probe(RESOURCE))
        assertEquals(listOf(RESOURCE, PRM, ASM), wire.requests.map { it.url.toString() })
        assertEquals("POST", wire.requests.first().method)
        assertEquals("tools/list", wire.requests.first().header("Mcp-Method"))
        assertEquals(McpProtocolMode.LATEST, wire.requests.first().header("MCP-Protocol-Version"))
        assertTrue(wire.requests.all { it.header("Authorization") == null && it.header("Cookie") == null })
        assertEquals(listOf("tools:read", "tools:write"), provider.defaultScopes)
        assertEquals(ISSUER, provider.binding.issuer)
        assertEquals(RESOURCE, provider.binding.resource)
        assertEquals(TOKEN, provider.binding.tokenEndpoint.toString())
    }

    @Test fun automaticRegistrationBindsUniqueLoopbackAndUsesNexoIdentity(): Unit = runBlocking {
        val wire = Fixture()
        val client = McpOAuthClient(wire)
        val endpoint = "https://as.example/register"
        val redirect = "http://127.0.0.1:48195/oauth/mcp/test-attempt"
        wire.replies[ASM] = McpOAuthResponse(200, authMetadata().dropLast(1) + ",\"registration_endpoint\":\"$endpoint\"}")
        wire.replies[endpoint] = McpOAuthResponse(201, """{"client_id":"nexo-registered","redirect_uris":["$redirect"],"token_endpoint_auth_method":"none"}""")
        val challenge = listOf(Challenge("Bearer", mapOf("resource_metadata" to PRM)))
        val provider = client.discoverAndRegister(RESOURCE, redirect, challenge)
        val register = wire.requests.last()
        assertEquals(endpoint, register.url.toString())
        assertEquals("POST", register.method)
        val registrationBody = Json.parseToJsonElement(Buffer().also { register.body!!.writeTo(it) }.readUtf8()).jsonObject
        assertEquals("Nexo", registrationBody["client_name"]?.jsonPrimitive?.content)
        assertEquals("none", registrationBody["token_endpoint_auth_method"]?.jsonPrimitive?.content)
        val attempt = client.begin(provider)
        assertEquals(redirect, attempt.authorizationUrl.queryParameter("redirect_uri"))
        assertEquals("nexo-registered", attempt.authorizationUrl.queryParameter("client_id"))
        val callback = "$redirect?state=${attempt.state}&code=allowed"
        expect(McpOAuthError.INVALID_CALLBACK) { client.complete(attempt, callback.replace("test-attempt", "other-attempt")) }
        assertEquals(RESOURCE, client.complete(attempt, callback).binding.resource)
        expect(McpOAuthError.USED_ATTEMPT) { client.complete(attempt, callback) }
        assertEquals(1, wire.requests.count { it.url.toString() == TOKEN })
        wire.replies[endpoint] = McpOAuthResponse(400, """{"error":"invalid_client_metadata"}""")
        expect(McpOAuthError.REGISTRATION_REJECTED) { client.discoverAndRegister(RESOURCE, redirect, challenge) }
    }

    @Test fun probeFallsBackToLegacyInitializeWithoutSendingCredentials() = runBlocking {
        val requests = mutableListOf<Request>()
        val challenge = Challenge("Bearer", mapOf("resource_metadata" to PRM))
        val client = McpOAuthClient(McpOAuthTransport { request ->
            requests += request
            when (request.header("Mcp-Method")) {
                "tools/list" -> McpOAuthResponse(400)
                "initialize" -> McpOAuthResponse(401, challenges = listOf(challenge))
                else -> error("Unexpected probe")
            }
        })
        assertEquals(listOf(challenge), client.probe(RESOURCE))
        assertEquals(listOf("tools/list", "initialize"), requests.map { it.header("Mcp-Method") })
        assertEquals(listOf(McpProtocolMode.LATEST, McpProtocolMode.LEGACY), requests.map { it.header("MCP-Protocol-Version") })
        assertTrue(requests.all { it.header("Authorization") == null && it.header("Cookie") == null })
    }

    @Test fun discoveryFallsBackToRootResourceAndPathAppendedOidcMetadata() = runBlocking {
        val wire = Fixture()
        val rootPrm = "https://mcp.example/.well-known/oauth-protected-resource"
        val oidc = "$ISSUER/.well-known/openid-configuration"
        wire.replies[PRM] = McpOAuthResponse(404)
        wire.replies[rootPrm] = McpOAuthResponse(200, resourceMetadata())
        wire.replies[ASM] = McpOAuthResponse(404)
        wire.replies[oidc] = McpOAuthResponse(200, authMetadata())
        val provider = McpOAuthClient(wire).discover(RESOURCE, registration)
        assertEquals(listOf(PRM, rootPrm, ASM, "https://as.example/.well-known/openid-configuration/tenant", oidc),
            wire.requests.map { it.url.toString() })
        assertEquals(listOf("tools:read"), provider.defaultScopes)
    }

    @Test fun discoveryRejectsWrongResourceWrongIssuerAndMissingS256() = runBlocking {
        val wire = Fixture()
        val client = McpOAuthClient(wire)
        wire.replies[PRM] = McpOAuthResponse(200, resourceMetadata(resource = "$RESOURCE/other"))
        expect(McpOAuthError.RESOURCE_MISMATCH) { client.discover(RESOURCE, registration) }
        assertEquals(listOf(PRM), wire.requests.map { it.url.toString() })
        wire.replies[PRM] = McpOAuthResponse(200, resourceMetadata(issuer = "https://other.example"))
        expect(McpOAuthError.ISSUER_MISMATCH) { client.discover(RESOURCE, registration) }
        wire.replies[PRM] = McpOAuthResponse(200, resourceMetadata())
        wire.replies[ASM] = McpOAuthResponse(200, authMetadata(issuer = "$ISSUER/"))
        expect(McpOAuthError.ISSUER_MISMATCH) { client.discover(RESOURCE, registration) }
        wire.replies[ASM] = McpOAuthResponse(200, authMetadata(pkce = "plain"))
        expect(McpOAuthError.UNSUPPORTED_PROVIDER) { client.discover(RESOURCE, registration) }
        assertTrue(wire.requests.none { it.method == "POST" })
    }

    @Test fun nativeCallbackRequiresExactRouteStateAndIssuerBeforeSingleCodeExchange() = runBlocking {
        val wire = Fixture()
        val client = McpOAuthClient(wire, clock = { 20_000L })
        val provider = client.discover(RESOURCE, registration)
        val attempt = client.begin(provider)
        val url = attempt.authorizationUrl
        val state = checkNotNull(url.queryParameter("state"))
        assertNotEquals(state, client.begin(provider).authorizationUrl.queryParameter("state"))
        assertEquals(NEXO_MCP_OAUTH_REDIRECT_URI, url.queryParameter("redirect_uri"))
        assertEquals(RESOURCE, url.queryParameter("resource"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        assertNull(url.queryParameter("code_verifier"))
        val correct = callback(state)
        expect(McpOAuthError.INVALID_CALLBACK) { client.complete(attempt, correct.replace("//oauth/", "//other/")) }
        expect(McpOAuthError.INVALID_CALLBACK) { client.complete(attempt, correct + "&%73tate=$state") }
        expect(McpOAuthError.INVALID_CALLBACK) { client.complete(attempt, correct + "#fragment") }
        expect(McpOAuthError.INVALID_CALLBACK) { client.complete(attempt, callback("other")) }
        expect(McpOAuthError.ISSUER_MISMATCH) { client.complete(attempt, callback(state, "$ISSUER/")) }
        assertTrue(wire.requests.none { it.method == "POST" })

        // Pre-registered providers that omit RFC 9207 iss succeed when authorization_response_iss_parameter_supported is absent.
        val withoutIssAttempt = client.begin(provider)
        val withoutIssCredential = client.complete(withoutIssAttempt, callback(withoutIssAttempt.state, null))
        assertEquals("Bearer current-access", withoutIssCredential.bearerAuthorization(RESOURCE, 20_001L))
        wire.requests.removeAt(wire.requests.lastIndex)

        val credential = client.complete(attempt, correct)
        val tokenRequest = wire.requests.last()
        val form = tokenRequest.form()
        assertEquals(TOKEN, tokenRequest.url.toString())
        assertEquals("test+code&more", form["code"])
        assertEquals("authorization_code", form["grant_type"])
        assertEquals("nexo-public", form["client_id"])
        assertEquals(RESOURCE, form["resource"])
        assertEquals(NEXO_MCP_OAUTH_REDIRECT_URI, form["redirect_uri"])
        assertFalse("client_secret" in form)
        assertNull(tokenRequest.header("Authorization"))
        val pkce = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
            .digest(checkNotNull(form["code_verifier"]).toByteArray(Charsets.US_ASCII)))
        assertEquals(pkce, url.queryParameter("code_challenge"))
        assertEquals("Bearer current-access", credential.bearerAuthorization(RESOURCE, 20_001L))
        assertNull(credential.bearerAuthorization("$RESOURCE/sibling", 20_001L))
        assertNull(credential.bearerAuthorization(RESOURCE, 80_000L))
        assertFalse(credential.toString().contains("current-access"))
        expect(McpOAuthError.USED_ATTEMPT) { client.complete(attempt, correct) }
        assertEquals(1, wire.requests.count { it.method == "POST" })
    }

    @Test fun deniedAndExpiredAttemptsDoNotSendTokensOrLeakCallbackFields() = runBlocking {
        val wire = Fixture()
        var time = 1L
        val client = McpOAuthClient(wire, clock = { time })
        val provider = client.discover(RESOURCE, registration)
        val denied = client.begin(provider)
        val state = denied.authorizationUrl.queryParameter("state")
        val failure = expect(McpOAuthError.AUTHORIZATION_DENIED) {
            client.complete(denied, "$NEXO_MCP_OAUTH_REDIRECT_URI?state=$state&iss=${enc(ISSUER)}&error=access_denied&error_description=never-print")
        }
        assertFalse(failure.message.orEmpty().contains("never-print"))
        val expired = client.begin(provider)
        time += MCP_OAUTH_ATTEMPT_AGE_MILLIS + 1
        expect(McpOAuthError.EXPIRED_ATTEMPT) { client.complete(expired, callback(expired.state)) }
        assertTrue(wire.requests.none { it.method == "POST" })
    }

    @Test fun refreshUsesBoundEndpointAndResourceAndSupportsRfc6749NonRotatingProviders(): Unit = runBlocking {
        val wire = Fixture()
        val client = McpOAuthClient(wire)
        val provider = client.discover(RESOURCE, registration)
        val attempt = client.begin(provider)
        val old = client.complete(attempt, callback(attempt.state))
        val changed = client.discover(RESOURCE, registration.copy(clientId = "different-nexo-registration"))
        expect(McpOAuthError.BINDING_MISMATCH) { client.refresh(changed, old) }
        assertEquals(1, wire.requests.count { it.method == "POST" })

        // Non-rotating provider echoing the same refresh_token succeeds per RFC 6749 §6.
        val sameRefresh = client.refresh(provider, old)
        assertTrue(sameRefresh.canRefresh)
        assertEquals("initial-refresh", sameRefresh.refreshToken)

        // Rotating provider issuing a new refresh_token replaces the stored refresh_token.
        wire.replies[TOKEN] = McpOAuthResponse(200, token("rotated-refresh"))
        val refreshed = client.refresh(provider, old)
        assertTrue(refreshed.canRefresh)
        assertEquals("rotated-refresh", refreshed.refreshToken)
        assertEquals(mapOf("grant_type" to "refresh_token", "refresh_token" to "initial-refresh", "resource" to RESOURCE,
            "client_id" to "nexo-public"), wire.requests.last().form())

        // Non-rotating provider omitting refresh_token preserves previously stored refresh_token.
        wire.replies[TOKEN] = McpOAuthResponse(200, """{"access_token":"access-only","token_type":"Bearer","expires_in":120}""")
        val omittedRefresh = client.refresh(provider, refreshed)
        assertTrue(omittedRefresh.canRefresh)
        assertEquals("rotated-refresh", omittedRefresh.refreshToken)
        assertEquals("Bearer access-only", omittedRefresh.bearerAuthorization(RESOURCE))

        // Blank or JSON-null refresh_token also preserves previously stored refresh_token.
        wire.replies[TOKEN] = McpOAuthResponse(200, """{"access_token":"access-blank","token_type":"Bearer","refresh_token":"   "}""")
        val blankRefresh = client.refresh(provider, omittedRefresh)
        assertEquals("rotated-refresh", blankRefresh.refreshToken)
        wire.replies[TOKEN] = McpOAuthResponse(200, """{"access_token":"access-null","token_type":"Bearer","refresh_token":null}""")
        val nullRefresh = client.refresh(provider, blankRefresh)
        assertEquals("rotated-refresh", nullRefresh.refreshToken)

        // Actual invalid_grant still requires reauthorization so repository wipes stale tokens.
        wire.replies[TOKEN] = McpOAuthResponse(400, """{"error":"invalid_grant"}""")
        expect(McpOAuthError.REAUTHORIZATION_REQUIRED) { client.refresh(provider, refreshed) }

        // Credential with no stored refresh_token cannot refresh.
        val noRefresh = oauthCredential(provider.binding, "access-no-refresh", null, null, listOf("tools:read"))
        expect(McpOAuthError.REAUTHORIZATION_REQUIRED) { client.refresh(provider, noRefresh) }
    }

    @Test fun nativeCallbackRequiresIssuerWhenServerAdvertisesRfc9207() = runBlocking {
        val wire = Fixture()
        wire.replies[ASM] = McpOAuthResponse(200, authMetadata().dropLast(1) + ""","authorization_response_iss_parameter_supported":true}""")
        val client = McpOAuthClient(wire, clock = { 20_000L })
        val provider = client.discover(RESOURCE, registration)
        assertTrue(provider.requiresIssuerInCallback)
        val attempt = client.begin(provider)
        expect(McpOAuthError.ISSUER_MISMATCH) { client.complete(attempt, callback(attempt.state, null)) }
        assertEquals("Bearer current-access", client.complete(attempt, callback(attempt.state, ISSUER)).bearerAuthorization(RESOURCE, 20_001L))
    }

    @Test fun preregisteredClientSecretIsSentInTokenExchangeWithoutLeakingInToString() = runBlocking {
        val wire = Fixture()
        wire.replies[ASM] = McpOAuthResponse(200, """{"issuer":"$ISSUER","authorization_endpoint":"https://as.example/authorize","token_endpoint":"$TOKEN","code_challenge_methods_supported":["S256"],"response_types_supported":["code"],"token_endpoint_auth_methods_supported":["client_secret_post"]}""")
        val confidential = McpOAuthRegistration(ISSUER, "domestic-client", clientSecret = "top-secret-value")
        assertFalse(confidential.toString().contains("top-secret-value"))
        val client = McpOAuthClient(wire, clock = { 20_000L })
        val provider = client.discover(RESOURCE, confidential)
        assertFalse(provider.binding.toString().contains("top-secret-value"))
        val attempt = client.begin(provider)
        client.complete(attempt, callback(attempt.state, null))
        val form = wire.requests.last().form()
        assertEquals("top-secret-value", form["client_secret"])
        assertEquals("domestic-client", form["client_id"])
    }

    @Test fun probeFallsBackToGetSseWhenPostReturns405() = runBlocking {
        val methods = mutableListOf<String>()
        val challenge = Challenge("Bearer", mapOf("resource_metadata" to PRM))
        val client = McpOAuthClient(McpOAuthTransport { request ->
            methods += request.method
            when (request.method) {
                "POST" -> McpOAuthResponse(405)
                "GET" -> McpOAuthResponse(401, challenges = listOf(challenge))
                else -> error("Unexpected method ${request.method}")
            }
        })
        assertEquals(listOf(challenge), client.probe(RESOURCE))
        assertEquals(listOf("POST", "POST", "GET"), methods)
    }

    @Test fun productionDestinationPolicyRejectsLocalAndSpecialUseAddresses() {
        for (address in listOf("127.0.0.1", "192.168.0.1", "100.64.0.1", "169.254.169.254", "::1", "fc00::1", "2002:7f00:1::")) {
            assertFalse(address, isPublicOAuthAddress(InetAddress.getByName(address)))
        }
        assertTrue(isPublicOAuthAddress(InetAddress.getByName("8.8.8.8")))
        assertTrue(isPublicOAuthAddress(InetAddress.getByName("2606:4700:4700::1111")))
    }

    private class Fixture : McpOAuthTransport {
        val requests = mutableListOf<Request>()
        val replies = mutableMapOf(PRM to McpOAuthResponse(200, resourceMetadata()), ASM to McpOAuthResponse(200, authMetadata()),
            TOKEN to McpOAuthResponse(200, token("initial-refresh")))
        override suspend fun execute(request: Request): McpOAuthResponse {
            requests += request
            return replies[request.url.toString()] ?: McpOAuthResponse(404)
        }
    }

    private fun Request.form(): Map<String, String> = (body as FormBody).let { form ->
        (0 until form.size).associate { form.name(it) to form.value(it) }
    }

    private suspend fun expect(reason: McpOAuthError, block: suspend () -> Any?): McpOAuthException {
        val failure = try {
            block()
            throw AssertionError("Expected $reason")
        } catch (e: McpOAuthException) { e }
        assertEquals(reason, failure.reason)
        return failure
    }

    private companion object {
        const val RESOURCE = "https://mcp.example/service"
        const val PRM = "https://mcp.example/.well-known/oauth-protected-resource/service"
        const val ISSUER = "https://as.example/tenant"
        const val ASM = "https://as.example/.well-known/oauth-authorization-server/tenant"
        const val TOKEN = "https://tokens.example/exchange"
        val registration = McpOAuthRegistration(ISSUER, "nexo-public")

        fun resourceMetadata(resource: String = RESOURCE, issuer: String = ISSUER) =
            """{"resource":"$resource","authorization_servers":["$issuer"],"scopes_supported":["tools:read"]}"""
        fun authMetadata(issuer: String = ISSUER, pkce: String = "S256") =
            """{"issuer":"$issuer","authorization_endpoint":"https://as.example/authorize","token_endpoint":"$TOKEN",
                "code_challenge_methods_supported":["$pkce"],"response_types_supported":["code"],"token_endpoint_auth_methods_supported":["none"]}"""
        fun token(refresh: String) = """{"token_type":"Bearer","access_token":"current-access","refresh_token":"$refresh","expires_in":60}"""
        fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8)
        fun callback(state: String, issuer: String? = ISSUER) = "$NEXO_MCP_OAUTH_REDIRECT_URI?state=$state&code=test%2Bcode%26more" +
            (issuer?.let { "&iss=${enc(it)}" } ?: "")
    }
}
