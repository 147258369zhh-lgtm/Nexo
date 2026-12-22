package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.data.repository.CredentialVaultDraft
import io.github.mangi.nexo.data.repository.CredentialVaultKind
import io.github.mangi.nexo.data.repository.CredentialVaultPayload
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.fork.projects.ProjectCommand
import io.github.mangi.nexo.fork.projects.ProjectGitSession
import io.github.mangi.nexo.storage.DatabaseRegistry
import java.util.UUID
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class GitHubLoginServiceTest {
    private lateinit var context: Context
    private lateinit var vault: CredentialVaultRepository
    private val requests = mutableListOf<String>()
    private val responses = ArrayDeque<String>()
    private val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val request = chain.request()
        requests.add(request.url.encodedPath)
        if (request.url.encodedPath.endsWith("/pulls")) {
            val buffer = okio.Buffer()
            requireNotNull(request.body).writeTo(buffer)
            val json = org.json.JSONObject(buffer.readUtf8())
            assertEquals("trunk", json.getString("base"))
            assertEquals("branch", json.getString("head"))
            assertEquals("Title", json.getString("title"))
            assertEquals("Body", json.getString("body"))
            assertFalse(json.toString().contains("secret-token"))
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(responses.removeFirst().toResponseBody("application/json".toMediaType())).build()
    }).build()

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        context.getSharedPreferences("project_github_vault_bindings", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("github_account_identity", Context.MODE_PRIVATE).edit().clear().commit()
        vault = CredentialVaultRepository(context) { SecretKeySpec(ByteArray(32) { 7 }, "AES") }
    }

    @After fun cleanup() { DatabaseRegistry.deleteAllForTests(context) }

    @Test fun verifiedPrimaryEmailAndRevisionBoundIdentity() = runBlocking(Dispatchers.IO) {
        responses.add("""{"login":"octocat","name":"Octo","email":"public@example.com"}""")
        responses.add("""[{"email":"primary@example.com","primary":true,"verified":true}]""")
        val service = GitHubLoginService(context, client, vault)
        val entry = service.validateAndSave("secret-token", "project")
        assertEquals(listOf("/user", "/user/emails"), requests)
        assertEquals("Octo" to "primary@example.com", service.identity("project"))
        assertTrue(context.getSharedPreferences("github_account_identity", Context.MODE_PRIVATE).all.values.none { it.toString().contains("secret-token") })
        vault.upsert(CredentialVaultDraft(id = entry.id, label = "GitHub", hostOrUrl = "github.com", username = "newuser",
            kind = CredentialVaultKind.API_TOKEN, payload = CredentialVaultPayload(bearerToken = "rotated")))
        assertNull(service.identity("project"))
        ProjectGitAccounts.bind(context, "project", entry.id, vault)
        assertNull("Rebinding an edited entry must not invent a verified author", service.identity("project"))
        assertEquals(listOf("/user", "/user/emails"), requests)
    }

    @Test fun privateEmailUsesVerifiedAccountIdAndLogin() = runBlocking(Dispatchers.IO) {
        responses.add("""{"id":12345,"login":"octocat","email":null}""")
        responses.add("""[{"email":"other@example.com","primary":true,"verified":false}]""")
        val service = GitHubLoginService(context, client, vault)
        service.validateAndSave("private-token", "project")
        assertEquals("octocat" to "12345+octocat@users.noreply.github.com", service.identity("project"))
    }

    @Test fun credentialTransportAllowsOnlyAuthorFieldsInUserSection() {
        val host = context.cacheDir.resolve("config-" + UUID.randomUUID())
        val config = host.resolve(".git/config")
        check(config.parentFile!!.mkdirs())
        val command = ProjectCommand(
            "git", listOf("fetch", "origin"), ProjectGitSession.GUEST,
            mapOf("GIT_ASKPASS" to "/tmp/nexo-askpass-" + UUID.randomUUID()),
        )
        val author = "[user]\n name = Alice\n email = alice@example.org\n"
        config.writeText(author + "[remote \"origin\"]\n url = https://github.com/owner/repo.git\n")
        assertEquals(listOf("/usr/bin/git", "fetch", "origin"), projectGitCommand(command, host.path).takeLast(3))
        for (entry in listOf("helper = unsafe", "name = x\\", "[credential]\n helper = unsafe",
            "[include]\n path = elsewhere", "[core]\n name = origin", "[core]\n hooksPath = elsewhere")) {
            config.writeText(author + entry + "\n")
            assertThrows(IllegalArgumentException::class.java) { projectGitCommand(command, host.path) }
        }
    }

    @Test fun credentialFilteringRejectsOtherKindsAndHosts() = runBlocking(Dispatchers.IO) {
        val valid = vault.upsert(CredentialVaultDraft(label = "valid", hostOrUrl = "github.com", username = "octocat",
            kind = CredentialVaultKind.API_TOKEN, payload = CredentialVaultPayload(bearerToken = "token")))
        val wrongKind = vault.upsert(CredentialVaultDraft(label = "password", hostOrUrl = "github.com",
            kind = CredentialVaultKind.PASSWORD, payload = CredentialVaultPayload(bearerToken = "token")))
        vault.upsert(CredentialVaultDraft(label = "other", hostOrUrl = "example.com",
            kind = CredentialVaultKind.API_TOKEN, payload = CredentialVaultPayload(bearerToken = "token")))
        assertEquals(listOf(valid.id), ProjectGitAccounts.available(context, vault).map { it.id })
        assertThrows(IllegalArgumentException::class.java) { ProjectGitAccounts.bind(context, "project", wrongKind.id, vault) }
        Unit
    }

    @Test fun invalidAccountAndTokenDoNotSaveCredentials() = runBlocking(Dispatchers.IO) {
        val service = GitHubLoginService(context, client, vault)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { service.validateAndSave("bad\ntoken") } }
        responses.add("""{"login":"bad/name"}""")
        assertThrows(IllegalStateException::class.java) { runBlocking { service.validateAndSave("token") } }
        assertTrue(vault.listAll().isEmpty())
    }
    @Test fun deviceFlowHandlesPendingAndRejectsUnexpectedVerificationUrl() = runBlocking(Dispatchers.IO) {
        val service = GitHubLoginService(context, client, vault, "client-id")
        responses.add("""{"device_code":"secret-code","user_code":"ABCD","verification_uri":"https://github.com/login/device","expires_in":900,"interval":5}""")
        val code = service.startDeviceFlow()
        assertFalse(code.toString().contains("secret-code"))
        responses.add("""{"error":"authorization_pending"}""")
        assertEquals(GitHubDevicePoll.Pending, service.pollDeviceFlow(code.deviceCode))
        responses.add("""{"device_code":"secret-code","user_code":"ABCD","verification_uri":"https://evil.example","expires_in":900,"interval":5}""")
        assertThrows(IllegalStateException::class.java) { runBlocking { service.startDeviceFlow() } }
        assertEquals(listOf("/login/device/code", "/login/oauth/access_token", "/login/device/code"), requests)
    }

    @Test fun pullRequestUsesRepositoryDefaultBranchAndSeparateBody() = runBlocking {
        responses.add("""{"default_branch":"trunk"}""")
        responses.add("""{"html_url":"https://github.com/owner/repo/pull/1"}""")
        val result = GitHubLoginService(context, client, vault).createPullRequest(
            "https://github.com/owner/repo.git", "branch", "Title", "Body", "secret-token",
        )
        assertEquals(listOf("/repos/owner/repo", "/repos/owner/repo/pulls"), requests)
        assertEquals("https://github.com/owner/repo/pull/1", result.stdout)
        assertFalse(result.toString().contains("secret-token"))
    }

    @Test fun pullRequestRejectsUntrustedOriginBeforeRequest() {
        val service = GitHubLoginService(context, client, vault)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { service.createPullRequest("owner/repo", "branch", "title", "body", "token") }
        }
        assertTrue(requests.isEmpty())
    }

}
