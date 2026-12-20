package io.github.mangi.nexo.data.repository

import kotlinx.coroutines.flow.first

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.control.ControlAuthorization
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.NexoControlException
import io.github.mangi.nexo.agent.control.NexoControlRegistry
import io.github.mangi.nexo.agent.control.SettingsControlOrigin
import io.github.mangi.nexo.agent.control.SettingsGrantStore
import io.github.mangi.nexo.agent.control.probeAndActivateModelRegistration
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.ModelCandidateSettings
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.provider.BuiltinProviders
import io.github.mangi.nexo.data.model.ProviderCredentialBinding
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import io.github.zhh_lgtm.nexo.application.api.SettingsGrantSubject
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import io.github.mangi.nexo.agent.control.NexoAppControlRegistry
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.ProviderAuthException
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.storage.DatabaseRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ProviderModelStorageTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        NexoDatabase.closeForTests()
        DatabaseRegistry.deleteAllForTests(context)
        SettingsDataStore.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
    }

    @Test fun explicitAliasSurvivesStorageWhenItMatchesTheWireId() = runBlocking {
        val preset = requireNotNull(BuiltinProviders.providerById(BuiltinProviders.OPENAI_ID)) as OpenAiCompatibleProviderSetting
        val remote = Model("alias-row", "wire-id", "Old name", source = io.github.mangi.nexo.data.model.ModelSource.REMOTE)
        ProviderRepository.addProvider(preset.copy(models = listOf(remote)))
        val id = preset.id
        val row = ModelRepository.modelsByProvider(id).first { it.modelId == remote.modelId }
        ModelRepository.saveModel(id, row.copy(displayName = remote.modelId))
        val saved = ModelRepository.modelsByProvider(id).first { it.id == row.id }
        assertEquals(remote.source, saved.source)
        assertTrue(saved.hasDisplayAlias)
        val merged = reconcileRemoteModels(listOf(saved), listOf(remote), emptySet(), ProviderAuthModes.API_KEY)
        assertEquals(remote.modelId, merged.models.single().displayName)
    }

    @After fun close() { NexoDatabase.closeForTests() }
    @Test fun deletedPresetCanBeRestoredOrAddedAgainWithoutOldSecrets() = runBlocking {
        val id = BuiltinProviders.OPENAI_ID
        val preset = requireNotNull(BuiltinProviders.providerById(id)) as OpenAiCompatibleProviderSetting
        ProviderRepository.addProvider(preset.copy(apiKey = "fixture", name = "edited"))
        ProviderRepository.deleteProvider(id)
        assertNull(NexoDatabase.get(context).providerDao().providerById(id))
        assertTrue(id in ProviderRepository.deletedBuiltInProviderIdsFlow().first())
        ProviderRepository.resetBuiltIn(id)
        val restored = requireNotNull(ProviderRepository.providerById(id))
        assertEquals(preset.name, restored.name)
        assertEquals("", restored.apiKey)
        assertTrue(id !in ProviderRepository.deletedBuiltInProviderIdsFlow().first())
        ProviderRepository.deleteProvider(id)
        ProviderRepository.addProvider(preset)
        assertEquals(preset.name, ProviderRepository.providerById(id)?.name)
        assertTrue(id !in ProviderRepository.deletedBuiltInProviderIdsFlow().first())
    }

    @Test fun unavailableKeyCannotBeClearedByAnEditOrBuiltInReset() = runBlocking {
        val id = BuiltinProviders.OPENAI_ID
        val initial = requireNotNull(BuiltinProviders.providerById(id)) as OpenAiCompatibleProviderSetting
        ProviderRepository.addProvider(initial.copy(apiKey = "fixture"))
        val dao = NexoDatabase.get(context).providerDao()
        val original = requireNotNull(dao.providerById(id)).provider
        assertTrue(original.apiKeyCiphertext.isNotEmpty())
        ProviderRepository.init(context, ProviderApiKeyCipher { error("temporary keystore failure") })
        val display = requireNotNull(ProviderRepository.providerById(id)) as OpenAiCompatibleProviderSetting
        assertEquals("", display.apiKey)
        val renamed = display.copy(name = "Changed")
        suspend fun verifyBlocked(edit: suspend () -> Unit) {
            assertTrue(runCatching { edit() }.exceptionOrNull() is ProviderApiKeyUnavailable)
            assertEquals(original, dao.providerById(id)?.provider)
        }
        verifyBlocked { ProviderRepository.updateProvider(renamed) }
        verifyBlocked { ProviderRepository.updateConnection(display, renamed, listOf("extra")) }
        verifyBlocked { ProviderRepository.resetBuiltIn(id) }

        ProviderRepository.init(context, testProviderApiKeyCipher())
        val recovered = requireNotNull(ProviderRepository.providerById(id)) as OpenAiCompatibleProviderSetting
        assertEquals("fixture", recovered.apiKey)
        ProviderRepository.updateProvider(recovered.copy(apiKey = ""))
        assertEquals("", dao.providerById(id)?.provider?.apiKeyCiphertext)
        ProviderRepository.updateProvider(recovered.copy(apiKey = "replacement"))
        assertEquals("replacement", ProviderRepository.providerById(id)?.apiKey)
        ProviderRepository.init(context, ProviderApiKeyCipher { error("temporary keystore failure") })
        ProviderRepository.updateProvider(recovered.copy(authMode = ProviderAuthModes.OPENAI_CHATGPT))
        val account = requireNotNull(dao.providerById(id)).provider
        assertEquals(ProviderAuthModes.OPENAI_CHATGPT, account.authMode)
        assertEquals("", account.apiKeyCiphertext)
    }

    @Test fun connectionUpdateUsesPrivateOverridesFromTheLatestRowsInsideTheLock() = runBlocking {
        val upsert = NexoAppControlRegistry.settingsControls.capabilities().single { it.info.id == "settings.provider.upsert_connection" }
        val initial = JSONObject().put("providerId", "active").put("apiKey", "old")
            .put("baseUrl", "https://one.invalid/v1")
        upsert.execute(context, initial)
        val existing = requireNotNull(ProviderRepository.providerById("active"))
        val change = JSONObject().put("providerId", "active").put("baseUrl", "https://two.invalid/v1")
        assertTrue(runCatching { upsert.execute(context, change) }.exceptionOrNull() is IllegalArgumentException)
        ModelRepository.saveModel("active", Model("row", "wire", "Chat",
            customHeaders = listOf(CustomHeader("Authorization", "private"))))
        val next = when (existing) {
            is OpenAiCompatibleProviderSetting ->
                existing.copy(baseUrl = "https://two.invalid/v1", apiKey = "new")
            else -> error("expected auto-detected OpenAI-compatible provider")
        }
        assertTrue(runCatching {
            ProviderRepository.updateConnection(existing, next, listOf("extra"))
        }.exceptionOrNull() is IllegalArgumentException)
        val current = requireNotNull(ProviderRepository.providerById("active"))
        assertEquals(existing.baseUrl, current.baseUrl)
        assertEquals("old", current.apiKey)
        assertEquals("row", current.models.single().id)
        upsert.execute(context, initial.put("baseUrl", "https://ONE.invalid:443/v2").put("apiKey", "new"))
        assertEquals("new", ProviderRepository.providerById("active")?.apiKey)
    }

    private val probeId = "settings.provider.probe_and_activate"
    private var mode = AgentPermissionMode.SMART_APPROVAL
    private var generation = 1L

    private suspend fun setupProbe(authMode: String = ProviderAuthModes.API_KEY) {
        ProviderRepository.addProvider(CustomProviderSetting("active", "Test", "https://one.invalid",
            apiKey = "fixture", authMode = authMode,
            models = listOf(Model("old", "original", "Old"), Model("row", "wire", "Target", sortOrder = 1))))
        SettingsDataStore.setModelCandidateSettings(ModelCandidateSettings(globalOrder = true))
        SettingsDataStore.setSelection("active", "old")
    }

    private suspend fun probe(activate: Boolean = true, duringProbe: suspend () -> Unit = {}): JSONObject {
        val authorization = object : ControlAuthorization {
            override fun hasActiveController() = false
            override suspend fun effectiveMode() = mode
            override suspend fun authorizeAppControl(context: Context, info: NexoControlCapabilityInfo,
                parameters: JSONObject, permissionMode: AgentPermissionMode, settingsOrigin: SettingsControlOrigin?,
                isUndo: Boolean): Boolean = info.id == probeId
        }
        val registration = probeAndActivateModelRegistration(
            ProviderRepository, ModelRepository, SettingsDataStore,
            { id, auth -> ProviderCredentialBinding(id, auth, generation) }, { it.generation == generation },
            authorization::effectiveMode, ::connectionHealthFailure,
        ) { _, _, row ->
            assertEquals("row", row.id)
            duringProbe()
            Result.success("verified")
        }
        val registry = object : NexoControlRegistry(authorization) { init { register(registration) } }
        return withTimeout(10_000) {
            registry.execute(context, probeId, JSONObject().put("providerId", "active").put("modelId", "wire")
                .put("activateAsDefault", activate))
        }
    }

    @Test fun registryProbePromotesExactlyOnceWithoutReenteringSettingsOrWritingOnTestOnly() = runBlocking {
        setupProbe()
        val before = SettingsDataStore.modelOrderSnapshot()
        assertFalse(probe(activate = false).getBoolean("activatedAsDefault"))
        assertEquals(before, SettingsDataStore.modelOrderSnapshot())
        val result = probe()
        assertTrue(result.getBoolean("activatedAsDefault"))
        assertEquals("row", result.getString("modelRecordId"))
        assertTrue(result.getString("auditId").isNotBlank())
        val after = SettingsDataStore.modelOrderSnapshot(setOf("active"))
        assertEquals(before.revision + 1L, after.revision)
        assertEquals("row", after.selectedModelId)
        assertEquals("row", after.remembered["active"])
        assertEquals("row", after.order.candidates.first().modelId)
    }

    @Test fun staleProbeCannotOverrideNewerSelectionCredentialsOrDeletedRow() = runBlocking {
        setupProbe()
        val user = probe { SettingsDataStore.setSelection("active", "old") }
        assertFalse(user.getBoolean("activatedAsDefault"))
        val changed = probe {
            val provider = requireNotNull(ProviderRepository.providerById("active")) as CustomProviderSetting
            ProviderRepository.updateProvider(provider.copy(apiKey = "changed"))
        }
        assertFalse(changed.getBoolean("activatedAsDefault"))
        val removed = probe { ModelRepository.deleteModel("active", "row") }
        assertFalse(removed.getBoolean("activatedAsDefault"))
        assertEquals("old", SettingsDataStore.settings().selectedModelId)
        assertEquals("old", ModelRepository.modelsByProvider("active").single().id)
    }

    @Test fun oauthSessionReplacementDuringProbeDoesNotActivateTheNewAccount() = runBlocking {
        setupProbe(ProviderAuthModes.OPENAI_CHATGPT)
        val result = probe { generation++ }
        assertTrue(result.getBoolean("verified"))
        assertFalse(result.getBoolean("activatedAsDefault"))
        assertEquals("old", SettingsDataStore.settings().selectedModelId)
    }

    @Test fun revokedProbeAuthorityCannotCommitAfterNetworkReturns() = runBlocking {
        setupProbe()
        val grants = SettingsGrantStore(context)
        val subject = SettingsGrantSubject(SettingsActorKind.REMOTE_AGENT, "test-agent")
        val grant = grants.issue(subject, listOf(probeId), System.currentTimeMillis() + 60_000L)
        val failure = runCatching {
            withContext(SettingsControlOrigin(subject.actor, subject.agent, grantId = grant.id)) {
                probe { assertTrue(grants.revoke(grant.id)) }
            }
        }.exceptionOrNull()
        assertEquals("SETTINGS_GRANT_REVOKED", (failure as? NexoControlException)?.code)
        val changedMode = runCatching { probe { mode = AgentPermissionMode.MANUAL_APPROVAL } }.exceptionOrNull()
        assertEquals("APPROVAL_POLICY_CHANGED", (changedMode as? NexoControlException)?.code)
        assertEquals("old", SettingsDataStore.settings().selectedModelId)
    }

    @Test fun stewardSameWireIdAcrossConnectionsUsesTheActualRowForSelectionAndReplays() = runBlocking {
        val upsert = NexoAppControlRegistry.settingsControls.capabilities().single { it.info.id == "settings.provider.upsert_connection" }
        suspend fun configure(id: String, vararg models: String) = upsert.execute(
            context, JSONObject().put("providerId", id).put("baseUrl", "https://example.invalid/v1")
                .put("apiKey", "fixture").put("models", JSONArray(models.toList())),
        )
        configure("first", "shared")
        configure("second", "shared")
        val first = ModelRepository.modelsByProvider("first").single()
        val second = ModelRepository.modelsByProvider("second").single()
        assertNotEquals(first.id, second.id)
        assertEquals("shared", first.modelId)
        assertEquals(first.modelId, second.modelId)
        assertEquals(2, configure("second", "shared", "extra", "EXTRA").getInt("modelCount"))
        assertEquals(2, configure("second", "extra").getInt("modelCount"))
        val (_, prepared) = requireNotNull(ModelRepository.prepareModelProbe("second", "shared"))
        assertEquals(second.id, requireNotNull(prepared).id)
        SettingsDataStore.setSelection("second", prepared.id)
        assertEquals(second.id, ProviderRepository.repairSelection().selectedModelId)
        assertEquals("second", ProviderRepository.providerByModelId(prepared.id)?.id)
        val (_, third) = requireNotNull(ModelRepository.prepareModelProbe("first", "extra"))
        assertEquals("extra", requireNotNull(third).modelId)
        assertNotEquals("extra", third.id)
        assertEquals("first", ProviderRepository.providerByModelId(third.id)?.id)
        assertEquals(setOf(second.id), ModelRepository.modelsByProvider("second").filter { it.modelId == "shared" }.map { it.id }.toSet())
    }

    @Test fun discoveryRechecksTheCurrentConnectionAndNeverRestoresAStaleModelList() = runBlocking {
        ProviderRepository.addProvider(CustomProviderSetting("id", "Test", "https://example.invalid"))
        val original = requireNotNull(ProviderRepository.providerById("id")) as CustomProviderSetting
        val catalog = RemoteModelCatalog(listOf(Model("remote", "wire", "New")), original, null)
        val saved = ModelRepository.saveModel("id", Model("", "manual", "Local"))
        val (merged, added) = ModelRepository.importCatalog(catalog, emptySet(), 4)
        assertEquals(1, added)
        assertEquals(saved.id, merged.single { it.modelId == "manual" }.id)
        assertEquals(merged.map { it.id }, ModelRepository.modelsByProvider("id").map { it.id })
        ProviderRepository.updateProvider(original.copy(apiKey = "changed"))
        val stale = runCatching { ModelRepository.importCatalog(catalog, emptySet(), 4) }.exceptionOrNull()
        assertTrue(stale is IllegalArgumentException)
        ProviderRepository.updateProvider(original.copy(authMode = ProviderAuthModes.OPENAI_CHATGPT))
        val account = requireNotNull(ProviderRepository.providerById("id"))
        val unbound = RemoteModelCatalog(emptyList(), account, null)
        val rejected = runCatching { ModelRepository.importCatalog(unbound, emptySet(), 4) }.exceptionOrNull()
        assertTrue(rejected is ProviderAuthException)
        assertEquals(merged.map { it.id }, ModelRepository.modelsByProvider("id").map { it.id })
    }

    @Test fun deletingASelectedRowPreservesTheUnrelatedCoincidentallyNamedModel() = runBlocking {
        ProviderRepository.addProvider(CustomProviderSetting(
            "id", "Test", "https://example.invalid",
            models = listOf(Model("wire", "a", "Remove"), Model("other", "wire", "Keep", sortOrder = 1)),
        ))
        SettingsDataStore.setModelRoleSettings(ModelRoleSettings(
            memoryModelId = "wire", memoryProviderId = "id", floatingAssistantModelId = "other", floatingAssistantProviderId = "id",
        ))
        ModelRepository.deleteModels("id", setOf("wire"))
        assertEquals("other", ModelRepository.modelsByProvider("id").single().id)
        assertNull(SettingsDataStore.modelRoleSettings().memoryModelId)
        assertEquals("other", SettingsDataStore.modelRoleSettings().floatingAssistantModelId)
    }
}
