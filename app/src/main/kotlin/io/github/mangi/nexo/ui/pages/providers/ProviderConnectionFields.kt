@file:android.annotation.SuppressLint("LocalContextGetResourceValueCall")

package io.github.mangi.nexo.ui.pages.providers

import io.github.mangi.nexo.application.model.ProviderConfigDraft
import io.github.mangi.nexo.application.model.isLocalModelServiceUrl
import io.github.mangi.nexo.application.model.providerAccountAuthMode
import io.github.mangi.nexo.application.model.requiresExplicitHttpOptIn
import io.github.mangi.nexo.application.model.withAuthMode
import io.github.mangi.nexo.application.model.withGeminiMode
import io.github.mangi.nexo.data.repository.ProviderLoginState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.GeminiEndpointMode
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.usesEmbeddedMagpie
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.repository.maskGatewayDisplayUrl
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import top.yukonga.miuix.kmp.preference.WindowSpinnerPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ProviderConnectionFields(
    provider: ProviderSetting,
    draft: ProviderConfigDraft,
    onDraftChange: (ProviderConfigDraft) -> Unit,
    loginState: ProviderLoginState,
    enabled: Boolean,
    browserError: String?,
    onOpenBrowser: () -> Unit,
    onManageUsage: () -> Unit,
    onLogin: () -> Unit,
    onDisconnect: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    var apiKeyVisible by remember { mutableStateOf(false) }
    val oauth = ProviderAuthModes.isOAuth(draft.authMode)
    val accountMode = providerAccountAuthMode(provider)
    val vertex = provider is GeminiProviderSetting && GeminiEndpointMode.isVertex(draft.endpointMode)
    val isGateway = provider.usesMagpieGateway || draft.endpointMode == EmbeddedMagpieConnection.GATEWAY_MODE
    val localService = !vertex && !isGateway && isLocalModelServiceUrl(draft.baseUrl)

    Column(modifier = Modifier.padding(16.dp)) {
        TextField(
            value = draft.name,
            onValueChange = { onDraftChange(draft.copy(name = it)) },
            label = stringResource(R.string.ui_name_1be7ae),
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (provider is GeminiProviderSetting) {
        val modes = listOf(GeminiEndpointMode.AI_STUDIO, GeminiEndpointMode.VERTEX_STANDARD, GeminiEndpointMode.VERTEX_EXPRESS)
        WindowSpinnerPreference(
            title = "Gemini 接入方式",
            summary = "切换后需重新填写 API Key；Vertex AI 不使用自定义请求头和请求体。",
            items = listOf("Google AI Studio", "Vertex AI 标准项目", "Vertex AI Express").map { DropdownItem(text = it) },
            selectedIndex = modes.indexOf(draft.endpointMode).coerceAtLeast(0),
            enabled = enabled,
            onSelectedIndexChange = { onDraftChange(draft.withGeminiMode(modes[it])) },
        )
    }
    if (accountMode != null) {
        WindowSpinnerPreference(
            title = "认证方式",
            items = listOf(DropdownItem(text = "API Key"), DropdownItem(text = "账号登录")),
            selectedIndex = if (oauth) 1 else 0,
            enabled = enabled,
            onSelectedIndexChange = { index ->
                onDraftChange(draft.withAuthMode(if (index == 0) ProviderAuthModes.API_KEY else accountMode, provider))
            },
        )
    }
    if (oauth) {
        ProviderAccountControls(
            state = loginState,
            authMode = draft.authMode,
            enabled = enabled,
            browserError = browserError,
            onOpenBrowser = onOpenBrowser,
            onManageUsage = onManageUsage,
            onLogin = onLogin,
            onDisconnect = onDisconnect,
            onCancel = onCancel,
        )
    } else {
        if (!isGateway) {
            Column(modifier = Modifier.padding(16.dp)) {
                if (vertex && draft.endpointMode == GeminiEndpointMode.VERTEX_STANDARD) {
                    TextField(
                        value = draft.vertexProject,
                        onValueChange = { onDraftChange(draft.copy(vertexProject = it)) },
                        label = "项目 ID",
                        supportingText = "Google Cloud 项目 ID",
                        singleLine = true,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    TextField(
                        value = draft.vertexLocation,
                        onValueChange = { onDraftChange(draft.copy(vertexLocation = it)) },
                        label = "地区",
                        supportingText = "默认 global",
                        singleLine = true,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                } else if (!vertex) {
                    TextField(
                        value = maskGatewayDisplayUrl(draft.baseUrl),
                        onValueChange = { updatedUrl ->
                            val autoEnableHttp = !draft.allowInsecureHttp &&
                                !requiresExplicitHttpOptIn(draft.baseUrl) &&
                                requiresExplicitHttpOptIn(updatedUrl)
                            onDraftChange(
                                draft.copy(
                                    baseUrl = updatedUrl,
                                    allowInsecureHttp = draft.allowInsecureHttp || autoEnableHttp,
                                ),
                            )
                        },
                        label = "Base URL",
                        singleLine = true,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }
                TextField(
                    value = draft.apiKey,
                    onValueChange = { onDraftChange(draft.copy(apiKey = it)) },
                    label = "API Key",
                    supportingText = when {
                        vertex -> "Google Cloud API Key"
                        localService -> "本地服务通常可留空"
                        else -> null
                    },
                    singleLine = true,
                    enabled = enabled,
                    visualTransformation = if (apiKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                            Icon(
                                imageVector = if (apiKeyVisible) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                                contentDescription = context.getString(if (apiKeyVisible) R.string.page_hide_bb0e7e else R.string.page_show_71b677),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                val needsHttpOptIn = !vertex && draft.endpointMode != EmbeddedMagpieConnection.MODE &&
                    requiresExplicitHttpOptIn(draft.baseUrl)
                if (!vertex && draft.endpointMode != EmbeddedMagpieConnection.MODE) {
                    SwitchPreference(
                        title = "允许此服务商使用 HTTP",
                        summary = when {
                            needsHttpOptIn && draft.allowInsecureHttp ->
                                "检测到明文 HTTP 地址，已为此服务商开启 HTTP 访问；API Key 和对话内容将以明文传输，可随时关闭。"
                            needsHttpOptIn ->
                                "当前地址为非本机 HTTP，开启后才可拉取模型和发起请求（HTTP 会明文传输 API Key 和对话内容）。"
                            else ->
                                "仅用于此服务商的模型目录和推理请求。HTTP 会以明文传输 API Key 和对话内容。"
                        },
                        checked = draft.allowInsecureHttp,
                        enabled = enabled,
                        onCheckedChange = { onDraftChange(draft.copy(allowInsecureHttp = it)) },
                    )
                }
                if (localService) {
                    Text(
                        text = "手机本机服务使用 127.0.0.1；电脑或局域网服务填写对应 IP。连接失败时先确认服务监听地址与端口。",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                if (provider is AnthropicProviderSetting) {
                    Spacer(modifier = Modifier.height(12.dp))
                    TextField(
                        value = draft.anthropicVersion,
                        onValueChange = { onDraftChange(draft.copy(anthropicVersion = it)) },
                        label = "anthropic-version",
                        singleLine = true,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        if (provider !is AnthropicProviderSetting && provider !is GeminiProviderSetting) {
            if (isGateway) {
                BasicComponent(
                    title = "连接地址：本地账号网关",
                    summary = "连接模式：内置常驻账号网关。由网关守护进程统一托管多平台 OAuth 账号池、Token 自动续签与协议互转；无需手动填写 API 地址或 Key。",
                )
            } else {
                // Preserve existing relay accounts; do not offer it as a software sign-in or silently switch connection type.
                val legacyRelay = draft.endpointMode == EmbeddedMagpieConnection.MODE
                WindowSpinnerPreference(
                    title = stringResource(R.string.ui_endpoint_mode_3c8546),
                    items = buildList {
                        add(DropdownItem(text = "Chat Completions API"))
                        add(DropdownItem(text = "Responses API"))
                        if (provider.usesEmbeddedMagpie) add(DropdownItem(text = stringResource(R.string.provider_magpie_mode)))
                    },
                    selectedIndex = if (legacyRelay) 2 else if (draft.endpointMode == OpenAiEndpointMode.RESPONSES) 1 else 0,
                    enabled = enabled,
                    summary = stringResource(when (draft.endpointMode) {
                        OpenAiEndpointMode.RESPONSES -> R.string.page_using_typed_items_with_semantic_streaming_events_f9c906
                        EmbeddedMagpieConnection.MODE -> R.string.provider_magpie_summary
                        else -> R.string.page_use_standard_chat_completions_ee4b1a
                    }),
                    onSelectedIndexChange = { index ->
                        val endpointMode = when (index) {
                            1 -> OpenAiEndpointMode.RESPONSES
                            2 -> if (provider.usesEmbeddedMagpie) EmbeddedMagpieConnection.MODE else return@WindowSpinnerPreference
                            else -> OpenAiEndpointMode.CHAT_COMPLETIONS
                        }
                        onDraftChange(draft.copy(endpointMode = endpointMode))
                    },
                )
            }
        }
    }
    if ((provider is GeminiProviderSetting && !vertex) || (draft.endpointMode == OpenAiEndpointMode.RESPONSES && provider !is AnthropicProviderSetting)) {
        SwitchPreference(
            title = if (provider is GeminiProviderSetting) "Google Search" else stringResource(R.string.ui_server_side_web_search_ddb8e0),
            summary = if (provider is GeminiProviderSetting) null
                else stringResource(R.string.ui_allows_the_model_to_call_web_searches_provided_by_th_2f752f),
            checked = draft.hostedWebSearchEnabled,
            enabled = enabled,
            onCheckedChange = { onDraftChange(draft.copy(hostedWebSearchEnabled = it)) },
        )
    }
}
