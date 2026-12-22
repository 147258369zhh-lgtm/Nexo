package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.agent.voice.SpeechCredentialPolicy
import io.github.mangi.nexo.data.model.CloudBailianConfig
import io.github.mangi.nexo.data.model.CloudDeepSeekConfig
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.model.GeminiEndpointMode
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.GeminiTtsConfig
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.resolveCloudProviderCredentials
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.Assert.assertTrue

class SharedProviderCredentialsTest {
    private val deepSeek = OpenAiCompatibleProviderSetting(
        id = "ds", name = "DeepSeek", apiKey = "ds-key", baseUrl = "https://api.deepseek.com/v1",
        sourceType = ProviderSourceTypes.DEEPSEEK,
    )
    private val bailian = OpenAiCompatibleProviderSetting(
        id = "bl", name = "Bailian", apiKey = "bl-key", baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        sourceType = ProviderSourceTypes.BAILIAN,
    )
    private val gemini = GeminiProviderSetting(id = "google", name = "Gemini", apiKey = "studio-key")

    @Test fun deepSeekReusesOnlyOfficialTlsBinding() {
        assertEquals("ds-key", SharedProviderCredentials.deepSeek("https://api.deepseek.com/", listOf(deepSeek)))
        for (url in listOf("http://api.deepseek.com", "https://api.deepseek.com.example", "https://api.deepseek.com:444",
            "https://api.deepseek.com/not-v1", "https://api.deepseek.com?key=1", "https://api.deepseek.com#f",
            "https://user@api.deepseek.com", "https://api.deepseek.com/%2Fv1")) {
            assertNull(url, SharedProviderCredentials.deepSeek(url, listOf(deepSeek)))
            assertNull(url, SharedProviderCredentials.deepSeek("https://api.deepseek.com", listOf(deepSeek.copy(baseUrl = url))))
        }
    }

    @Test fun realtimeCredentialsRequireOfficialEnabledApiKeyAccounts() {
        val openAi = OpenAiCompatibleProviderSetting(id = "openai", name = "OpenAI", apiKey = " oa-key ",
            baseUrl = "https://api.openai.com/v1", sourceType = ProviderSourceTypes.OPENAI)
        assertEquals(ProviderSourceTypes.OPENAI, SharedProviderCredentials.realtimeSource(openAi))
        assertEquals("oa-key", SharedProviderCredentials.realtimeKey(openAi, ProviderSourceTypes.OPENAI))
        assertEquals(ProviderSourceTypes.GEMINI, SharedProviderCredentials.realtimeSource(gemini))
        assertEquals("studio-key", SharedProviderCredentials.realtimeKey(gemini, ProviderSourceTypes.GEMINI))
        assertNull(SharedProviderCredentials.realtimeKey(openAi, ProviderSourceTypes.GEMINI))
        assertNull(SharedProviderCredentials.realtimeKey(openAi.copy(apiKey = "oa*k*y"), ProviderSourceTypes.OPENAI))

        assertEquals(ProviderSourceTypes.OPENAI, SharedProviderCredentials.realtimeSource(openAi.copy(apiKey = "")))
        listOf("", " \t ", "key\nvalue", "token\n", "k ey").forEach {
            assertNull(SharedProviderCredentials.realtimeKey(openAi.copy(apiKey = it), ProviderSourceTypes.OPENAI))
        }
        val invalid = listOf(
            openAi.copy(isEnabled = false), openAi.copy(authMode = ProviderAuthModes.OPENAI_CHATGPT),
            openAi.copy(baseUrl = "https://api.openai.com.evil/v1"), openAi.copy(baseUrl = "http://api.openai.com/v1"),
            openAi.copy(baseUrl = "https://api.openai.com:444/v1"), openAi.copy(baseUrl = "https://api.openai.com/v1?x=1"),
            openAi.copy(baseUrl = "https://user@api.openai.com/v1"), openAi.copy(baseUrl = "https://api.openai.com/v1#frag"),
        )
        invalid.forEach {
            assertNull(it.baseUrl + it.authMode, SharedProviderCredentials.realtimeSource(it))
            assertNull(SharedProviderCredentials.realtimeKey(it, ProviderSourceTypes.OPENAI))
        }
        assertNull(SharedProviderCredentials.realtimeSource(gemini.copy(geminiEndpointMode = GeminiEndpointMode.VERTEX_STANDARD)))
        assertNull(SharedProviderCredentials.realtimeSource(gemini.copy(baseUrl = "https://generativelanguage.googleapis.com/proxy")))
        assertNull(SharedProviderCredentials.realtimeSource(bailian))
    }

    @Test fun disabledOAuthAndAmbiguousAccountsDoNotSupplyCredentials() {
        val target = "https://api.deepseek.com/v1"
        assertNull(SharedProviderCredentials.deepSeek(target, listOf(deepSeek.copy(isEnabled = false))))
        assertNull(SharedProviderCredentials.deepSeek(target, listOf(deepSeek.copy(authMode = ProviderAuthModes.OPENAI_CHATGPT))))
        assertNull(SharedProviderCredentials.deepSeek(target, listOf(deepSeek, deepSeek.copy(id = "second", apiKey = "other"))))
        assertEquals("ds-key", SharedProviderCredentials.deepSeek(target, listOf(deepSeek, deepSeek.copy(id = "second", apiKey = ""))))
    }

    @Test fun geminiSpeechUsesStudioOnlyAndLeavesSavedCredentialsUntouched() = runBlocking {
        val config = SpeechSettings(tts = TtsProvider.GEMINI)
        val blank = SpeechCredentials()
        assertEquals("studio-key", SpeechCredentialPolicy.resolve(config, blank, true) { listOf(gemini) }.geminiTts)
        assertEquals("", blank.geminiTts)
        assertEquals(blank, SpeechCredentialPolicy.resolve(config, blank, true) {
            listOf(gemini.copy(geminiEndpointMode = GeminiEndpointMode.VERTEX_STANDARD),
                gemini.copy(id = "express", geminiEndpointMode = GeminiEndpointMode.VERTEX_EXPRESS))
        })
        assertEquals(blank, SpeechCredentialPolicy.resolve(config.copy(geminiTts = GeminiTtsConfig(baseUrl = "https://proxy.example")), blank, true) { listOf(gemini) })
        val explicit = SpeechCredentials(geminiTts = "speech-key")
        assertEquals(explicit, SpeechCredentialPolicy.resolve(config, explicit, true) { error("Should not load providers when a dedicated credential exists") })
    }

    @Test fun cloudBindingsAreIndependentAndDoNotOverrideDedicatedAccountOrDisabledMasterSwitch() {
        val providers = listOf(deepSeek, bailian, gemini)
        val blank = CloudToolsCredentials()
        val ready = CloudToolsSettings(enabled = true, bailian = CloudBailianConfig(baseUrl = "https://dashscope.aliyuncs.com"))
        val effective = resolveCloudProviderCredentials(ready, blank, providers)
        assertEquals(ready, effective.settings)
        assertEquals(providers, effective.imageProviders)
        assertEquals("ds-key", effective.credentials.deepSeekApiKey)
        assertEquals("bl-key", effective.credentials.bailianApiKey)
        assertEquals("", blank.bailianApiKey)
        assertEquals("separate", resolveCloudProviderCredentials(ready, blank.copy(bailianApiKey = "separate"), providers).credentials.bailianApiKey)
        assertEquals(blank, resolveCloudProviderCredentials(ready.copy(enabled = false), blank, providers).credentials)
        val custom = ready.copy(deepSeek = CloudDeepSeekConfig(baseUrl = "https://proxy.example"),
            bailian = CloudBailianConfig(workspaceId = "workspace"))
        assertEquals(blank, resolveCloudProviderCredentials(custom, blank, providers).credentials)
    }
    @Test fun accountBindingWinsOverDedicatedAndNeverReassignsOnRemoval() = runBlocking {
        val other = deepSeek.copy(id = "other", apiKey = "other-key")
        val settings = CloudToolsSettings(enabled = true, deepSeekAccountId = other.id)
        val stored = CloudToolsCredentials(deepSeekApiKey = "independent")
        assertEquals("other-key", resolveCloudProviderCredentials(settings, stored, listOf(deepSeek, other)).credentials.deepSeekApiKey)
        assertEquals("", resolveCloudProviderCredentials(settings, stored, listOf(deepSeek)).credentials.deepSeekApiKey)
        val speech = SpeechSettings(tts = TtsProvider.DEEPSEEK, ttsAccountId = other.id)
        assertEquals("other-key", SpeechCredentialPolicy.resolve(speech, SpeechCredentials(deepSeekTts = "local"), true) {
            listOf(deepSeek, other)
        }.deepSeekTts)
        val missing = runCatching { SpeechCredentialPolicy.resolve(speech, SpeechCredentials(deepSeekTts = "local"), true) {
            listOf(deepSeek)
        } }.exceptionOrNull()
        assertTrue(missing is io.github.mangi.nexo.agent.voice.SpeechFailure)
    }

    @Test fun audioCanShareOneConnectionWithoutCopyingOrCrossingCloudRegions() = runBlocking {
        val recognition = io.github.mangi.nexo.data.model.SpeechConnectionSource.RECOGNITION
        val config = SpeechSettings(tts = TtsProvider.QWEN, ttsConnectionSource = recognition)
        val credentials = SpeechCredentials(qwenAsr = "voice-key")
        assertEquals("voice-key", SpeechCredentialPolicy.resolve(config, credentials, true) { emptyList() }.qwenTts)
        assertEquals("", credentials.qwenTts)
        val intl = config.copy(qwenTts = io.github.mangi.nexo.data.model.QwenSpeechConfig(
            region = io.github.mangi.nexo.data.model.SpeechRegion.SINGAPORE))
        assertTrue(runCatching { SpeechCredentialPolicy.resolve(intl, credentials, true) { emptyList() } }.isFailure)
    }

    @Test fun sameBaiduCloudAccountCanBeExplicitlyReusedButNotFromAnUnknownHost() = runBlocking {
        val config = SpeechSettings(tts = TtsProvider.BAIDU,
            ttsConnectionSource = io.github.mangi.nexo.data.model.SpeechConnectionSource.CLOUD)
        val stored = CloudToolsCredentials(baiduApiKey = "cloud-id", baiduSecretKey = "cloud-key")
        val effective = SpeechCredentialPolicy.resolve(config, SpeechCredentials(), true,
            cloud = { CloudToolsSettings() to stored }) { emptyList() }
        assertEquals("cloud-id", effective.baiduTtsApiKey)
        assertEquals("cloud-key", effective.baiduTtsSecretKey)
        assertTrue(runCatching { SpeechCredentialPolicy.resolve(config, SpeechCredentials(baiduTtsApiKey = "not-a-fallback"),
            true, cloud = { CloudToolsSettings(baidu = io.github.mangi.nexo.data.model.CloudBaiduConfig("https://proxy.example")) to stored }) {
            emptyList()
        } }.isFailure)
    }

}
