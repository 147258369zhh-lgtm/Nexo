package io.github.mangi.nexo.ui.pages.providers

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.School
import androidx.compose.material.icons.rounded.SupportAgent
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.application.model.ModelCatalogSnapshot
import io.github.mangi.nexo.data.model.EntryTextModelRole
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.ModelBrandMark
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class FallbackProviderChoice(
    val provider: ProviderSetting,
    val models: List<Model>,
)

internal data class FallbackModelSelection(
    val provider: ProviderSetting,
    val model: Model,
)

internal enum class ModelRolePickerTarget(
    val keyPrefix: String,
    val entryRole: EntryTextModelRole? = null,
    val requiresVision: Boolean = false,
) {
    AUXILIARY("auxiliary"),
    VISION_FALLBACK("visionFallback", requiresVision = true),
    COMPACTION("compaction"),
    MEMORY("memory"),
    LEARNING("learning"),
    TRANSCRIPT("transcript"),
    NOTEBOOK(EntryTextModelRole.NOTEBOOK.keyPrefix, EntryTextModelRole.NOTEBOOK),
    APP_MANAGER(EntryTextModelRole.APP_MANAGER.keyPrefix, EntryTextModelRole.APP_MANAGER),
    FLOATING_ASSISTANT(EntryTextModelRole.FLOATING_ASSISTANT.keyPrefix, EntryTextModelRole.FLOATING_ASSISTANT),
}

/**
 * ColorOS-styled 2-column routing cards:
 * - Card 1 `核心路由`: 主力对话 / 后台轻量 / 视觉补位 / 本地语音 / 故障备用链
 * - Card 2 `专项与入口`: compact override rows showing concise `跟随主力` / `继承轻量` when inherited.
 */
@Composable
internal fun ModelRoleRoutingSection(
    snapshot: ModelCatalogSnapshot,
    textRoleProviders: List<FallbackProviderChoice>,
    onOpenFallbackChain: () -> Unit,
    onPickRole: (ModelRolePickerTarget) -> Unit,
    onPickLocalVoice: () -> Unit,
    onFloatingEffortChange: (ReasoningEffort?) -> Unit,
) {
    val roleSettings = snapshot.roleSettings
    val primary = snapshot.primaryChat?.let { FallbackModelSelection(it.provider, it.model) }
    val eligibleFallbackCount = snapshot.fallbackChain.count { it.eligible }

    fun chooseRole(modelId: String?, providerId: String?): FallbackModelSelection? =
        textRoleProviders.firstNotNullOfOrNull { choice ->
            if (providerId != null && choice.provider.id != providerId) return@firstNotNullOfOrNull null
            choice.models.firstOrNull { it.id == modelId }
                ?.let { FallbackModelSelection(choice.provider, it) }
        }

    val selectedAuxiliary = chooseRole(roleSettings.auxiliaryModelId, roleSettings.auxiliaryProviderId)
    val selectedCompaction = chooseRole(roleSettings.compactionModelId, roleSettings.compactionProviderId)
    val selectedMemory = chooseRole(roleSettings.memoryModelId, roleSettings.memoryProviderId)
    val selectedLearning = chooseRole(roleSettings.learningModelId, roleSettings.learningProviderId)
    val selectedTranscript = chooseRole(roleSettings.transcriptModelId, roleSettings.transcriptProviderId)
    val inheritDefaultLabel = if (selectedAuxiliary != null) "继承轻量" else "跟随主力"

    fun overrideValue(explicitId: String?, selected: FallbackModelSelection?): Pair<String, Boolean> = when {
        selected != null -> selected.model.displayName to false
        explicitId != null -> "已回退" to true
        else -> inheritDefaultLabel to true
    }

    ProviderSection(title = "核心路由") {
        CoreRoleRow(
            title = "主力对话",
            value = primary?.model?.displayName ?: "未选择",
            providerTag = primary?.provider?.name,
            mutedValue = primary == null,
            modelId = primary?.model?.id,
            sourceType = primary?.provider?.sourceType,
            fallbackIcon = Icons.Rounded.AutoAwesome,
            onClick = onOpenFallbackChain,
        )
        NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
        CoreRoleRow(
            title = "后台轻量",
            value = selectedAuxiliary?.model?.displayName ?: "跟随主力",
            providerTag = selectedAuxiliary?.provider?.name?.takeIf { it != primary?.provider?.name },
            mutedValue = selectedAuxiliary == null,
            modelId = selectedAuxiliary?.model?.id,
            sourceType = selectedAuxiliary?.provider?.sourceType,
            fallbackIcon = Icons.Rounded.Bolt,
            onClick = { onPickRole(ModelRolePickerTarget.AUXILIARY) },
        )
        NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
        val visionTarget = snapshot.visionFallback
        val explicitVision = visionTarget?.takeIf {
            roleSettings.visionFallbackModelId != null && it.source == "vision_explicit"
        }
        CoreRoleRow(
            title = "视觉补位",
            value = when {
                explicitVision != null -> explicitVision.model.displayName
                visionTarget != null -> "自动补位"
                else -> "未配置"
            },
            providerTag = explicitVision?.provider?.name?.takeIf { it != primary?.provider?.name },
            mutedValue = explicitVision == null,
            modelId = explicitVision?.model?.id,
            sourceType = explicitVision?.provider?.sourceType,
            fallbackIcon = Icons.Rounded.Visibility,
            onClick = { onPickRole(ModelRolePickerTarget.VISION_FALLBACK) },
        )
        NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
        val voiceLabel = snapshot.localVoice.summaryLabel.trim()
        CoreRoleRow(
            title = "本地语音",
            value = voiceLabel.ifBlank { "默认语音" },
            providerTag = null,
            mutedValue = voiceLabel.isBlank(),
            modelId = null,
            sourceType = null,
            fallbackIcon = Icons.Rounded.RecordVoiceOver,
            onClick = onPickLocalVoice,
        )
        NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
        CoreRoleRow(
            title = "模型备用池",
            value = if (eligibleFallbackCount > 0) "$eligibleFallbackCount 个可用" else "去配置",
            providerTag = null,
            mutedValue = eligibleFallbackCount == 0,
            modelId = null,
            sourceType = null,
            fallbackIcon = Icons.Rounded.SwapHoriz,
            onClick = onOpenFallbackChain,
        )
    }

    ProviderSection(title = "专项与入口") {
        val compaction = overrideValue(roleSettings.compactionModelId, selectedCompaction)
        CompactOverrideRow(
            title = "上下文压缩",
            value = compaction.first,
            muted = compaction.second,
            icon = Icons.Rounded.Compress,
            tone = NexoIconTone.TOOL,
            onClick = { onPickRole(ModelRolePickerTarget.COMPACTION) },
        )
        NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
        val memory = overrideValue(roleSettings.memoryModelId, selectedMemory)
        CompactOverrideRow(
            title = "记忆提取",
            value = memory.first,
            muted = memory.second,
            icon = Icons.Rounded.Memory,
            tone = NexoIconTone.MEMORY,
            onClick = { onPickRole(ModelRolePickerTarget.MEMORY) },
        )
        NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
        val learning = overrideValue(roleSettings.learningModelId, selectedLearning)
        CompactOverrideRow(
            title = "自学习",
            value = learning.first,
            muted = learning.second,
            icon = Icons.Rounded.School,
            tone = NexoIconTone.AUTOMATION,
            onClick = { onPickRole(ModelRolePickerTarget.LEARNING) },
        )
        NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
        val transcript = overrideValue(roleSettings.transcriptModelId, selectedTranscript)
        CompactOverrideRow(
            title = "语音整理",
            value = transcript.first,
            muted = transcript.second,
            icon = Icons.Rounded.GraphicEq,
            tone = NexoIconTone.MODEL,
            onClick = { onPickRole(ModelRolePickerTarget.TRANSCRIPT) },
        )
        listOf(
            Triple("记事本", ModelRolePickerTarget.NOTEBOOK, Icons.Rounded.EditNote to NexoIconTone.MEMORY),
            Triple("软件管家", ModelRolePickerTarget.APP_MANAGER, Icons.Rounded.Apps to NexoIconTone.SYSTEM),
            Triple("悬浮助手", ModelRolePickerTarget.FLOATING_ASSISTANT, Icons.Rounded.SupportAgent to NexoIconTone.AUTOMATION),
        ).forEach { (title, target, visual) ->
            NexoHairlineDivider(startInset = 58.dp, endInset = 16.dp)
            val role = requireNotNull(target.entryRole)
            val binding = roleSettings.entryBinding(role)
            val selected = binding?.let {
                chooseRole(it.modelId, it.providerId)?.takeIf { sel -> role.accepts(sel.model) }
            }
            CompactOverrideRow(
                title = title,
                value = when {
                    selected != null -> selected.model.displayName
                    binding != null -> "已回退"
                    else -> "跟随主力"
                },
                muted = selected == null,
                icon = visual.first,
                tone = visual.second,
                onClick = { onPickRole(target) },
            )
        }
        val floatingEfforts = listOf(
            null,
            ReasoningEffort.OFF,
            ReasoningEffort.DEFAULT,
            ReasoningEffort.LOW,
            ReasoningEffort.MEDIUM,
            ReasoningEffort.HIGH,
        )
        NexoSettingsDropdownPreference(
            title = "悬浮助手思考等级",
            startAction = {
                NexoIconTile(
                    icon = Icons.Rounded.Psychology,
                    tone = NexoIconTone.MODEL,
                    size = 30.dp,
                    glyphSize = 16.dp,
                )
            },
            items = floatingEfforts.map { it?.displayName ?: "跟随模型" },
            selectedIndex = floatingEfforts
                .indexOf(ReasoningEffort.fromWireValue(roleSettings.floatingAssistantEffort))
                .coerceAtLeast(0),
            onSelectedIndexChange = { index -> onFloatingEffortChange(floatingEfforts[index]) },
        )
    }
}

@Composable
private fun CoreRoleRow(
    title: String,
    value: String,
    providerTag: String?,
    mutedValue: Boolean,
    modelId: String?,
    sourceType: String?,
    fallbackIcon: ImageVector,
    onClick: () -> Unit,
) {
    val themeTokens = LocalNexoThemeTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .squircleSurface(themeTokens.surface.nestedWell, 9.dp)
                .border(
                    width = themeTokens.border.hairlineWidth,
                    color = themeTokens.border.hairlineColor,
                    shape = RoundedCornerShape(9.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (modelId != null || sourceType != null) {
                ModelBrandMark(
                    modelId = modelId,
                    sourceType = sourceType,
                    size = 19.dp,
                )
            } else {
                Icon(
                    imageVector = fallbackIcon,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MiuixTheme.colorScheme.primary,
                )
            }
        }
        Text(
            text = title,
            style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, lineHeight = 20.sp),
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = value,
                style = MiuixTheme.textStyles.body2.copy(fontSize = 14.sp, lineHeight = 19.sp),
                fontWeight = if (mutedValue) FontWeight.Normal else FontWeight.Medium,
                color = if (mutedValue) MiuixTheme.colorScheme.onSurfaceVariantSummary
                else MiuixTheme.colorScheme.onSurface,
                textAlign = TextAlign.End,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val cleanProvider = providerTag?.takeIf { it.isNotBlank() && it != value }
            if (cleanProvider != null) {
                Text(
                    text = cleanProvider,
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, lineHeight = 14.sp),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(17.dp),
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
        )
    }
}

@Composable
private fun CompactOverrideRow(
    title: String,
    value: String,
    muted: Boolean,
    icon: ImageVector,
    tone: NexoIconTone,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NexoIconTile(
            icon = icon,
            tone = tone,
            size = 30.dp,
            glyphSize = 16.dp,
        )
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, lineHeight = 20.sp),
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = value,
            modifier = Modifier.widthIn(max = 180.dp),
            style = MiuixTheme.textStyles.body2.copy(fontSize = 13.5.sp, lineHeight = 18.sp),
            fontWeight = if (muted) FontWeight.Normal else FontWeight.Medium,
            color = if (muted) MiuixTheme.colorScheme.onSurfaceVariantSummary
            else MiuixTheme.colorScheme.primary,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            modifier = Modifier.size(17.dp),
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
        )
    }
}
