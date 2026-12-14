package io.github.mangi.nexo.ui.components

import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.provider.BuiltinProviders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ProviderBrandingTest {
    @Test
    fun resolvesKnownModelFamiliesFromModelIds() {
        val cases = mapOf(
            "gpt-5.6-sol" to R.drawable.provider_logo_openai,
            "openai/o3" to R.drawable.provider_logo_openai,
            "vendor/codex-mini" to R.drawable.provider_logo_openai,
            "claude-sonnet-5" to R.drawable.model_logo_claude,
            "kimi-k2.6" to R.drawable.provider_logo_kimi,
            "kimi/kimi-k3" to R.drawable.provider_logo_kimi,
            "moonshot-v1-128k" to R.drawable.provider_logo_kimi,
            "qwen3.7-plus" to R.drawable.model_logo_qwen,
            "QWQ-32B" to R.drawable.model_logo_qwen,
            "deepseek/deepseek-v4-pro" to R.drawable.provider_logo_deepseek,
            "mimo-v2.5-pro" to R.drawable.provider_logo_mimo,
            "MiniMax-M3" to R.drawable.provider_logo_minimax,
            "step-3.7-flash" to R.drawable.provider_logo_stepfun,
            "glm-5.2" to R.drawable.model_logo_zai,
            "vendor/glm-4.7" to R.drawable.model_logo_zai,
            "chatglm3" to R.drawable.model_logo_chatglm,
            "glm-3-turbo" to R.drawable.model_logo_chatglm,
            "google/gemini-3.6-flash" to R.drawable.model_logo_gemini,
            "google/gemma-4" to R.drawable.model_logo_gemma,
            "x-ai/grok-5" to R.drawable.model_logo_grok,
            "meta-llama/llama-5" to R.drawable.model_logo_meta,
            "mistralai/mixtral-8x22b" to R.drawable.model_logo_mistral,
            "doubao-2.0-pro" to R.drawable.model_logo_doubao,
            "tencent/hunyuan-turbo" to R.drawable.model_logo_hunyuan,
            "01-ai/yi-large" to R.drawable.model_logo_yi,
        )

        cases.forEach { (modelId, expectedLogo) ->
            assertEquals(modelId, expectedLogo, modelBrandLogoRes(modelId))
        }
    }

    @Test
    fun avoidsShortNameAndOpaqueDeploymentFalsePositives() {
        listOf(
            "",
            "example/chat-model",
            "yield-model",
            "mimosa-v1",
            "step-by-step-model",
            "ep-20260817",
            "glimmer-2",
            "codexify-v1",
            "gptx-v1",
        ).forEach { modelId ->
            assertNull(modelId, modelBrandLogoRes(modelId))
        }
    }

    @Test
    fun prefersModelBrandAndFallsBackToProviderBrand() {
        assertEquals(
            R.drawable.provider_logo_kimi,
            modelOrProviderBrandLogoRes("kimi-k2.6", ProviderSourceTypes.BAILIAN),
        )
        assertEquals(
            R.drawable.model_logo_qwen,
            modelOrProviderBrandLogoRes("qwen3.7-plus", ProviderSourceTypes.OPENROUTER),
        )
        assertEquals(
            R.drawable.provider_logo_bailian,
            modelOrProviderBrandLogoRes("vendor/unknown-chat", ProviderSourceTypes.BAILIAN),
        )
        assertNull(modelOrProviderBrandLogoRes("vendor/unknown-chat", ProviderSourceTypes.CUSTOM))
        assertEquals(
            R.drawable.model_logo_hunyuan,
            providerBrandLogoRes(ProviderSourceTypes.TENCENT_TOKENHUB),
        )
    }

    @Test
    fun resolvesEveryMagpieOAuthAndCnAccountToDedicatedBrandLogo() {
        val oauthAndCnCases = mapOf(
            // Overseas OAuth / device-code accounts
            "codex" to R.drawable.provider_logo_openai,
            "codex-oauth" to R.drawable.provider_logo_openai,
            "codex-device" to R.drawable.provider_logo_openai,
            "chatgpt-api" to R.drawable.provider_logo_openai,
            "copilot" to R.drawable.brand_logo_github_copilot,
            "gemini" to R.drawable.model_logo_gemini,
            "antigravity" to R.drawable.brand_logo_antigravity,
            "claude" to R.drawable.model_logo_claude,
            "grok" to R.drawable.model_logo_grok,
            // CN software accounts
            "workbuddy" to R.drawable.brand_logo_workbuddy,
            "workbuddy-ai" to R.drawable.brand_logo_workbuddy,
            "trae-cn" to R.drawable.brand_logo_trae,
            "trae-cn-ent" to R.drawable.brand_logo_trae,
            "qoder-cn" to R.drawable.brand_logo_qoder,
            "qoder" to R.drawable.brand_logo_qoder,
            "qwenwork" to R.drawable.model_logo_qwen,
            "mimo-app" to R.drawable.provider_logo_mimo,
            "zcode" to R.drawable.model_logo_zai,
            "zcode-bigmodel" to R.drawable.model_logo_zai,
            "zcode-zai" to R.drawable.model_logo_zai,
        )

        oauthAndCnCases.forEach { (idOrAgent, expectedLogo) ->
            val actual = magpieBrandLogoRes(idOrAgent)
            assertEquals(idOrAgent, expectedLogo, actual)
            assertNotEquals("$idOrAgent should not fall back to generic magpie logo", R.drawable.brand_logo_magpie, actual)
        }
        assertEquals(R.drawable.brand_logo_github_copilot, magpieBrandLogoRes("  COPILOT  "))
    }

    @Test
    fun resolvesEveryMajorMagpiePresetToRealBrandLogo() {
        val presetCases = mapOf(
            "deepseek" to R.drawable.provider_logo_deepseek,
            "moonshot-cn" to R.drawable.provider_logo_kimi,
            "kimi-code-cn" to R.drawable.provider_logo_kimi,
            "zhipu" to R.drawable.model_logo_zai,
            "minimax-cn" to R.drawable.provider_logo_minimax,
            "stepfun-cn" to R.drawable.provider_logo_stepfun,
            "xiaomi" to R.drawable.provider_logo_mimo,
            "longcat" to R.drawable.brand_logo_longcat,
            "baidu-qianfan" to R.drawable.brand_logo_baidu,
            "tencent-cloud" to R.drawable.model_logo_hunyuan,
            "huaweicloud" to R.drawable.brand_logo_huawei,
            "volcengine" to R.drawable.model_logo_doubao,
            "volcengine-decision" to R.drawable.model_logo_doubao,
            "meta" to R.drawable.model_logo_meta,
            "mistral" to R.drawable.model_logo_mistral,
            "qwen-cn" to R.drawable.model_logo_qwen,
            "qwen-token-plan" to R.drawable.model_logo_qwen,
            "bailian-token-plan" to R.drawable.provider_logo_bailian,
            "bailian-decision" to R.drawable.provider_logo_bailian,
            "bailian" to R.drawable.provider_logo_bailian,
            "siliconflow" to R.drawable.provider_logo_siliconflow,
            "modelscope" to R.drawable.brand_logo_modelscope,
            "302ai" to R.drawable.brand_logo_302ai,
            "aihubmix" to R.drawable.brand_logo_aihubmix,
            "cherryin" to R.drawable.brand_logo_cherryin,
            "yylx" to R.drawable.brand_logo_yylx,
            "openai" to R.drawable.provider_logo_openai,
            "anthropic" to R.drawable.model_logo_claude,
            "google" to R.drawable.model_logo_gemini,
            "openrouter" to R.drawable.provider_logo_openrouter,
            "magpie" to R.drawable.brand_logo_magpie,
            "gateway" to R.drawable.brand_logo_magpie,
        )

        presetCases.forEach { (presetId, expectedLogo) ->
            assertEquals(presetId, expectedLogo, magpieBrandLogoRes(presetId))
        }
        assertEquals(R.drawable.brand_logo_magpie, magpieBrandLogoRes("unknown-custom-relay"))
    }

    @Test
    fun resolvesMagpieGatewayLocalRuntimeAndBuiltInProviders() {
        assertEquals(R.drawable.brand_logo_magpie, providerBrandLogoRes("magpie"))
        assertEquals(R.drawable.brand_logo_magpie, providerBrandLogoRes("MAGPIE"))
        assertEquals(R.drawable.brand_logo_local, providerBrandLogoRes("local"))

        val gateway = OpenAiCompatibleProviderSetting(
            id = EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID,
            name = "喜鹊网关 · Magpie",
            baseUrl = EmbeddedMagpieConnection.GATEWAY_DEFAULT_BASE_URL,
            endpointMode = EmbeddedMagpieConnection.GATEWAY_MODE,
        )
        assertEquals(R.drawable.brand_logo_magpie, providerBrandLogoRes(gateway))

        val embeddedRelay = OpenAiCompatibleProviderSetting(
            id = "relay-1",
            name = "Magpie Relay",
            baseUrl = "https://relay.example.com/v1",
            endpointMode = EmbeddedMagpieConnection.MODE,
        )
        assertEquals(R.drawable.brand_logo_magpie, providerBrandLogoRes(embeddedRelay))

        val magpieLocalHost = CustomProviderSetting(
            id = "custom-magpie",
            name = "Magpie Local",
            baseUrl = "https://magpie.local/v1",
        )
        assertEquals(R.drawable.brand_logo_magpie, providerBrandLogoRes(magpieLocalHost))

        val localRuntime = CustomProviderSetting(
            id = "nexo-local-model-runtime-gguf",
            name = "本地模型运行时",
            baseUrl = "http://127.0.0.1:9380/v1",
            models = listOf(Model(id = "m1", modelId = "qwen3-1.7b", displayName = "Qwen3", source = ModelSource.LOCAL)),
        )
        assertEquals(R.drawable.brand_logo_local, providerBrandLogoRes(localRuntime))

        val builtinLogos = BuiltinProviders.PROVIDERS.map { provider ->
            val logo = providerBrandLogoRes(provider)
            assertNotNull(provider.id, logo)
            logo
        }
        assertEquals(BuiltinProviders.PROVIDERS.size, builtinLogos.toSet().size)

        val unknownRemote = CustomProviderSetting(
            id = "custom-remote",
            name = "Unknown Remote",
            baseUrl = "https://api.example.com/v1",
        )
        assertNull(providerBrandLogoRes(unknownRemote))
    }
}
