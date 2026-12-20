package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.CustomBody
import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.data.provider.BuiltinProviders
import io.github.mangi.nexo.application.model.ProviderConfigDraft
import io.github.mangi.nexo.application.model.providerAccountAuthMode
import io.github.mangi.nexo.application.model.toProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GeminiProviderConfigurationTest {
    @Test fun geminiReasoningRespectsOverridesAndUnknownCapability() {
        val provider = GeminiProviderSetting(id = "g", name = "Gemini")
        val unknown = Model(id = "m", modelId = "unknown-model", displayName = "Unknown")
        assertNull(RuntimeConfigRepository.reasoningCapabilities(provider, unknown))
        assertNull(RuntimeConfigRepository.reasoningCapabilities(provider,
            unknown.copy(modelId = "gemini-3.8-flash", reasoningOverride = false)))
        assertTrue(RuntimeConfigRepository.reasoningCapabilities(provider, unknown.copy(reasoningOverride = true)) != null)
    }
    private val context = RuntimeEnvironment.getApplication()

    @After
    fun closeDatabaseBeforeRobolectricTeardown() = NexoDatabase.closeForTests()

    @Before
    fun setUp() {
        NexoDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        SettingsDataStore.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
        AgentMemoryRepository.init(context)
        runBlocking {
            SettingsDataStore.setSelection(null, null)
            SettingsDataStore.setOfficialModelCatalogRevision(3)
        }
    }

    @Test
    fun customNativeProxyRoundTripsCopiesAndProjectsWithoutAnOpenAiEndpoint() = runBlocking {
        val source = GeminiProviderSetting(
            id = "native-gemini", name = "原生代理", baseUrl = "https://proxy.example/v1beta", apiKey = "fixture-key",
            hostedWebSearchEnabled = true,
            customHeaders = listOf(CustomHeader("x-fixture", "value")),
            customBody = listOf(CustomBody("generation_config.temperature", JsonPrimitive(0.4))),
            models = listOf(Model(id = "native-model", modelId = "gemini-3.8-flash", displayName = "Flash")),
        )
        ProviderRepository.addProvider(source)
        val stored = requireNotNull(ProviderRepository.providerById(source.id))
        assertEquals(source, stored)
        val copied = requireNotNull(ProviderRepository.copyProvider(source.id))
        assertTrue(copied is GeminiProviderSetting)
        assertEquals(ProviderSourceTypes.GEMINI, copied.sourceType)
        assertTrue(copied.id != source.id && copied.models.single().id != source.models.single().id)
        assertTrue(copied.hostedWebSearchEnabled)
        val config = RuntimeConfigRepository.buildRuntimeConfig(stored, stored.models.single().copy(reasoningOverride = false))
        assertEquals(ProviderTypes.GEMINI, config.providerType)
        assertEquals(ProviderSourceTypes.GEMINI, config.providerSourceType)
        assertEquals("", config.openAiEndpointMode)
        assertEquals(ReasoningEffort.OFF, config.reasoningEffort)
        assertNull(config.reasoningCapabilities)
        val raw = Json.encodeToString<ProviderSetting>(stored)
        assertEquals(stored, Json.decodeFromString<ProviderSetting>(raw))
    }

    @Test
    fun unknownManualModelUsesDefaultWithoutInventingThinkingCapabilities() {
        val config = RuntimeConfigRepository.buildRuntimeConfig(
            GeminiProviderSetting(id = "manual-gemini", name = "Gemini"),
            Model(id = "manual-model", modelId = "gemini-future", displayName = "手动模型"),
        )
        assertEquals(ReasoningEffort.OFF, config.reasoningEffort)
        assertFalse(config.thinkingEnabled)
        assertNull(config.reasoningCapabilities)
    }

    @Test
    fun builtinMergeAppendsGeminiAndPreservesTheSelectedCompatibleConnection() = runBlocking {
        val source = CustomProviderSetting(
            id = "existing-gemini-compatible", name = "原有兼容连接",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai", apiKey = "fixture-key",
            models = listOf(Model(id = "existing-model", modelId = "gemini-3.8-flash", displayName = "原模型")),
        )
        val added = ProviderRepository.addProvider(source)
        SettingsDataStore.setSelection(source.id, source.models.single().id)
        ProviderRepository.ensureBuiltInsMerged()
        val providers = ProviderRepository.allProviders()
        assertEquals(added, providers.single { it.id == source.id })
        val gemini = providers.single { it.id == BuiltinProviders.GEMINI_ID }
        assertTrue(gemini is GeminiProviderSetting)
        assertEquals(source.id, SettingsDataStore.settings().selectedProviderId)
        assertEquals(source.models.single().id, SettingsDataStore.settings().selectedModelId)
        assertEquals(BuiltinProviders.providerById(BuiltinProviders.GEMINI_ID)?.let {
            io.github.mangi.nexo.data.provider.OfficialModelCatalog.modelsForProvider(it).size
        }, gemini.models.size)
    }

    @Test
    fun configurationDraftRetainsNativeProtocolAndSearchToggle() {
        val source = GeminiProviderSetting(id = "native", name = "Gemini")
        val draft = ProviderConfigDraft.from(source).copy(
            name = "修改后的名称", baseUrl = "https://proxy.example/v1beta", apiKey = "fixture-key",
            hostedWebSearchEnabled = true,
        )
        val updated = draft.toProvider(source)
        assertTrue(updated is GeminiProviderSetting)
        assertEquals(draft, ProviderConfigDraft.from(updated))
        assertEquals("", draft.endpointMode)
        assertNull(providerAccountAuthMode(updated))
    }

    @Test
    fun backupUsesNewVersionAndRestoresTheNativeType() = runBlocking {
        val source = GeminiProviderSetting(id = "backup-gemini", name = "备份 Gemini", hostedWebSearchEnabled = true)
        ProviderRepository.addProvider(source)
        val output = ByteArrayOutputStream()
        NexoBackupRepository.export(context, output)
        val raw = output.toString(Charsets.UTF_8.name())
        val document = Json.decodeFromString<NexoBackupDocument>(raw)
        assertEquals(NexoBackupDocument.SCHEMA_VERSION, document.schemaVersion)
        assertTrue(document.schemaVersion > 3)
        assertEquals(ProviderTypes.GEMINI, document.providers.single { it.provider.id == source.id }.provider.type)
        ProviderRepository.deleteProvider(source.id)
        assertNull(ProviderRepository.providerById(source.id))
        NexoBackupRepository.import(context, ByteArrayInputStream(output.toByteArray()))
        val restored = ProviderRepository.providerById(source.id)
        assertTrue(restored is GeminiProviderSetting)
        assertTrue(requireNotNull(restored).hostedWebSearchEnabled)
        assertFalse(restored.isBuiltIn)
    }
}
