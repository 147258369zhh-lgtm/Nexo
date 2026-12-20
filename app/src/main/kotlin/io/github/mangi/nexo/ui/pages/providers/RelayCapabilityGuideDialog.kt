package io.github.mangi.nexo.ui.pages.providers

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.repository.RelayCapabilityOverrideStore
import io.github.mangi.nexo.data.repository.RelayMultimodalCapability
import io.github.mangi.nexo.data.repository.RelayProviderCapabilities
import io.github.mangi.nexo.ui.components.NexoChoiceChip
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoSettingsSurface
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.nexoTactileBounce
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RelayCapabilitiesGuideSection(
    relayProviders: List<ProviderSetting>,
    relayOverrides: Map<String, RelayProviderCapabilities>,
    onAddRelay: () -> Unit,
    onOpenProvider: (String) -> Unit,
    onConfigureRelay: (ProviderSetting) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var detectingId by remember { mutableStateOf<String?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "自定义中转站 / 聚合网关",
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
            fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        NexoSettingsSurface {
            if (relayProviders.isEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .nexoTactileBounce(pressedScale = 0.978f, label = "relay_add")
                        .clickable(onClick = onAddRelay)
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = NexoIcons.Add,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "新增中转站",
                            fontSize = 14.5.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "添加 OneAPI / NewAPI / OpenRouter 等自定义聚合网关",
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        imageVector = NexoIcons.MirroredKeyboardArrowRight,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.65f),
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                relayProviders.forEachIndexed { index, provider ->
                    if (index > 0) NexoHairlineDivider(startInset = 58.dp, endInset = 14.dp)
                    val entry = relayOverrides[provider.id]
                    val capabilities = entry?.enabledCapabilities.orEmpty()
                    val isDetecting = detectingId == provider.id
                    RelayProviderGuideRow(
                        provider = provider,
                        capabilities = capabilities,
                        detecting = isDetecting,
                        busy = detectingId != null,
                        onOpenProvider = { onOpenProvider(provider.id) },
                        onDetect = {
                            if (detectingId != null) return@RelayProviderGuideRow
                            detectingId = provider.id
                            scope.launch {
                                try {
                                    val result = RelayCapabilityOverrideStore.detectAndSave(
                                        context = context,
                                        provider = provider,
                                        fetchRemote = true,
                                    )
                                    val count = result.capabilities.enabledCapabilities.size
                                    val sourceText = if (result.usedRemoteFetch) "远端目录" else "本地模型列表"
                                    val message = if (count > 0) {
                                        "已从${sourceText}侦测到 $count 项多模态能力"
                                    } else {
                                        "未从${sourceText}识别到多模态模型，可点击「指定」手动开启"
                                    }
                                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    Toast.makeText(context, "侦测失败，请检查网络连接或手动指定", Toast.LENGTH_SHORT).show()
                                } finally {
                                    detectingId = null
                                }
                            }
                        },
                        onConfigure = { onConfigureRelay(provider) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RelayProviderGuideRow(
    provider: ProviderSetting,
    capabilities: Set<RelayMultimodalCapability>,
    detecting: Boolean,
    busy: Boolean,
    onOpenProvider: () -> Unit,
    onDetect: () -> Unit,
    onConfigure: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenProvider)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            UnifiedBrandAvatar(
                logoRes = providerBrandLogoRes(provider),
                size = 34.dp,
                cornerRadius = 9.dp,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = provider.name.ifBlank { "自定义中转站" },
                    fontSize = 14.5.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (capabilities.isEmpty()) {
                    Text(
                        text = "未声明多模态能力",
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                RelayCompactPillButton(
                    text = if (detecting) "侦测中" else "侦测",
                    enabled = !busy,
                    accent = true,
                    onClick = onDetect,
                )
                RelayCompactPillButton(
                    text = "指定",
                    enabled = !busy,
                    accent = false,
                    onClick = onConfigure,
                )
            }
        }
        if (capabilities.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.padding(start = 44.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                RelayMultimodalCapability.entries
                    .filter { it in capabilities }
                    .forEach { capability ->
                        Text(
                            text = capability.label,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = MiuixTheme.colorScheme.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.11f))
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                        )
                    }
            }
        }
    }
}

@Composable
private fun RelayCompactPillButton(
    text: String,
    enabled: Boolean,
    accent: Boolean,
    onClick: () -> Unit,
) {
    val bg = when {
        !enabled -> MiuixTheme.colorScheme.onSurface.copy(alpha = 0.05f)
        accent -> MiuixTheme.colorScheme.primary.copy(alpha = 0.13f)
        else -> MiuixTheme.colorScheme.onSurface.copy(alpha = 0.07f)
    }
    val fg = when {
        !enabled -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.5f)
        accent -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.onSurface
    }
    Text(
        text = text,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        color = fg,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RelayCapabilityConfigDialog(
    provider: ProviderSetting,
    initial: RelayProviderCapabilities?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val selectedState = remember(provider.id, initial) {
        mutableStateOf(initial?.enabledCapabilities.orEmpty())
    }
    val modelInputs = remember(provider.id, initial) {
        mutableStateMapOf<RelayMultimodalCapability, String>().apply {
            initial?.capabilityModels?.forEach { (cap, modelId) -> put(cap, modelId) }
        }
    }
    val activeCaps = RelayMultimodalCapability.entries.filter { it in selectedState.value }

    NexoWindowDialog(
        show = true,
        title = "指定中转站能力",
        onDismissRequest = onDismiss,
    ) {
        LazyColumn(
            modifier = Modifier.heightIn(max = 380.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("header") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = provider.name.ifBlank { "自定义中转站" },
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "勾选该中转站支持的多模态能力，可按需填写默认模型 ID（留空则自动匹配）。",
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            item("chips") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RelayMultimodalCapability.entries.forEach { capability ->
                        val checked = capability in selectedState.value
                        NexoChoiceChip(
                            text = capability.label,
                            selected = checked,
                            onClick = {
                                selectedState.value = if (checked) {
                                    selectedState.value - capability
                                } else {
                                    selectedState.value + capability
                                }
                            },
                        )
                    }
                }
            }
            if (activeCaps.isNotEmpty()) {
                item("models_divider") {
                    NexoHairlineDivider()
                }
                activeCaps.forEach { capability ->
                    item("model_${capability.name}") {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "${capability.label} · 默认模型 ID（可选）",
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            NexoTextField(
                                value = modelInputs[capability].orEmpty(),
                                onValueChange = { modelInputs[capability] = it },
                                label = "例如 ${RelayCapabilityOverrideStore.defaultPlaceholderModel(capability)}",
                                useLabelAsPlaceholder = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        NexoHairlineDivider()
        Spacer(Modifier.height(10.dp))
        NexoEqualButtonRow(
            actions = listOf(
                NexoDialogActionSpec(
                    text = "重置",
                    onClick = {
                        RelayCapabilityOverrideStore.clear(context, provider.id)
                        Toast.makeText(context, "已重置中转站能力配置", Toast.LENGTH_SHORT).show()
                        onDismiss()
                    },
                ),
                NexoDialogActionSpec(text = "取消", onClick = onDismiss),
                NexoDialogActionSpec(
                    text = "保存",
                    primary = true,
                    onClick = {
                        val cleaned = modelInputs
                            .filterKeys { it in selectedState.value }
                            .mapValues { it.value.trim() }
                            .filterValues { it.isNotEmpty() }
                        RelayCapabilityOverrideStore.save(
                            context = context,
                            entry = RelayProviderCapabilities(
                                providerId = provider.id,
                                enabledCapabilities = selectedState.value,
                                capabilityModels = cleaned,
                                autoDetectedAt = initial?.autoDetectedAt,
                            ),
                        )
                        Toast.makeText(context, "已保存中转站能力配置", Toast.LENGTH_SHORT).show()
                        onDismiss()
                    },
                ),
            ),
        )
    }
}
