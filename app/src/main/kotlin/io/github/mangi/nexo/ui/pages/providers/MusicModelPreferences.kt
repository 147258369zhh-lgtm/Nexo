package io.github.mangi.nexo.ui.pages.providers

import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.mangi.nexo.application.capability.ModelSettingsOption
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.cloud.OnlineMusicGeneration
import io.github.mangi.nexo.data.model.ImageModelBinding
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun MusicModelPreferences(entries: List<ModelSettingsOption>) {
    val settings by remember { CloudToolsSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var saving by remember { mutableStateOf(false) }
    val bindings = entries.map { ImageModelBinding(it.providerId, it.modelId) }
    val selected = settings?.defaultMusicGeneration
    val missing = selected != null && selected !in bindings
    val disabledByPolicy = entries.isNotEmpty() && settings != null &&
        (settings?.enabled != true || settings?.routes?.get(OnlineMusicGeneration.OPERATION)?.enabled == false)
    val emptyLabel = if (entries.isEmpty() && !missing) "未配置" else stringResource(R.string.provider_music_unset)
    val labels = listOf(emptyLabel) +
        entries.map { "${it.modelName} · ${it.providerName}" } +
        if (missing) listOf(stringResource(R.string.provider_music_missing)) else emptyList()
    ProviderSection(title = stringResource(R.string.provider_music_models)) {
        key(bindings, labels) {
            NexoSettingsDropdownPreference(
                items = labels,
                selectedIndex = if (missing) labels.lastIndex else bindings.indexOf(selected) + 1,
                title = stringResource(R.string.provider_music_default),
                summary = if (disabledByPolicy) "已关闭" else null,
                enabled = settings != null && !saving && (entries.isNotEmpty() || missing),
                modifier = Modifier.fillMaxWidth(),
                maxHeight = 320.dp,
                onSelectedIndexChange = { index ->
                    if (index in 0..bindings.size && !saving) {
                        saving = true
                        scope.launch {
                            try { CloudToolsSettingsRepository.setDefaultMusicModel(bindings.getOrNull(index - 1)) }
                            catch (error: CancellationException) { throw error }
                            catch (_: Exception) { NexoNotice.show(context, R.string.provider_music_save_failed, NexoNotice.SHORT) }
                            finally { saving = false }
                        }
                    }
                },
            )
        }
    }
}
