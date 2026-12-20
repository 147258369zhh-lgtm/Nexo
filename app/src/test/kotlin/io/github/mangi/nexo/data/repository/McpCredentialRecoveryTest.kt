package io.github.mangi.nexo.data.repository

import androidx.room.support.getSupportWrapper
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.nexo.agent.mcp.McpRunDirectory
import io.github.mangi.nexo.agent.mcp.McpOAuthBinding
import io.github.mangi.nexo.agent.mcp.McpOAuthCredentialStore
import io.github.mangi.nexo.agent.mcp.McpOAuthProvider
import io.github.mangi.nexo.agent.mcp.NEXO_MCP_OAUTH_REDIRECT_URI
import io.github.mangi.nexo.agent.mcp.oauthCredential
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.db.toEntity
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.agent.mcp.McpWorkshopPresets
import io.github.mangi.nexo.agent.mcp.mcpWorkshop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import javax.crypto.KeyGenerator
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class McpCredentialRecoveryTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences("nexo_mcp_secrets", Context.MODE_PRIVATE)
    private val server = McpServerSetting("credential-test", "Test", "https://example.com/mcp", authorizationType = McpAuthorizationType.BEARER)
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val tokens get() = McpOAuthCredentialStore(File(context.noBackupFilesDir, "mcp-oauth-v1")) { key }
    private val provider = McpOAuthProvider(
        McpOAuthBinding(server.url, "https://as.example", "client", NEXO_MCP_OAUTH_REDIRECT_URI, "https://as.example/token".toHttpUrl()),
        "https://as.example/auth".toHttpUrl(), emptyList(), false,
    )

    private suspend fun persist(target: Pair<McpServerSetting?, String?>, access: String): Boolean =
        McpServerRepository.persistOAuth(checkNotNull(target.first), target.second, provider,
            oauthCredential(provider.binding, access, null, null, emptyList()), McpSecretStore(context) { key }, tokens)

    private fun reopen(storage: Context = context) {
        NexoDatabase.closeForTests()
        resetRepositoryContext()
        McpServerRepository.init(storage)
    }

    @Before fun reset() {
        NexoDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        prefs.edit().clear().commit()
        context.getSharedPreferences(McpSecretStore.PROTECTED_PREFERENCES_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        resetRepositoryContext()
        McpServerRepository.init(context)
    }

    @After fun close() { NexoDatabase.closeForTests(); resetRepositoryContext() }

    private fun resetRepositoryContext() {
        // Application 会由 Robolectric 每项重建，生产单例也必须随夹具一并重置。
        McpServerRepository::class.java.getDeclaredField("applicationContext").apply {
            isAccessible = true
            set(McpServerRepository, null)
        }
    }

    private suspend fun seed() {
        NexoDatabase.get(context).mcpServerDao().insert(server.toEntity())
        prefs.edit().putString("bearer_${server.id}", "broken-ciphertext").commit()
    }

    @Test fun unchangedOAuthTargetSurvivesReopenAndLateCallbackCannotReplaceNewAccount() = runBlocking(Dispatchers.IO) {
        val repo = McpServerRepository
        repo.addUnconfigured(server.copy(authorizationType = McpAuthorizationType.NONE))
        assertTrue(persist(repo.oauthAuthorizationTarget(server.id), "account-a"))
        val pending = repo.oauthAuthorizationTarget(server.id)

        // Reuse the same id in independent app storage to expose any generation retained by the JVM singleton.
        val otherStorage = object : ContextWrapper(context.createDeviceProtectedStorageContext()) {
            override fun getApplicationContext(): Context = this
        }
        reopen(otherStorage)
        repo.addUnconfigured(server)
        repo.update(server, server.copy(enabled = false))
        reopen()
        assertEquals(pending, repo.oauthAuthorizationTarget(server.id))
        assertTrue(persist(pending, "account-b"))
        val switched = repo.oauthAuthorizationTarget(server.id)
        assertEquals(pending.first, switched.first)
        assertNotEquals(pending.second, switched.second)
        reopen()
        assertFalse(persist(pending, "late-account-a"))
        assertEquals(switched, repo.oauthAuthorizationTarget(server.id))
        assertEquals("account-b", tokens.load(server.id, provider)?.accessToken)
    }

    @Test fun workshopKeepsTheExistingServerIdAndOAuthGrantEvenWhenBothPresetsExist() = runBlocking(Dispatchers.IO) {
        val preset = McpWorkshopPresets.all.first { it.id == "github" }
        val draft = preset.draft()
        val legacy = draft.copy(id = "eta-mcp-github", enabled = true, authorizationType = McpAuthorizationType.OAUTH)
        val oauth = McpOAuthProvider(provider.binding.copy(resource = draft.url), provider.authorizationEndpoint,
            provider.defaultScopes, provider.requiresIssuerInCallback)
        val legacyToolName = McpRunDirectory.resourceReader(legacy, null).modelName
        val repo = McpServerRepository
        NexoDatabase.get(context).mcpServerDao().insert(legacy.toEntity())
        val (expected, revision) = repo.oauthAuthorizationTarget(legacy.id)
        assertTrue(repo.persistOAuth(checkNotNull(expected), revision, oauth,
            oauthCredential(oauth.binding, "legacy-access", null, null, emptyList()), McpSecretStore(context) { key }, tokens))
        val legacyGrantRevision = repo.oauthAuthorizationTarget(legacy.id).second
        assertNotNull(legacyGrantRevision)
        repo.addUnconfigured(draft)
        reopen()

        val rows = repo.servers()
        val chosen = checkNotNull(preset.installedIn(rows))
        assertEquals(legacy.id, chosen.id)
        assertEquals(legacy.id, mcpWorkshop.installRemote(preset).id)
        assertEquals(legacy.id, mcpWorkshop.installRemote(preset).id)
        assertEquals(rows.toSet(), repo.servers().toSet())
        assertEquals(setOf(legacy.id, "nexo-mcp-github"), rows.map { it.id }.toSet())
        assertEquals(legacyToolName, McpRunDirectory.resourceReader(chosen, null).modelName)
        assertEquals(legacyGrantRevision, repo.oauthAuthorizationTarget(chosen.id).second)
        assertEquals("legacy-access", tokens.load(chosen.id, oauth)?.accessToken)
        assertNull(tokens.load(draft.id, oauth))
    }

    @Test fun legacyServerWithoutGenerationCanFinishAuthorizationAfterReopen() = runBlocking(Dispatchers.IO) {
        val saved = server.copy(authorizationType = McpAuthorizationType.NONE)
        NexoDatabase.get(context).mcpServerDao().insert(saved.toEntity())
        val pending = McpServerRepository.oauthAuthorizationTarget(saved.id)
        assertEquals(saved to null, pending)
        reopen()
        assertEquals(pending, McpServerRepository.oauthAuthorizationTarget(saved.id))
        assertTrue(persist(pending, "first-account"))
        assertEquals("first-account", tokens.load(saved.id, provider)?.accessToken)
    }

    @Test fun unlinkAndSetIdenticalCredentialDoesNotRevivePriorTargets() = runBlocking(Dispatchers.IO) {
        val repo = McpServerRepository
        repo.addUnconfigured(server.copy(authorizationType = McpAuthorizationType.OAUTH))
        val empty = repo.oauthAuthorizationTarget(server.id)
        assertTrue(persist(empty, "same-token"))
        val signedIn = repo.oauthAuthorizationTarget(server.id)
        assertTrue(repo.unlinkOAuth(server.id, signedIn.second))
        reopen()
        assertFalse(persist(empty, "late-before-login"))
        assertNull(tokens.load(server.id, provider))
        assertTrue(persist(repo.oauthAuthorizationTarget(server.id), "same-token"))
        reopen()
        assertFalse(persist(signedIn, "late-before-unlink"))
        assertEquals("same-token", tokens.load(server.id, provider)?.accessToken)
    }

    @Test fun disableAndReenableOrRecreateRejectsEarlierOAuthTarget() = runBlocking(Dispatchers.IO) {
        val repo = McpServerRepository
        val saved = repo.addUnconfigured(server)
        val pending = repo.oauthAuthorizationTarget(server.id)
        val disabled = saved.copy(enabled = false)
        repo.update(saved, disabled)
        val off = repo.oauthAuthorizationTarget(server.id)
        assertEquals(disabled, off.first)
        // Supply the current revision to exercise the enabled check independently of invalidation.
        assertFalse(persist(saved to off.second, "disabled"))
        repo.update(disabled, saved)
        reopen()
        assertEquals(saved, repo.oauthAuthorizationTarget(server.id).first)
        assertFalse(persist(pending, "before-disable"))
        val beforeDelete = repo.oauthAuthorizationTarget(server.id)
        repo.delete(server.id)
        assertEquals(null to null, repo.oauthAuthorizationTarget(server.id))
        repo.addUnconfigured(saved)
        assertFalse(persist(beforeDelete, "before-delete"))
        assertNull(tokens.load(server.id, provider))
    }

    @Test fun unrelatedSettingChangePreservesUnreadableCredential() = runBlocking(Dispatchers.IO) {
        seed()
        McpServerRepository.update(server, server.copy(enabled = false))
        assertFalse(McpServerRepository.serverById(server.id)!!.enabled)
        assertEquals("broken-ciphertext", prefs.getString("bearer_${server.id}", null))
    }

    @Test fun blankUrlKeyEditPreservesSavedCredentialUntilExplicitClear() = runBlocking(Dispatchers.IO) {
        val saved = McpServerRepository.addUnconfigured(server.copy(authorizationType = McpAuthorizationType.URL_KEY))
        val key = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
        val store = McpSecretStore(context) { key }
        val original = io.github.mangi.nexo.data.model.McpCredential.UrlKey("key", "saved-test-value")
        store.setProtectedCredential(saved.id, saved.url, original)
        val revision = McpServerRepository.credentialRevision(saved.id)
        val encrypted = store.protectedEncryptedSnapshot(saved.id)
        assertNotNull(encrypted)
        for (input in listOf("", "  \t")) {
            McpServerRepository.saveUrlKeyInput(saved, "other", input, revision)
            assertEquals(encrypted, store.protectedEncryptedSnapshot(saved.id))
            assertEquals(revision, McpServerRepository.credentialRevision(saved.id))
        }
        val kept = store.protectedCredential(saved.id, saved.authorizationType, saved.url) as io.github.mangi.nexo.data.model.McpCredential.UrlKey
        assertEquals(original.parameterName, kept.parameterName)
        assertEquals(original.value, kept.value)
        McpServerRepository.updateWithCredential(saved, saved, null, revision)
        assertNull(store.protectedEncryptedSnapshot(saved.id))
        McpServerRepository.saveUrlKeyInput(saved, "key", "", null)
        assertNull(store.protectedEncryptedSnapshot(saved.id))
    }

    @Test fun userCanRemoveAuthenticationDespiteInvalidOldCiphertext() = runBlocking(Dispatchers.IO) {
        seed()
        McpServerRepository.update(server, server.copy(authorizationType = McpAuthorizationType.NONE), bearerToken = "",
            expectedCredentialRevision = McpServerRepository.credentialRevision(server.id))
        assertEquals(McpAuthorizationType.NONE, McpServerRepository.serverById(server.id)!!.authorizationType)
        assertFalse(prefs.contains("bearer_${server.id}"))
    }

    @Test fun userCanDeleteServerDespiteInvalidOldCiphertext() = runBlocking(Dispatchers.IO) {
        seed()
        McpServerRepository.delete(server.id)
        assertNull(McpServerRepository.serverById(server.id))
        assertFalse(prefs.contains("bearer_${server.id}"))
    }

    @Test fun failedSettingsWriteRestoresOriginalUnreadableCiphertext() = runBlocking(Dispatchers.IO) {
        seed()
        val target = McpServerRepository.oauthAuthorizationTarget(server.id)
        NexoDatabase.get(context).getSupportWrapper().execSQL(
            "CREATE TRIGGER reject_mcp_update BEFORE UPDATE ON mcp_servers BEGIN SELECT RAISE(ABORT, 'test'); END",
        )
        val failure = runCatching {
            McpServerRepository.update(server, server.copy(authorizationType = McpAuthorizationType.NONE), bearerToken = "",
                expectedCredentialRevision = McpServerRepository.credentialRevision(server.id))
        }.exceptionOrNull()
        assertNotNull(failure)
        reopen()
        assertEquals(target, McpServerRepository.oauthAuthorizationTarget(server.id))
        assertEquals(McpAuthorizationType.BEARER, McpServerRepository.serverById(server.id)!!.authorizationType)
        assertEquals("broken-ciphertext", prefs.getString("bearer_${server.id}", null))
    }

    @Test fun failedDeleteRestoresOriginalUnreadableCiphertext() = runBlocking(Dispatchers.IO) {
        seed()
        NexoDatabase.get(context).getSupportWrapper().execSQL(
            "CREATE TRIGGER reject_mcp_delete BEFORE DELETE ON mcp_servers BEGIN SELECT RAISE(ABORT, 'test'); END",
        )
        assertNotNull(runCatching { McpServerRepository.delete(server.id) }.exceptionOrNull())
        assertNotNull(McpServerRepository.serverById(server.id))
        assertEquals("broken-ciphertext", prefs.getString("bearer_${server.id}", null))
    }

    @Test fun staleCredentialEditDoesNotReplaceANewerCredential() = runBlocking(Dispatchers.IO) {
        seed()
        val oldRevision = McpServerRepository.credentialRevision(server.id)
        prefs.edit().putString("bearer_${server.id}", "newer-ciphertext").commit()
        assertTrue(runCatching {
            McpServerRepository.update(server, server.copy(authorizationType = McpAuthorizationType.NONE),
                bearerToken = "", expectedCredentialRevision = oldRevision)
        }.isFailure)
        assertEquals("newer-ciphertext", prefs.getString("bearer_${server.id}", null))
        assertEquals(McpAuthorizationType.BEARER, McpServerRepository.serverById(server.id)!!.authorizationType)
    }

    @Test fun missingBearerFailsBeforeRequestAndAnonymousServerIgnoresOrphanedSecret() {
        assertThrows(McpCredentialsUnavailable::class.java) { McpServerRepository.bearerToken(server) }
        prefs.edit().putString("bearer_${server.id}", "broken-ciphertext").commit()
        assertNull(McpServerRepository.bearerToken(server.copy(authorizationType = McpAuthorizationType.NONE)))
    }
}
