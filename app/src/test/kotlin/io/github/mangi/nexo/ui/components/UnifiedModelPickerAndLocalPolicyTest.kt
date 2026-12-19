package io.github.mangi.nexo.ui.components

import io.github.mangi.nexo.agent.model.LocalModelApplicationService
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRuntime
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSnapshot
import io.github.mangi.nexo.data.repository.LocalModelRuntimeState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UnifiedModelPickerAndLocalPolicyTest {

    @Test
    fun filterUsableGroups_returnsExactThreeByFourActiveChatModels() {
        fun chatModel(id: String, enabled: Boolean = true, sortOrder: Int = 0) = Model(
            id = id,
            modelId = id,
            displayName = id,
            isEnabled = enabled,
            sortOrder = sortOrder,
            toolCall = true,
            attachment = true,
            reasoning = true,
            contextWindow = 128_000,
        )

        val activeProviders = (1..3).map { pIdx ->
            val models = (1..4).map { mIdx -> chatModel("p${pIdx}-m${mIdx}", sortOrder = mIdx) } + listOf(
                chatModel("p${pIdx}-disabled", enabled = false, sortOrder = 10),
                Model(
                    id = "p${pIdx}-image",
                    modelId = "gpt-image-1",
                    displayName = "Image Gen",
                    isEnabled = true,
                    sortOrder = 11,
                ),
                Model(
                    id = "p${pIdx}-asr",
                    modelId = "whisper-1",
                    displayName = "Whisper",
                    isEnabled = true,
                    inputModalities = listOf("audio"),
                    outputModalities = listOf("text"),
                    sortOrder = 12,
                ),
            )
            CustomProviderSetting(
                id = "provider-$pIdx",
                name = "Provider $pIdx",
                baseUrl = "https://api.example$pIdx.com/v1",
                sourceType = ProviderSourceTypes.OPENAI,
                apiKey = "sk-valid-$pIdx",
                isEnabled = true,
                sortOrder = pIdx,
                models = models,
            )
        }

        val noiseProviders = listOf(
            CustomProviderSetting(
                id = "disabled-provider",
                name = "Disabled",
                baseUrl = "https://disabled.example.com/v1",
                apiKey = "sk-disabled",
                isEnabled = false,
                models = listOf(chatModel("disabled-p-model")),
            ),
            CustomProviderSetting(
                id = "unconfigured-key",
                name = "No Key",
                baseUrl = "https://nokey.example.com/v1",
                apiKey = "   ",
                isEnabled = true,
                models = listOf(chatModel("nokey-model")),
            ),
            CustomProviderSetting(
                id = "bad-auth",
                name = "Bad Auth",
                baseUrl = "https://badauth.example.com/v1",
                apiKey = "sk-ok",
                authMode = "legacy_unsupported",
                isEnabled = true,
                models = listOf(chatModel("badauth-model")),
            ),
        )

        val groups = UnifiedModelPickerCatalog.filterUsableGroups(activeProviders + noiseProviders)

        assertEquals(3, groups.size)
        assertEquals(listOf("provider-1", "provider-2", "provider-3"), groups.map { it.providerId })
        groups.forEachIndexed { index, group ->
            assertEquals(4, group.models.size)
            assertEquals(
                (1..4).map { "p${index + 1}-m$it" },
                group.models.map { it.id },
            )
            assertTrue(group.models.all { it.supportsTools && it.supportsVision && it.supportsReasoning })
        }

        val searched = UnifiedModelPickerCatalog.filterByQuery(groups, "p2-m3")
        assertEquals(1, searched.size)
        assertEquals(listOf("p2-m3"), searched.single().models.map { it.id })
    }

    @Test
    fun startText_registersAndLoadsWithoutOverwritingPrimaryModel() = runBlocking {
        val registeredIds = mutableListOf<String>()
        val selectedPrimaryCalls = mutableListOf<Pair<String, Long>>()
        val loadedIds = mutableListOf<String>()
        val loadKinds = mutableListOf<Boolean>()
        val service = LocalModelApplicationService(
            registerTextAction = { id -> registeredIds += id },
            selectBuiltInRuntimeAction = { id, rev -> selectedPrimaryCalls += id to rev },
            readSelectionRevision = { 42L },
            loadTextAction = { record, automatic, beforeLoad ->
                beforeLoad()
                loadKinds += automatic
                loadedIds += record.id
                LocalModelRuntimeSnapshot(recordId = record.id, state = LocalModelRuntimeState.READY)
            },
        )
        val record = LocalModelRecord(
            id = "local-qwen3",
            displayName = "Qwen3 0.6B",
            fileName = "qwen3.litertlm",
            format = LocalModelFormat.LITERT_LM,
            sizeBytes = 1024L,
            sha256 = "abc",
            installedAt = 1L,
            runtime = LocalModelRuntime.BUILT_IN_LITERT_LM,
            boundProviderId = "nexo-local-model-runtime-litert",
            boundModelSelectionId = "local-qwen3",
        )

        val manualResult = service.startText(record, automatic = false)

        assertEquals(LocalModelRuntimeState.READY, manualResult.state)
        assertEquals(listOf("local-qwen3"), registeredIds)
        assertEquals(listOf("local-qwen3"), loadedIds)
        assertEquals(listOf(false), loadKinds)
        assertTrue(
            "startText must NEVER overwrite primary model automatically",
            selectedPrimaryCalls.isEmpty(),
        )

        service.setAsPrimary(record)
        assertEquals(listOf("local-qwen3" to 42L), selectedPrimaryCalls)
    }

    @Test
    fun startSpeech_skipsBindingWhenAutomaticAndBindsOnExplicitUserAction() = runBlocking {
        val warmedUp = mutableListOf<SpeechSettings>()
        val savedBindings = mutableListOf<SpeechSettings>()
        val service = LocalModelApplicationService(
            readSpeechSettingsWithRevision = {
                SpeechSettings(asr = AsrProvider.QWEN_REALTIME, tts = TtsProvider.QWEN) to 7L
            },
            warmUpSpeechAction = { settings, _ -> warmedUp += settings },
            saveSpeechAfterWarmup = { settings, _ -> savedBindings += settings },
        )
        val asrRecord = LocalModelRecord(
            id = "local-asr-onnx",
            displayName = "SenseVoice ASR",
            fileName = "asr.onnx",
            format = LocalModelFormat.ONNX,
            sizeBytes = 2048L,
            sha256 = "def",
            installedAt = 1L,
            inputModalities = listOf("audio"),
            outputModalities = listOf("text"),
        )

        service.startSpeech(asrRecord, automatic = true)
        assertEquals(1, warmedUp.size)
        assertTrue(
            "Automatic speech warmup must not overwrite configured cloud ASR/TTS",
            savedBindings.isEmpty(),
        )

        service.startSpeech(asrRecord, automatic = false)
        assertEquals(2, warmedUp.size)
        assertEquals(1, savedBindings.size)
        assertEquals(AsrProvider.LOCAL, savedBindings.single().asr)
        assertEquals("local-asr-onnx", savedBindings.single().localAsrModelId)
    }

    @Test
    fun zeroUserFacingMagpieStringsRemainInResourcesAndSources() {
        val repoRoot = findRepoRoot()
        val xmlFiles = listOf(
            "app/src/main/res/values/strings_magpie.xml",
            "app/src/main/res/values-zh-rCN/strings_magpie.xml",
            "app/src/main/res/values-b+zh+Hans/strings_magpie.xml",
            "app/src/main/res/values-b+zh+Hant/strings_magpie.xml",
        )
        xmlFiles.forEach { rel ->
            val content = File(repoRoot, rel).readText()
            val visibleText = Regex(">([^<]+)<").findAll(content).map { it.groupValues[1] }.joinToString("\n")
            assertTrue("$rel still contains 喜鹊", "喜鹊" !in visibleText)
            assertTrue("$rel still contains 喜鵲", "喜鵲" !in visibleText)
            assertTrue("$rel still contains Magpie", "Magpie" !in visibleText)
        }

        val ktFiles = listOf(
            "app/src/main/kotlin/io/github/mangi/nexo/ui/pages/providers/MagpieAccountsScreen.kt",
            "app/src/main/kotlin/io/github/mangi/nexo/ui/pages/providers/MagpieAccountCards.kt",
            "app/src/main/kotlin/io/github/mangi/nexo/ui/pages/providers/ProviderConnectionFields.kt",
            "app/src/main/kotlin/io/github/mangi/nexo/data/repository/RemoteModelFetcher.kt",
            "agent-model/src/main/kotlin/io/github/mangi/nexo/data/model/SharedModelCatalog.kt",
            "agent-local-model/src/main/kotlin/io/github/mangi/nexo/agent/model/EmbeddedMagpieDaemon.kt",
            "agent-local-model/src/main/kotlin/io/github/mangi/nexo/agent/model/EmbeddedMagpieProcess.kt",
        )
        ktFiles.forEach { rel ->
            val content = File(repoRoot, rel).readText()
            assertTrue("$rel still contains 喜鹊", "喜鹊" !in content)
            assertTrue("$rel still contains 喜鵲", "喜鵲" !in content)
            assertTrue("$rel still contains \"Magpie OAuth URL\"", "\"Magpie OAuth URL\"" !in content)
        }

        val localModelsHans = File(repoRoot, "app/src/main/res/values-b+zh+Hans/local_models.xml").readText()
        assertTrue(
            "local_models_runtime_started copy must explain primary model is not overwritten",
            "不会覆盖当前主力模型" in localModelsHans,
        )
    }

    private fun findRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            if (File(dir, "app/src/main/res/values/strings_magpie.xml").isFile) return dir
            dir = dir.parentFile ?: return@repeat
        }
        error("Could not locate repository root from ${System.getProperty("user.dir")}")
    }
}
