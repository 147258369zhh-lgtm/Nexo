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
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.model.ImageModelBinding
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ImageModelPreferences(generation: List<ModelSettingsOption>, editing: List<ModelSettingsOption>) {
    val settings by remember { CloudToolsSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    ProviderSection(title = "图片模型") {
        for (edit in listOf(false, true)) {
            val entries = if (edit) editing else generation
            val selected = if (edit) settings?.defaultImageEditing else settings?.defaultImageGeneration
            val disabledByPolicy = settings?.routes?.get(if (edit) "image_edit" else "image_generate")?.enabled == false
            val bindings = entries.map { ImageModelBinding(it.providerId, it.modelId) }
            val missing = selected != null && selected !in bindings
            val emptyLabel = if (entries.isEmpty() && !missing) "未配置" else "未指定默认"
            val labels = listOf(emptyLabel) + entries.map { "${it.modelName} · ${it.providerName}" } +
                if (missing) listOf("已选模型不可用") else emptyList()
            key(bindings, labels) {
                NexoSettingsDropdownPreference(
                    items = labels, selectedIndex = if (missing) labels.lastIndex else bindings.indexOf(selected) + 1,
                    title = if (edit) "默认改图" else "默认生图",
                    summary = if (disabledByPolicy) "已关闭" else null,
                    modifier = Modifier.fillMaxWidth(), enabled = settings != null && !saving && (entries.isNotEmpty() || missing),
                    maxHeight = 320.dp,
                    onSelectedIndexChange = { index ->
                        if (index in 0..bindings.size && !saving) {
                            saving = true
                            scope.launch {
                                try { CloudToolsSettingsRepository.setDefaultImageModel(edit, bindings.getOrNull(index - 1)) }
                                catch (error: CancellationException) { throw error }
                                catch (_: Exception) { NexoNotice.show(context, "未能保存图片模型，请重试", NexoNotice.SHORT) }
                                finally { saving = false }
                            }
                        }
                    },
                )
            }
        }
    }
}
