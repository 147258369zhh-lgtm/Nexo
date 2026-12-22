package io.github.mangi.nexo.ui.screens.tools

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableIntStateOf
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import androidx.compose.runtime.key
import io.github.mangi.nexo.application.capability.ConfiguredCapabilities
import io.github.mangi.nexo.ui.rememberProviderConfiguration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.WebHttpMethod
import io.github.mangi.nexo.data.model.WebToolBackend
import io.github.mangi.nexo.ui.components.ListEmptyState
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.StatusWarning
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import top.yukonga.miuix.kmp.basic.Icon
import io.github.zhh_lgtm.nexo.ui.foundation.NexoPageLoadingIndicator
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

// These are settings-page choices, not CloudCapabilities runtime operations.
internal enum class WebToolsCapability(val operation: String, @StringRes val title: Int) {
    SEARCH("web_search", R.string.web_tools_search_service),
    FETCH("web_fetch", R.string.web_tools_fetch_service),
}

@Composable
internal fun WebToolsSettingsScreen(onBack: () -> Unit, onOpenConnections: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { WebToolsSettingsStore(context, scope) }
    val settings = store.settings
    val usesRemote = settings.searchBackend != WebToolBackend.BUILTIN ||
        settings.fetchBackend != WebToolBackend.BUILTIN

    var category by rememberSaveable { mutableIntStateOf(0) }
    val serviceList = rememberLazyListState()
    val searchList = rememberLazyListState()
    val fetchList = rememberLazyListState()
    MiuixScaffoldPage(
        listState = listOf(serviceList, searchList, fetchList)[category],
        aboveContent = { NexoSettingsTabs(listOf(
            stringResource(R.string.web_tools_group_service),
            stringResource(R.string.web_tools_group_custom_search),
            stringResource(R.string.web_tools_group_custom_fetch),
        ), category, { category = it }) },
        title = stringResource(R.string.web_tools_settings_title),
        onBack = onBack,
        modifier = Modifier.imePadding(),
    ) {
        if (!store.loaded) {
            item(key = "loading") { WebToolsLoadingState(store.message) }
            return@MiuixScaffoldPage
        }
        if (category == 0) item(key = "service") {
            Column {
                SmallTitle(stringResource(R.string.web_tools_group_service))
                Card(
                    modifier = Modifier
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 12.dp),
                ) {
                    WebToolsServicePreference(store, WebToolsCapability.SEARCH)
                    WebToolsServicePreference(store, WebToolsCapability.FETCH)
                }
                WebToolsNote(
                    stringResource(
                        if (usesRemote) R.string.web_tools_overview_remote_note
                        else R.string.web_tools_overview_builtin_note,
                    ),
                )
            }
        }
        if (category == 0 && (settings.searchBackend == WebToolBackend.DEEPSEEK || settings.fetchBackend == WebToolBackend.DEEPSEEK ||
            store.credentials.deepSeekApiKey.isNotBlank())) item(key = "deepseek_endpoint") {
            WebToolsDeepSeekEndpoint(store)
        }
        if (category == 1) item(key = "custom_search") { CustomSearchSection(store) }
        if (category == 2) item(key = "custom_fetch") { CustomFetchSection(store) }
        item(key = "credential_center") { WebConnectionsLink(onOpenConnections) }
        item(key = "save") {
            WebToolsSaveBlock(store)
        }
    }
}

@Composable
internal fun WebToolsDeepSeekEndpoint(store: WebToolsSettingsStore) {
    Card(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
        WebToolsFieldColumn {
            WebToolsField("DeepSeek Base URL", store.settings.deepSeek.baseUrl,
                onChange = { store.edit(store.settings.copy(deepSeek = store.settings.deepSeek.copy(baseUrl = it.trim()))) })
        }
    }
}

@Composable
private fun WebConnectionsLink(onClick: () -> Unit) {
    Card(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
        io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference(title = "服务账户与凭据",
            summary = null, onClick = onClick)
    }
}

@Composable
internal fun WebToolsServicePreference(store: WebToolsSettingsStore, capability: WebToolsCapability) {
    val settings = store.settings
    val search = capability == WebToolsCapability.SEARCH
    val current = if (search) settings.searchBackend else settings.fetchBackend
    val accounts by rememberProviderConfiguration(emptyList<Pair<String, String>>(), settings.deepSeek) { providers ->
        ConfiguredCapabilities.webAccounts(settings, providers).map { it.id to it.name }
    }
    val builtin = if (search) WebToolBackend.BUILTIN.searchLabel() else WebToolBackend.BUILTIN.fetchLabel()
    val deepSeek = if (search) WebToolBackend.DEEPSEEK.searchLabel() else WebToolBackend.DEEPSEEK.fetchLabel()
    val custom = if (search) WebToolBackend.CUSTOM.searchLabel() else WebToolBackend.CUSTOM.fetchLabel()
    val customConfigured = remember(settings, store.credentials, search) {
        ConfiguredCapabilities.customWebReady(settings, store.credentials, search)
    }
    data class Option(val backend: WebToolBackend, val id: String?, val label: String, val selectable: Boolean = true)
    val options = buildList {
        add(Option(WebToolBackend.BUILTIN, null, builtin))
        accounts.forEach { (id, name) -> add(Option(WebToolBackend.DEEPSEEK, id, name)) }
        if (store.credentials.deepSeekApiKey.isNotBlank()) add(Option(WebToolBackend.DEEPSEEK, null, "$deepSeek · 独立连接"))
        if (customConfigured || current == WebToolBackend.CUSTOM) add(Option(WebToolBackend.CUSTOM, null, if (customConfigured) custom else "$custom · 待配置", customConfigured))
        if (current == WebToolBackend.DEEPSEEK && none { it.backend == current && it.id == settings.deepSeekAccountId }) {
            // An existing implicit connection may still resolve a unique account. Show it without rewriting it.
            add(Option(current, settings.deepSeekAccountId, if (settings.deepSeekAccountId == null && accounts.size == 1)
                accounts.single().second else "$deepSeek · 待配置", selectable = false))
        }
    }
    val selected = options.indexOfFirst { it.backend == current && (current != WebToolBackend.DEEPSEEK || it.id == settings.deepSeekAccountId) }
    key(options) {
        OverlayDropdownPreference(title = stringResource(capability.title), items = options.map { it.label },
            selectedIndex = selected.coerceAtLeast(0), enabled = store.editable && options.size > 1,
            maxHeight = 320.dp,
            summary = if (current == WebToolBackend.DEEPSEEK && (if (search) settings.fetchBackend else settings.searchBackend) == WebToolBackend.DEEPSEEK)
                "搜索和读取共用此 DeepSeek 账户" else null,
            onSelectedIndexChange = { index -> options.getOrNull(index)?.takeIf { it.selectable }?.let { option ->
                val latest = store.settings
                val next = if (search) latest.copy(searchBackend = option.backend) else latest.copy(fetchBackend = option.backend)
                store.edit(if (option.backend == WebToolBackend.DEEPSEEK) next.copy(deepSeekAccountId = option.id) else next)
            } },
        )
    }
}

@Composable
internal fun CustomSearchSection(store: WebToolsSettingsStore) {
    val settings = store.settings
    val config = settings.customSearch
    var advanced by rememberSaveable { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(if (advanced) 180f else 0f)

    Column {
        SmallTitle(stringResource(R.string.web_tools_group_custom_search))
        Card(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp),
        ) {
            OverlayDropdownPreference(
                title = stringResource(R.string.web_tools_http_method),
                items = WebHttpMethod.entries.map { it.name },
                selectedIndex = config.method.ordinal,
                onSelectedIndexChange = { index ->
                    WebHttpMethod.entries.getOrNull(index)?.let {
                        store.edit(settings.copy(customSearch = config.copy(method = it)))
                    }
                },
            )
            WebToolsFieldColumn {
                WebToolsField(
                    label = stringResource(R.string.web_tools_endpoint_url),
                    value = config.url,
                    onChange = { store.edit(settings.copy(customSearch = config.copy(url = it.trim()))) },
                )
            }
            BasicComponent(
                title = stringResource(R.string.web_tools_mapping_and_template),
                endActions = {
                    Icon(
                        imageVector = NexoIcons.ExpandMore,
                        contentDescription = stringResource(
                            if (advanced) R.string.speech_collapse else R.string.speech_expand,
                        ),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                        modifier = Modifier.rotate(chevronRotation),
                    )
                },
                onClick = { advanced = !advanced },
            )
            AnimatedVisibility(visible = advanced) {
                WebToolsFieldColumn {
                    if (config.method == WebHttpMethod.POST) {
                        WebToolsField(
                            label = stringResource(R.string.web_tools_body_template),
                            value = config.bodyTemplate,
                            singleLine = false,
                            onChange = {
                                store.edit(settings.copy(customSearch = config.copy(bodyTemplate = it)))
                            },
                        )
                    }
                    WebToolsField(
                        label = stringResource(R.string.web_tools_results_path),
                        value = config.resultsPath,
                        onChange = {
                            store.edit(settings.copy(customSearch = config.copy(resultsPath = it.trim())))
                        },
                    )
                    WebToolsField(
                        label = stringResource(R.string.web_tools_title_field),
                        value = config.titleField,
                        onChange = {
                            store.edit(settings.copy(customSearch = config.copy(titleField = it.trim())))
                        },
                    )
                    WebToolsField(
                        label = stringResource(R.string.web_tools_url_field),
                        value = config.urlField,
                        onChange = {
                            store.edit(settings.copy(customSearch = config.copy(urlField = it.trim())))
                        },
                    )
                    WebToolsField(
                        label = stringResource(R.string.web_tools_snippet_field),
                        value = config.snippetField,
                        onChange = {
                            store.edit(settings.copy(customSearch = config.copy(snippetField = it.trim())))
                        },
                    )
                    WebToolsField(
                        label = stringResource(R.string.web_tools_custom_headers),
                        value = config.headersText,
                        singleLine = false,
                        onChange = {
                            store.edit(settings.copy(customSearch = config.copy(headersText = it)))
                        },
                    )
                }
            }
        }
        WebToolsNote(stringResource(R.string.web_tools_custom_search_note))
    }
}

@Composable
internal fun CustomFetchSection(store: WebToolsSettingsStore) {
    val settings = store.settings
    val config = settings.customFetch
    var advanced by rememberSaveable { mutableStateOf(false) }
    val chevronRotation by animateFloatAsState(if (advanced) 180f else 0f)

    Column {
        SmallTitle(stringResource(R.string.web_tools_group_custom_fetch))
        Card(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp),
        ) {
            OverlayDropdownPreference(
                title = stringResource(R.string.web_tools_http_method),
                items = WebHttpMethod.entries.map { it.name },
                selectedIndex = config.method.ordinal,
                onSelectedIndexChange = { index ->
                    WebHttpMethod.entries.getOrNull(index)?.let {
                        store.edit(settings.copy(customFetch = config.copy(method = it)))
                    }
                },
            )
            val matchingOrigin = io.github.mangi.nexo.data.provider.webSearchReadSharedOrigin(settings)
            val reuse = settings.customFetchSearchAccountOrigin != null
            io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference(title = "与自定义搜索共用 API Key",
                summary = "仅支持同一 HTTPS 地址来源及 Bearer 认证；连接变更后须重新绑定",
                checked = reuse, enabled = store.editable && (reuse || matchingOrigin != null),
                onCheckedChange = { value -> store.edit(settings.copy(customFetchSearchAccountOrigin =
                    if (value) matchingOrigin else null)) })
            WebToolsFieldColumn {
                WebToolsField(
                    label = stringResource(R.string.web_tools_endpoint_url),
                    value = config.url,
                    onChange = { store.edit(settings.copy(customFetch = config.copy(url = it.trim()))) },
                )
            }
            BasicComponent(
                title = stringResource(R.string.web_tools_mapping_and_template),
                endActions = {
                    Icon(
                        imageVector = NexoIcons.ExpandMore,
                        contentDescription = stringResource(
                            if (advanced) R.string.speech_collapse else R.string.speech_expand,
                        ),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                        modifier = Modifier.rotate(chevronRotation),
                    )
                },
                onClick = { advanced = !advanced },
            )
            AnimatedVisibility(visible = advanced) {
                WebToolsFieldColumn {
                    if (config.method == WebHttpMethod.POST) {
                        WebToolsField(
                            label = stringResource(R.string.web_tools_body_template),
                            value = config.bodyTemplate,
                            singleLine = false,
                            onChange = {
                                store.edit(settings.copy(customFetch = config.copy(bodyTemplate = it)))
                            },
                        )
                    }
                    WebToolsField(
                        label = stringResource(R.string.web_tools_content_field),
                        value = config.contentField,
                        onChange = {
                            store.edit(settings.copy(customFetch = config.copy(contentField = it.trim())))
                        },
                    )
                    WebToolsField(
                        label = stringResource(R.string.web_tools_title_field),
                        value = config.titleField,
                        onChange = {
                            store.edit(settings.copy(customFetch = config.copy(titleField = it.trim())))
                        },
                    )
                    WebToolsField(
                        label = stringResource(R.string.web_tools_custom_headers),
                        value = config.headersText,
                        singleLine = false,
                        onChange = {
                            store.edit(settings.copy(customFetch = config.copy(headersText = it)))
                        },
                    )
                }
            }
        }
        WebToolsNote(stringResource(R.string.web_tools_custom_fetch_note))
    }
}

@Composable
private fun WebToolBackend.searchLabel(): String = when (this) {
    WebToolBackend.BUILTIN -> "DuckDuckGo"
    WebToolBackend.DEEPSEEK -> stringResource(R.string.web_tools_backend_deepseek)
    WebToolBackend.CUSTOM -> stringResource(R.string.web_tools_backend_custom)
}

@Composable
private fun WebToolBackend.fetchLabel(): String = stringResource(
    when (this) {
        WebToolBackend.BUILTIN -> R.string.web_tools_backend_builtin
        WebToolBackend.DEEPSEEK -> R.string.web_tools_backend_deepseek
        WebToolBackend.CUSTOM -> R.string.web_tools_backend_custom
    },
)

@Composable
private fun WebToolsNote(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote2,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = modifier.padding(horizontal = 28.dp).padding(bottom = 12.dp),
    )
}

@Composable
internal fun WebToolsLoadingState(failure: String?) {
    if (failure != null) {
        ListEmptyState(title = failure, icon = NexoIcons.ErrorOutline)
    } else {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 48.dp),
            contentAlignment = Alignment.Center,
        ) {
            NexoPageLoadingIndicator(size = 24.dp)
        }
    }
}

@Composable
private fun WebToolsFieldColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
private fun WebToolsField(
    label: String,
    value: String,
    singleLine: Boolean = true,
    onChange: (String) -> Unit,
) {
    TextField(
        value = value,
        onValueChange = onChange,
        label = label,
        singleLine = singleLine,
        maxLines = if (singleLine) 1 else Int.MAX_VALUE,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun WebToolsSaveBlock(store: WebToolsSettingsStore, showPendingState: Boolean = false) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (showPendingState) {
            Text(
                text = stringResource(if (store.hasUnsavedChanges) R.string.cloud_tools_pending else R.string.cloud_tools_no_pending),
                style = MiuixTheme.textStyles.footnote2,
                color = if (store.hasUnsavedChanges) StatusWarning else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        TextButton(
            text = stringResource(if (store.saving) R.string.speech_saving else R.string.speech_save),
            enabled = store.editable && store.hasUnsavedChanges,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.textButtonColorsPrimary(),
            onClick = store::save,
        )
        store.message?.let { message ->
            Text(
                text = message,
                style = MiuixTheme.textStyles.footnote2,
                color = if (store.messageIsError) StatusError else StatusSuccess,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
