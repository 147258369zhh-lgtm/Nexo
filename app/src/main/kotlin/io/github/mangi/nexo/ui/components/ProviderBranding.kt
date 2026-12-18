package io.github.mangi.nexo.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.ProviderEndpoint
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import io.github.mangi.nexo.data.provider.ProviderSourceResolver
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import top.yukonga.miuix.kmp.basic.Icon

@DrawableRes
internal fun providerBrandLogoRes(provider: ProviderSetting): Int? {
    if (isMagpieProvider(provider)) {
        return R.drawable.brand_logo_magpie
    }
    providerBrandLogoRes(ProviderSourceRegistry.resolve(provider))?.let { return it }
    if (isLocalRuntimeProvider(provider)) {
        return R.drawable.brand_logo_local
    }
    return null
}

@DrawableRes
internal fun providerBrandLogoRes(sourceType: String): Int? {
    when (sourceType.trim().lowercase()) {
        "magpie",
        "magpie-gateway",
        "magpie_gateway",
        EmbeddedMagpieConnection.MODE,
        EmbeddedMagpieConnection.GATEWAY_MODE,
        -> return R.drawable.brand_logo_magpie
        "local",
        "local-runtime",
        "local_runtime",
        -> return R.drawable.brand_logo_local
    }
    return when (ProviderSourceResolver.normalize(sourceType)) {
        ProviderSourceTypes.OPENAI -> R.drawable.provider_logo_openai
        ProviderSourceTypes.XAI -> R.drawable.model_logo_grok
        ProviderSourceTypes.GEMINI -> R.drawable.model_logo_gemini
        ProviderSourceTypes.ANTHROPIC -> R.drawable.provider_logo_anthropic
        ProviderSourceTypes.BAILIAN -> R.drawable.provider_logo_bailian
        ProviderSourceTypes.DEEPSEEK -> R.drawable.provider_logo_deepseek
        ProviderSourceTypes.MOONSHOT -> R.drawable.provider_logo_kimi
        ProviderSourceTypes.MIMO -> R.drawable.provider_logo_mimo
        ProviderSourceTypes.MINIMAX -> R.drawable.provider_logo_minimax
        ProviderSourceTypes.STEPFUN -> R.drawable.provider_logo_stepfun
        ProviderSourceTypes.SILICONFLOW -> R.drawable.provider_logo_siliconflow
        ProviderSourceTypes.OPENROUTER -> R.drawable.provider_logo_openrouter
        ProviderSourceTypes.TENCENT_TOKENHUB -> R.drawable.model_logo_hunyuan
        else -> null
    }
}

internal fun isMagpieProvider(provider: ProviderSetting): Boolean =
    provider.usesMagpieGateway ||
        provider.usesEmbeddedMagpie ||
        provider.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID ||
        provider.baseUrl.contains("magpie.local", ignoreCase = true)

internal fun isLocalRuntimeProvider(provider: ProviderSetting): Boolean {
    if (isMagpieProvider(provider)) return false
    if (provider.id.startsWith("nexo-local-model-runtime")) return true
    if (provider.models.any { it.source == ModelSource.LOCAL }) return true
    return ProviderEndpoint.isLocalOrPrivate(provider.baseUrl)
}

/**
 * Resolves every Magpie OAuth agent, CN software account, and platform preset ID to a real
 * drawable brand mark (never falling back to text-letter boxes).
 */
@DrawableRes
internal fun magpieBrandLogoRes(idOrAgent: String): Int =
    when (idOrAgent.trim().lowercase()) {
        "codex", "codex-oauth", "codex-device", "chatgpt-api", "openai" -> R.drawable.provider_logo_openai
        "claude", "anthropic" -> R.drawable.model_logo_claude
        "gemini", "google" -> R.drawable.model_logo_gemini
        "grok", "xai", "x-ai" -> R.drawable.model_logo_grok
        "copilot", "github-copilot" -> R.drawable.brand_logo_github_copilot
        "antigravity" -> R.drawable.brand_logo_antigravity
        "workbuddy", "workbuddy-ai" -> R.drawable.brand_logo_workbuddy
        "trae", "trae-cn", "trae-cn-ent" -> R.drawable.brand_logo_trae
        "qoder-cn", "qoder" -> R.drawable.brand_logo_qoder
        "qwenwork", "qwen-cn", "qwen-token-plan", "qwen" -> R.drawable.model_logo_qwen
        "bailian-token-plan", "bailian-decision", "bailian" -> R.drawable.provider_logo_bailian
        "mimo-app", "xiaomi", "mimo" -> R.drawable.provider_logo_mimo
        "zcode", "zcode-bigmodel", "zcode-zai", "zhipu", "glm" -> R.drawable.model_logo_zai
        "deepseek" -> R.drawable.provider_logo_deepseek
        "moonshot-cn", "kimi-code-cn", "moonshot", "kimi" -> R.drawable.provider_logo_kimi
        "minimax-cn", "minimax" -> R.drawable.provider_logo_minimax
        "stepfun-cn", "stepfun" -> R.drawable.provider_logo_stepfun
        "volcengine", "volcengine-decision", "doubao" -> R.drawable.model_logo_doubao
        "tencent-cloud", "hunyuan" -> R.drawable.model_logo_hunyuan
        "meta" -> R.drawable.model_logo_meta
        "mistral" -> R.drawable.model_logo_mistral
        "baidu-qianfan", "baidu" -> R.drawable.brand_logo_baidu
        "huaweicloud", "huawei" -> R.drawable.brand_logo_huawei
        "longcat" -> R.drawable.brand_logo_longcat
        "siliconflow" -> R.drawable.provider_logo_siliconflow
        "modelscope" -> R.drawable.brand_logo_modelscope
        "openrouter" -> R.drawable.provider_logo_openrouter
        "302ai" -> R.drawable.brand_logo_302ai
        "aihubmix" -> R.drawable.brand_logo_aihubmix
        "cherryin" -> R.drawable.brand_logo_cherryin
        "yylx" -> R.drawable.brand_logo_yylx
        "local", "local-runtime", "local_runtime" -> R.drawable.brand_logo_local
        "magpie", "gateway" -> R.drawable.brand_logo_magpie
        else -> R.drawable.brand_logo_magpie
    }

/**
 * Renders any raster `.webp` or VectorDrawable `.xml` AI brand logo inside a unified ColorOS
 * rounded-squircle avatar with a subtle backing surface and ultra-hairline rim.
 */
@Composable
internal fun UnifiedBrandAvatar(
    @DrawableRes logoRes: Int?,
    fallbackIcon: ImageVector = Icons.Rounded.Hub,
    tint: Color = Color(0xFF2E6BFF),
    size: Dp = 36.dp,
    cornerRadius: Dp = 10.dp,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalNexoThemeTokens.current.isDark
    val shape = smoothShape(cornerRadius)
    if (logoRes != null) {
        val containerBg = if (isDark) Color(0xFF1F242E) else Color.White
        val borderColor = if (isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.06f)
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(containerBg, shape)
                .border(0.5.dp, borderColor, shape),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(logoRes),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    } else {
        val containerBg = tint.copy(alpha = if (isDark) 0.18f else 0.11f)
        val borderColor = tint.copy(alpha = if (isDark) 0.24f else 0.14f)
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(containerBg, shape)
                .border(0.5.dp, borderColor, shape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = fallbackIcon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(size * 0.54f),
            )
        }
    }
}

@DrawableRes
internal fun modelBrandLogoRes(modelId: String): Int? {
    val normalized = modelId.trim().lowercase()
    if (normalized.isEmpty()) return null
    return MODEL_BRAND_RULES.firstOrNull { it.pattern.containsMatchIn(normalized) }?.logo
}

@DrawableRes
internal fun modelOrProviderBrandLogoRes(modelId: String?, sourceType: String?): Int? =
    modelId?.let(::modelBrandLogoRes)
        ?: sourceType?.let(::providerBrandLogoRes)

private data class ModelBrandRule(
    @param:DrawableRes val logo: Int,
    val pattern: Regex,
)

private val MODEL_BRAND_RULES = listOf(
    ModelBrandRule(
        logo = R.drawable.provider_logo_openai,
        pattern = modelFamilyPattern("gpt", "o1", "o3", "o4", "codex"),
    ),
    ModelBrandRule(R.drawable.model_logo_claude, modelFamilyPattern("claude")),
    ModelBrandRule(R.drawable.provider_logo_kimi, modelFamilyPattern("kimi", "moonshot")),
    ModelBrandRule(R.drawable.model_logo_qwen, modelFamilyPattern("qwen", "qwq", "qvq")),
    ModelBrandRule(R.drawable.provider_logo_deepseek, modelFamilyPattern("deepseek")),
    ModelBrandRule(R.drawable.provider_logo_mimo, modelFamilyPattern("mimo")),
    ModelBrandRule(R.drawable.provider_logo_minimax, modelFamilyPattern("minimax", "abab")),
    ModelBrandRule(
        logo = R.drawable.provider_logo_stepfun,
        pattern = Regex("(?:^|[/_:.-])(?:stepfun(?:$|[/_:.-]|\\d)|step[-_]?\\d)"),
    ),
    ModelBrandRule(
        logo = R.drawable.model_logo_zai,
        pattern = Regex("(?:^|[/_:.-])glm[-_]?[45](?:$|[/_:.-]|\\d)"),
    ),
    ModelBrandRule(R.drawable.model_logo_chatglm, modelFamilyPattern("glm", "chatglm")),
    ModelBrandRule(R.drawable.model_logo_gemini, modelFamilyPattern("gemini")),
    ModelBrandRule(R.drawable.model_logo_gemma, modelFamilyPattern("gemma")),
    ModelBrandRule(R.drawable.model_logo_grok, modelFamilyPattern("grok")),
    ModelBrandRule(R.drawable.model_logo_meta, modelFamilyPattern("llama")),
    ModelBrandRule(
        logo = R.drawable.model_logo_mistral,
        pattern = modelFamilyPattern("mistral", "mixtral", "codestral"),
    ),
    ModelBrandRule(R.drawable.model_logo_doubao, modelFamilyPattern("doubao")),
    ModelBrandRule(R.drawable.model_logo_hunyuan, modelFamilyPattern("hunyuan")),
    ModelBrandRule(R.drawable.model_logo_yi, modelFamilyPattern("yi")),
    ModelBrandRule(R.drawable.brand_logo_minicpm, modelFamilyPattern("minicpm")),
)

@DrawableRes
internal fun localModelBrandLogoRes(idOrName: String): Int? {
    val raw = idOrName.trim()
    if (raw.isEmpty()) return null
    modelBrandLogoRes(raw)?.let { return it }
    val lower = raw.lowercase()
    return when {
        "qwen" in lower || "千问" in raw -> R.drawable.model_logo_qwen
        "gemma" in lower || "gemini" in lower || "google" in lower -> R.drawable.model_logo_gemma
        "minicpm" in lower || "面壁" in raw -> R.drawable.brand_logo_minicpm
        "deepseek" in lower -> R.drawable.provider_logo_deepseek
        "llama" in lower || "meta" in lower -> R.drawable.model_logo_meta
        "mistral" in lower || "mixtral" in lower -> R.drawable.model_logo_mistral
        "glm" in lower || "chatglm" in lower -> R.drawable.model_logo_chatglm
        "doubao" in lower -> R.drawable.model_logo_doubao
        "hunyuan" in lower -> R.drawable.model_logo_hunyuan
        "mimo" in lower -> R.drawable.provider_logo_mimo
        "kimi" in lower || "moonshot" in lower -> R.drawable.provider_logo_kimi
        else -> null
    }
}

private fun modelFamilyPattern(vararg names: String): Regex {
    val alternatives = names.joinToString("|") { Regex.escape(it) }
    return Regex("(?:^|[/_:.-])(?:$alternatives)(?:$|[/_:.-]|\\d)")
}
