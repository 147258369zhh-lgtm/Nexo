package io.github.mangi.nexo.ui.pages.providers

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.gateway.NexoGatewayHost
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun NexoGatewaySettingsCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val state by NexoGatewayHost.state.collectAsStateWithLifecycle()
    var token by remember { mutableStateOf<String?>(null) }
    var tokenError by remember { mutableStateOf(false) }
    var tokenVisible by remember { mutableStateOf(false) }
    var allowLan by remember { mutableStateOf(NexoGatewayHost.lanEnabled(context)) }
    var savingLan by remember { mutableStateOf(false) }

    LaunchedEffect(context) {
        try {
            token = withContext(Dispatchers.IO) { NexoGatewayHost.token(context) }
            tokenError = false
        } catch (_: Exception) {
            tokenError = true
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        NexoSettingsSmallTitle(stringResource(R.string.model_gateway_section_title))
        NexoSettingsCard(insideMargin = PaddingValues(0.dp)) {
            Text(
                text = stringResource(R.string.model_gateway_intro),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            NexoSettingsSwitchPreference(
                checked = state.address != null || state.starting,
                onCheckedChange = { NexoGatewayHost.setEnabled(context, it) },
                title = stringResource(R.string.model_gateway_enabled_title),
                summary = when {
                    state.starting -> stringResource(R.string.model_gateway_starting)
                    state.address != null -> stringResource(R.string.model_gateway_enabled_summary)
                    state.error != null -> state.error
                    else -> stringResource(R.string.model_gateway_disabled_summary)
                },
                enabled = !state.starting,
            )
            NexoSettingsSwitchPreference(
                checked = allowLan,
                onCheckedChange = { enabled ->
                    if (savingLan) return@NexoSettingsSwitchPreference
                    savingLan = true
                    scope.launch {
                        val saved = withContext(Dispatchers.IO) { NexoGatewayHost.setLanEnabled(context, enabled) }
                        if (saved) allowLan = enabled
                        else NexoNotice.show(context, context.getString(R.string.model_gateway_lan_save_failed), NexoNotice.SHORT)
                        savingLan = false
                    }
                },
                title = stringResource(R.string.model_gateway_lan_title),
                summary = if (state.address != null || state.starting) {
                    stringResource(R.string.model_gateway_lan_apply_after_stop)
                } else {
                    stringResource(if (allowLan) R.string.model_gateway_lan_enabled_summary else R.string.model_gateway_lan_disabled_summary)
                },
                enabled = !savingLan && state.address == null && !state.starting,
            )

            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.model_gateway_endpoint_label),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                val endpoints = buildList {
                    add(state.address ?: "http://127.0.0.1:${NexoGatewayHost.PORT}/v1")
                    addAll(state.lanAddresses)
                }.distinct()
                endpoints.forEach { endpoint ->
                    Text(
                        text = endpoint,
                        fontFamily = FontFamily.Monospace,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 3,
                    )
                }
                if (allowLan && state.address != null && state.lanAddresses.isEmpty()) {
                    Text(
                        text = stringResource(R.string.model_gateway_lan_no_address),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                Text(
                    text = stringResource(R.string.model_gateway_client_hint),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NexoCompactAction(
                        text = stringResource(R.string.model_gateway_copy_endpoint),
                        onClick = {
                            val endpoint = state.lanAddresses.firstOrNull()
                                ?: state.address
                                ?: "http://127.0.0.1:${NexoGatewayHost.PORT}/v1"
                            context.copyGatewayValue("Nexo model gateway URL", endpoint)
                            NexoNotice.show(context, context.getString(R.string.model_gateway_endpoint_copied), NexoNotice.SHORT)
                        },
                    )
                }

                Text(
                    text = stringResource(R.string.model_gateway_key_label),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Text(
                    text = when {
                        tokenError -> stringResource(R.string.model_gateway_key_unavailable)
                        token == null -> stringResource(R.string.model_gateway_key_loading)
                        tokenVisible -> token.orEmpty()
                        else -> "•".repeat(32)
                    },
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NexoCompactAction(
                        text = stringResource(if (tokenVisible) R.string.model_gateway_hide_key else R.string.model_gateway_show_key),
                        enabled = token != null,
                        onClick = { tokenVisible = !tokenVisible },
                    )
                    NexoCompactAction(
                        text = stringResource(R.string.model_gateway_copy_key),
                        enabled = token != null,
                        onClick = {
                            context.copyGatewayValue("Nexo model gateway key", token.orEmpty())
                            NexoNotice.show(context, context.getString(R.string.model_gateway_key_copied), NexoNotice.SHORT)
                        },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NexoCompactAction(
                        text = stringResource(R.string.model_gateway_rotate_key),
                        enabled = token != null || tokenError,
                        onClick = {
                            scope.launch {
                                try {
                                    token = withContext(Dispatchers.IO) { NexoGatewayHost.token(context, rotate = true) }
                                    tokenVisible = true
                                    tokenError = false
                                } catch (_: Exception) {
                                    tokenError = true
                                }
                            }
                        },
                    )
                }
                Text(
                    text = stringResource(R.string.model_gateway_security_note),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

private fun Context.copyGatewayValue(label: String, value: String) {
    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, value))
}
