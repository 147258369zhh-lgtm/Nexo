package io.github.mangi.nexo.agent.control

import android.app.Application
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.application.model.UnavailableModelRef
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.*
import io.github.mangi.nexo.data.repository.*
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ModelSettingsControlTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val plane get() = NexoSettingsControlPlane.get(context)
    private val original = Model("model-one", "fixture-text", "Fixture", contextWindowOverride = 4096, toolCall = true)
    @Before fun setup() = runBlocking {
        NexoDatabase.closeForTests(); io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        SettingsDataStore.init(context); ProviderRepository.init(context, testProviderApiKeyCipher())
        ProviderConnectionHealthStore.clear(context, "fixture-provider")
        ProviderRepository.addProvider(CustomProviderSetting(id = "fixture-provider", name = "Fixture", baseUrl = "https://fixture.invalid",
            apiKey = "provider-private-fixture", models = listOf(original)))
        Unit
    }
    @After fun close() = NexoDatabase.closeForTests()
    private suspend fun current() = ProviderRepository.providerById("fixture-provider")!!.models.single { it.id == original.id }

    @Test fun uiContextAndReasoningEditShareTheAgentMutationAndCanUndoWithoutAffectingProviderSecrets() = runBlocking {
        val saved = plane.saveModel("fixture-provider", original.copy(contextWindowOverride = 8192, reasoningOverride = true))
        assertEquals(8192, saved.contextWindowOverride)
        val audit = plane.audit().single { it.optString("operation") == "execute" }
        assertTrue(audit.getBoolean("rollbackSafe"))
        assertFalse(audit.toString().contains("provider-private-fixture"))
        plane.rollbackJson(audit.getString("id"), SettingsActorKind.LOCAL_USER)
        assertEquals(4096, current().contextWindowOverride)
        assertNull(current().reasoningOverride)
        assertEquals("provider-private-fixture", ProviderRepository.providerById("fixture-provider")!!.apiKey)
    }

    @Test fun agentUpdatesOnlyDeclaredFieldsAndPreservesPrivateConfigurationOnUndo() = runBlocking {
        val privateModel = original.copy(customHeaders = listOf(CustomHeader("X-Private", "header-secret-fixture")))
        ModelRepository.saveModel("fixture-provider", privateModel)
        val value = JSONObject().put("contextWindowOverride", 12288).put("toolCall", false)
        val changed = plane.applyJson("settings.model.configure", JSONObject().put("providerId", "fixture-provider")
            .put("modelId", original.id).put("value", value), SettingsActorKind.LOCAL_AGENT, sourceAgent = "model-operator")
        assertEquals(12288, current().contextWindowOverride)
        assertFalse(current().supportsTools)
        assertFalse(changed.toString().contains("header-secret-fixture"))
        assertFalse(plane.audit().toString().contains("header-secret-fixture"))
        plane.rollbackJson(changed.getString("auditId"), SettingsActorKind.LOCAL_USER)
        assertEquals(4096, current().contextWindowOverride)
        assertEquals(privateModel.customHeaders, current().customHeaders)
    }

    @Test fun uiPrivateFieldChangesAreAppliedButNeverStoredAsARollbackSnapshot() = runBlocking {
        plane.saveModel("fixture-provider", original.copy(customHeaders = listOf(CustomHeader("X-Private", "new-secret-fixture"))))
        val audit = plane.audit().single { it.optString("operation") == "execute" }
        assertEquals("new-secret-fixture", current().customHeaders.single().value)
        assertFalse(audit.getBoolean("rollbackSafe"))
        assertFalse(audit.toString().contains("new-secret-fixture"))
        assertEquals("ROLLBACK_SNAPSHOT_UNVERIFIED", runCatching { plane.rollbackJson(audit.getString("id"), SettingsActorKind.LOCAL_USER) }.exceptionOrNull()?.message)
    }

    @Test fun newModelCanBeRemovedByUndoAndLaterEditPreventsAnOldUndo() = runBlocking {
        val added = plane.saveModel("fixture-provider", Model("", "new-model", "New model"))
        val created = plane.audit().single { it.optString("operation") == "execute" }
        plane.rollbackJson(created.getString("id"), SettingsActorKind.LOCAL_USER)
        assertFalse(ProviderRepository.providerById("fixture-provider")!!.models.any { it.id == added.id })
        plane.saveModel("fixture-provider", original.copy(contextWindowOverride = 8192))
        val first = plane.audit().last { it.optString("operation") == "execute" }.getString("id")
        plane.saveModel("fixture-provider", current().copy(displayName = "Renamed later"))
        assertEquals("SETTINGS_CHANGED_SINCE_AUDIT", runCatching { plane.rollbackJson(first, SettingsActorKind.LOCAL_USER) }.exceptionOrNull()?.message)
        assertEquals("Renamed later", current().displayName)
    }

    @Test fun unknownFieldsInvalidContextAndRemoteRequestsCannotChangeTheModel() = runBlocking {
        suspend fun apply(value: JSONObject, actor: SettingsActorKind = SettingsActorKind.LOCAL_AGENT) = plane.applyJson("settings.model.configure",
            JSONObject().put("providerId", "fixture-provider").put("modelId", original.id).put("value", value), actor)
        assertTrue(runCatching { apply(JSONObject().put("contextWindowOverride", 0)) }.isFailure)
        assertTrue(runCatching { apply(JSONObject().put("customHeaders", org.json.JSONArray())) }.isFailure)
        assertTrue(runCatching { apply(JSONObject().put("contextWindowOverride", 8192), SettingsActorKind.REMOTE_AGENT) }.isFailure)
        assertEquals(4096, current().contextWindowOverride)
        Unit
    }

    @Test fun agentCanConfigureAndDeleteModelByWireModelId() = runBlocking {
        val updated = plane.applyJson(
            "settings.model.configure",
            JSONObject()
                .put("providerId", "fixture-provider")
                .put("modelId", original.modelId)
                .put("value", JSONObject().put("isEnabled", false)),
            SettingsActorKind.LOCAL_AGENT,
            sourceAgent = "model-operator",
        )
        assertFalse(current().isEnabled)
        assertEquals(original.modelId, updated.getString("modelId"))

        val deleted = plane.applyJson(
            "settings.model.delete",
            JSONObject()
                .put("providerId", "fixture-provider")
                .put("modelId", original.modelId),
            SettingsActorKind.LOCAL_AGENT,
            sourceAgent = "model-operator",
        )
        assertTrue(deleted.getBoolean("deleted"))
        assertEquals(original.id, deleted.getString("deletedId"))
        assertTrue(ProviderRepository.providerById("fixture-provider")!!.models.isEmpty())
    }

    @Test fun repeatedDisableAndDeleteAreIdempotentButOtherRequestsStillFail() = runBlocking {
        suspend fun apply(operation: String, provider: String, id: String, value: JSONObject? = null): JSONObject {
            val parameters = JSONObject().put("providerId", provider).put("modelId", id)
            if (value != null) parameters.put("value", value)
            return plane.applyJson(operation, parameters, SettingsActorKind.LOCAL_AGENT)
        }
        val disable = JSONObject().put("isEnabled", false)
        apply("settings.model.configure", "fixture-provider", original.id, disable)
        apply("settings.model.configure", "fixture-provider", original.id, disable)
        assertFalse(current().isEnabled)
        assertTrue(apply("settings.model.delete", "fixture-provider", original.id).getBoolean("deleted"))
        assertTrue(apply("settings.model.delete", "fixture-provider", original.id).getBoolean("alreadyAbsent"))
        assertTrue(apply("settings.model.configure", "fixture-provider", original.id, disable).getBoolean("alreadyAbsent"))
        assertTrue(runCatching { apply("settings.model.delete", "missing-provider", original.id) }.isFailure)
        assertTrue(runCatching { apply("settings.model.configure", "missing-provider", original.id, disable) }.isFailure)
        assertTrue(runCatching {
            apply("settings.model.configure", "fixture-provider", original.id, JSONObject().put("isEnabled", true))
        }.isFailure)
        assertTrue(runCatching {
            apply("settings.model.configure", "fixture-provider", original.id,
                JSONObject().put("isEnabled", false).put("unknown", true))
        }.isFailure)
    }

    @Test fun failedCleanupRechecksHealthAndBothModelIdentities() = runBlocking {
        val sameName = original.copy(id = "model-two", modelId = "other-wire")
        val privateModel = original.copy(customHeaders = listOf(CustomHeader("X-Private", "header-secret-fixture")))
        ModelRepository.saveModel("fixture-provider", privateModel)
        val savedSameName = ModelRepository.saveModel("fixture-provider", sameName)
        val ref = UnavailableModelRef("fixture-provider", "Fixture", original.id, original.displayName, original.modelId, "MODEL_NOT_FOUND")
        val health = ProviderConnectionHealthStore
        val key = ModelHealthKey("fixture-provider", original.id)

        health.recordModel(context, "fixture-provider", original.copy(modelId = "old-wire"), false, "MODEL_NOT_FOUND")
        assertEquals(0, NexoModelCatalog.cleanUnavailableModels(listOf(ref), delete = true))
        health.recordModel(context, "fixture-provider", original, true, "recovered")
        assertEquals(0, NexoModelCatalog.cleanUnavailableModels(listOf(ref), delete = true))
        health.recordModel(context, "fixture-provider", original, false, "MODEL_NOT_FOUND")
        assertEquals(0, NexoModelCatalog.cleanUnavailableModels(listOf(ref.copy(wireModelId = "old-wire")), delete = true))
        assertEquals(1, NexoModelCatalog.cleanUnavailableModels(listOf(ref), delete = false))
        assertFalse(current().isEnabled)
        assertEquals(privateModel.customHeaders, current().customHeaders)
        assertNull(health.modelRecords.value[key])
        assertEquals(0, NexoModelCatalog.cleanUnavailableModels(listOf(ref), delete = false))

        health.recordModel(context, "fixture-provider", original, false, "MODEL_NOT_FOUND")
        assertEquals(1, NexoModelCatalog.cleanUnavailableModels(listOf(ref), delete = true))
        assertEquals(listOf(savedSameName), ProviderRepository.providerById("fixture-provider")!!.models)
        assertNull(health.modelRecords.value[key])
        assertEquals("provider-private-fixture", ProviderRepository.providerById("fixture-provider")!!.apiKey)
    }

    @Test fun deletingLocalSelectionPrunesOnlyItsCandidateBinding() = runBlocking {
        val other = original.copy(id = "model-two", modelId = "other-wire")
        val savedOther = ModelRepository.saveModel("fixture-provider", other)
        val removed = ModelCandidateBinding("fixture-provider", original.id, purpose = ModelCandidatePurpose.ALL)
        val retained = ModelCandidateBinding("fixture-provider", other.id, purpose = ModelCandidatePurpose.ALL, priority = 1)
        SettingsDataStore.setModelCandidateSettings(ModelCandidateSettings(globalOrder = true, candidates = listOf(removed, retained)))
        assertEquals(0, NexoModelCatalog.cleanLocalSelection("fixture-provider", listOf(original.copy(modelId = "old-wire")), true))
        assertEquals(listOf(removed, retained), SettingsDataStore.modelCandidateSettings().candidates)
        assertEquals(1, NexoModelCatalog.cleanLocalSelection("fixture-provider", listOf(original), true))
        assertEquals(listOf(retained.copy(priority = 0)), SettingsDataStore.modelCandidateSettings().candidates)
        assertEquals(listOf(savedOther), ProviderRepository.providerById("fixture-provider")!!.models)
    }
}
