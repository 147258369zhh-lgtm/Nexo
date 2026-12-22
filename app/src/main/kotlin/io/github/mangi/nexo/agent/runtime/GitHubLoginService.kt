package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.agent.network.NexoHttpClient
import io.github.mangi.nexo.data.repository.CredentialVaultDraft
import io.github.mangi.nexo.data.repository.CredentialVaultEntry
import io.github.mangi.nexo.data.repository.CredentialVaultKind
import io.github.mangi.nexo.data.repository.CredentialVaultPayload
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.fork.projects.ProjectCommandResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONArray

internal data class GitHubDeviceCode(
    val deviceCode: String, val userCode: String, val verificationUri: String,
    val expiresIn: Int, val interval: Int,
) {
    override fun toString() = "GitHubDeviceCode(<redacted>)"
}

internal sealed interface GitHubDevicePoll {
    data object Pending : GitHubDevicePoll
    data object SlowDown : GitHubDevicePoll
    data object Expired : GitHubDevicePoll
    data object Denied : GitHubDevicePoll
    data class Complete(val entry: CredentialVaultEntry) : GitHubDevicePoll
}

internal class GitHubLoginService(
    private val context: Context,
    private val client: OkHttpClient = NexoHttpClient.base.newBuilder().followRedirects(false).followSslRedirects(false).build(),
    private val vault: CredentialVaultRepository = CredentialVaultRepository(context),
    private val clientId: String = BuildConfig.GITHUB_CLIENT_ID,
) {

    suspend fun validateAndSave(token: String, projectId: String? = null): CredentialVaultEntry = withContext(Dispatchers.IO) {
        require(token.isNotBlank() && token.length <= 4096 && token.none(Char::isISOControl)) { "GitHub token invalid" }
        val user = request("https://api.github.com/user", token)
        val login = user.optString("login").takeIf { it.matches(Regex("[A-Za-z0-9-]{1,39}")) }
            ?: error("GitHub account response invalid")
        val accountId = user.optLong("id").takeIf { it > 0 }
        val email = primaryEmail(token) ?: safeEmail(user.optString("email"))
            ?: (accountId?.let { "$it+" }.orEmpty() + "$login@users.noreply.github.com")
        val name = user.optString("name").takeIf { it.isNotBlank() && it != "null" && it.none(Char::isISOControl) } ?: login
        val entry = vault.upsert(CredentialVaultDraft(label = "GitHub $login", kind = CredentialVaultKind.API_TOKEN,
            hostOrUrl = "github.com", username = login, notes = "", payload = CredentialVaultPayload(bearerToken = token)))
        check(context.getSharedPreferences("github_account_identity", Context.MODE_PRIVATE).edit()
            .putString(entry.id, "${vault.revision(entry.id)}\n$name\n$email").commit())
        if (projectId != null) ProjectGitAccounts.bind(context, projectId, entry.id, vault)
        entry
    }

    fun identity(projectId: String): Pair<String, String>? {
        val id = ProjectGitAccounts.currentId(context, projectId) ?: return null
        val entry = vault.findById(id) ?: return null
        if (entry.host != "github.com" || entry.kind != CredentialVaultKind.API_TOKEN) return null
        if (!entry.username.matches(Regex("[A-Za-z0-9-]{1,39}"))) return null
        val revision = vault.revision(id) ?: return null
        if (!ProjectGitAccounts.isCurrent(context, projectId, id, revision)) return null
        val cached = context.getSharedPreferences("github_account_identity", Context.MODE_PRIVATE)
            .getString(id, null)?.split('\n', limit = 3)
        if (cached?.size == 3 && cached[0] == revision &&
            cached[1].isNotBlank() && cached[1].none(Char::isISOControl) && safeEmail(cached[2]) != null
        ) return cached[1] to cached[2]
        // A manually edited vault entry does not certify a Git author.
        return null
    }

    suspend fun startDeviceFlow(): GitHubDeviceCode = withContext(Dispatchers.IO) {
        check(clientId.isNotBlank()) { "GitHub OAuth is not configured" }
        val json = postForm("https://github.com/login/device/code", FormBody.Builder()
            .add("client_id", clientId).add("scope", "repo read:user user:email").build())
        val uri = json.getString("verification_uri")
        check(uri == "https://github.com/login/device") { "GitHub verification URL invalid" }
        GitHubDeviceCode(json.getString("device_code"), json.getString("user_code"), uri,
            json.getInt("expires_in"), json.getInt("interval"))
    }

    suspend fun pollDeviceFlow(deviceCode: String, projectId: String? = null): GitHubDevicePoll = withContext(Dispatchers.IO) {
        require(deviceCode.isNotBlank() && deviceCode.length <= 1024 && deviceCode.none(Char::isISOControl))
        check(clientId.isNotBlank())
        val json = postForm("https://github.com/login/oauth/access_token", FormBody.Builder()
            .add("client_id", clientId).add("device_code", deviceCode)
            .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code").build())
        when (json.optString("error")) {
            "authorization_pending" -> GitHubDevicePoll.Pending
            "slow_down" -> GitHubDevicePoll.SlowDown
            "expired_token" -> GitHubDevicePoll.Expired
            "access_denied" -> GitHubDevicePoll.Denied
            "" -> GitHubDevicePoll.Complete(validateAndSave(json.getString("access_token"), projectId))
            else -> error("GitHub device authorization failed")
        }
    }

    suspend fun createPullRequest(origin: String, branch: String, title: String, body: String, token: String): ProjectCommandResult = withContext(Dispatchers.IO) {
        require(origin.startsWith("https://github.com/"))
        val repo = origin.removePrefix("https://github.com/").removeSuffix(".git")
        require(repo.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")))
        val base = request("https://api.github.com/repos/$repo", token).getString("default_branch")
        val payload = JSONObject().put("title", title).put("body", body).put("head", branch).put("base", base)
        val result = request("https://api.github.com/repos/$repo/pulls", token, payload)
        ProjectCommandResult(0, result.optString("html_url"), "")
    }

    private fun primaryEmail(token: String): String? {
        val request = Request.Builder().url("https://api.github.com/user/emails")
            .header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer $token").header("X-GitHub-Api-Version", "2022-11-28").build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body ?: return null
                if (body.contentLength() > 1024 * 1024) return null
                val emails = JSONArray(readBody(body))
                (0 until emails.length()).map { emails.getJSONObject(it) }
                    .firstOrNull { it.optBoolean("primary") && it.optBoolean("verified") }
                    ?.optString("email")?.let(::safeEmail)
            }
        } catch (_: java.io.IOException) {
            null
        } catch (_: org.json.JSONException) {
            null
        }
    }

    private fun safeEmail(value: String): String? = value.takeIf {
        it.length <= 254 && it.matches(Regex("[^\\s@<>]+@[^\\s@<>]+")) && it.none(Char::isISOControl)
    }

    private fun readBody(body: okhttp3.ResponseBody): String {
        val source = body.source()
        source.request(1024 * 1024L + 1)
        check(source.buffer.size <= 1024 * 1024L) { "GitHub response too large" }
        return source.readUtf8()
    }

    private fun postForm(url: String, form: FormBody): JSONObject = execute(Request.Builder().url(url)
        .header("Accept", "application/json").post(form).build())

    private fun request(url: String, token: String, payload: JSONObject? = null): JSONObject {
        val builder = Request.Builder().url(url).header("Accept", "application/vnd.github+json")
            .header("Authorization", "Bearer $token").header("X-GitHub-Api-Version", "2022-11-28")
        if (payload != null) builder.post(payload.toString().toRequestBody("application/json".toMediaType()))
        return execute(builder.build())
    }

    private fun execute(request: Request): JSONObject {
        try {
            client.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "GitHub request failed (${response.code})" }
                val body = response.body ?: error("GitHub response empty")
                check(body.contentLength() <= 1024 * 1024) { "GitHub response too large" }
                return JSONObject(readBody(body))
            }
        } catch (_: java.io.IOException) {
            throw IllegalStateException("GitHub network request failed")
        } catch (_: org.json.JSONException) {
            throw IllegalStateException("GitHub response invalid")
        }
    }
}
