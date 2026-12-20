package io.github.mangi.nexo.ui.screens.subagent

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.agent.subagent.SubagentProfile
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val SUBAGENT_CONTEXT_BUDGET_OPTIONS: List<Int?> = listOf(
    null,
    16_000,
    32_000,
    64_000,
    128_000,
    256_000,
    512_000,
    1_000_000,
    2_000_000,
)

internal val SUBAGENT_TOOL_CALL_BUDGET_OPTIONS: List<Int?> = listOf(null, 8, 16, 32, 64, 128, 256, 500)

internal fun formatSubagentTokenBudget(value: Int): String = when {
    value >= 1_000_000 && value % 1_000_000 == 0 -> "${value / 1_000_000}M"
    value >= 1_000 && value % 1_000 == 0 -> "${value / 1_000}K"
    value >= 1_000 -> "${value / 1_000}K"
    else -> value.toString()
}

@Immutable
internal data class SubagentIconSpec(
    val key: String,
    val icon: ImageVector,
    val tone: NexoIconTone,
    val label: String,
)

@Immutable
internal data class SubagentToneOption(
    val tone: NexoIconTone,
    val label: String,
)

internal object SubagentIconCatalog {
    private const val PREFS_NAME = "nexo_subagent_ui_icons"
    private const val KEY_PREFIX = "profile_icon:"

    val customIconOptions: List<SubagentIconSpec> = listOf(
        SubagentIconSpec("smart_toy", NexoIcons.SmartToy, NexoIconTone.MODEL, "助手"),
        SubagentIconSpec("terminal", NexoIcons.Terminal, NexoIconTone.TOOL, "终端"),
        SubagentIconSpec("analytics", NexoIcons.Analytics, NexoIconTone.MODEL, "分析"),
        SubagentIconSpec("science", NexoIcons.Science, NexoIconTone.SYSTEM, "实验"),
        SubagentIconSpec("security", NexoIcons.Security, NexoIconTone.RISK, "安全"),
        SubagentIconSpec("psychology", NexoIcons.Psychology, NexoIconTone.MEMORY, "思维"),
        SubagentIconSpec("bolt", NexoIcons.Bolt, NexoIconTone.AUTOMATION, "效率"),
        SubagentIconSpec("bookmarks", NexoIcons.Bookmarks, NexoIconTone.MEMORY, "资料"),
        SubagentIconSpec("build", NexoIcons.Build, NexoIconTone.TOOL, "工程"),
        SubagentIconSpec("hub", NexoIcons.Hub, NexoIconTone.SYSTEM, "协作"),
    )

    val customToneOptions: List<SubagentToneOption> = listOf(
        SubagentToneOption(NexoIconTone.MODEL, "钴蓝"),
        SubagentToneOption(NexoIconTone.SYSTEM, "翠绿"),
        SubagentToneOption(NexoIconTone.MEMORY, "珊瑚"),
        SubagentToneOption(NexoIconTone.AUTOMATION, "琥珀"),
        SubagentToneOption(NexoIconTone.RISK, "绯红"),
    )

    private val customByKey: Map<String, SubagentIconSpec> =
        customIconOptions.associateBy { it.key }

    private val builtinByName: Map<String, SubagentIconSpec> = mapOf(
        SubagentProfile.TYPE_MEETING_HOST to SubagentIconSpec("meeting-host", NexoIcons.Groups, NexoIconTone.MEMORY, "主持协调"),
        SubagentProfile.TYPE_EXPLORE to SubagentIconSpec("explore", NexoIcons.Explore, NexoIconTone.MODEL, "文件探索"),
        "research" to SubagentIconSpec("research", NexoIcons.TravelExplore, NexoIconTone.AUTOMATION, "网络研究"),
        "fact-check" to SubagentIconSpec("fact-check", NexoIcons.VerifiedUser, NexoIconTone.SYSTEM, "事实核验"),
        SubagentProfile.TYPE_PLAN to SubagentIconSpec("plan", NexoIcons.Map, NexoIconTone.AUTOMATION, "方案规划"),
        SubagentProfile.TYPE_CODER to SubagentIconSpec("coder", NexoIcons.Code, NexoIconTone.TOOL, "编码实施"),
        "reviewer" to SubagentIconSpec("reviewer", NexoIcons.FactCheck, NexoIconTone.RISK, "独立审查"),
        "data-analyst" to SubagentIconSpec("data-analyst", NexoIcons.Insights, NexoIconTone.MODEL, "数据分析"),
        "writer" to SubagentIconSpec("writer", NexoIcons.EditNote, NexoIconTone.MEMORY, "写作"),
        "editor" to SubagentIconSpec("editor", NexoIcons.Translate, NexoIconTone.AUTOMATION, "编辑翻译"),
        "document-maker" to SubagentIconSpec("document-maker", NexoIcons.Description, NexoIconTone.TOOL, "文档制作"),
        "personal-assistant" to SubagentIconSpec("personal-assistant", NexoIcons.SupportAgent, NexoIconTone.SYSTEM, "个人助理"),
        "device-diagnostics" to SubagentIconSpec("device-diagnostics", NexoIcons.MonitorHeart, NexoIconTone.RISK, "设备诊断"),
    )

    fun resolve(profile: SubagentProfile, context: Context? = null): SubagentIconSpec {
        val normalized = profile.name.trim().lowercase()
        if (profile.builtin) {
            builtinByName[normalized]?.let { return it }
        }
        if (context != null) {
            val (savedKey, savedTone) = loadSelection(context, normalized)
            if (savedKey != null || savedTone != null) {
                return resolveForDraft(normalized, savedKey, savedTone)
            }
        }
        builtinByName[normalized]?.let { return it }
        return fallbackByName(normalized)
    }

    fun resolveForDraft(
        name: String,
        iconKey: String?,
        iconTone: NexoIconTone?,
    ): SubagentIconSpec {
        val base = iconKey?.let(customByKey::get)
            ?: name.trim().lowercase().takeIf(String::isNotEmpty)?.let(::fallbackByName)
            ?: customIconOptions.first()
        return if (iconTone != null) base.copy(tone = iconTone) else base
    }

    fun loadSelection(context: Context, profileName: String): Pair<String?, NexoIconTone?> {
        val normalized = profileName.trim().lowercase()
        if (normalized.isEmpty()) return null to null
        val raw = prefs(context).getString(KEY_PREFIX + normalized, null) ?: return null to null
        val parts = raw.split("|", limit = 2)
        val key = parts.getOrNull(0)?.takeIf { it in customByKey }
        val tone = parts.getOrNull(1)?.let { toneName ->
            NexoIconTone.entries.firstOrNull { it.name == toneName }
        }
        return key to tone
    }

    fun saveSelection(
        context: Context,
        savedName: String,
        originalName: String?,
        iconKey: String?,
        iconTone: NexoIconTone?,
    ) {
        val targetKey = savedName.trim().lowercase()
        if (targetKey.isEmpty()) return
        val editor = prefs(context).edit()
        val oldKey = originalName?.trim()?.lowercase()
        if (!oldKey.isNullOrEmpty() && oldKey != targetKey) {
            editor.remove(KEY_PREFIX + oldKey)
        }
        val cleanKey = iconKey?.takeIf { it in customByKey }.orEmpty()
        val cleanTone = iconTone?.name.orEmpty()
        if (cleanKey.isEmpty() && cleanTone.isEmpty()) {
            editor.remove(KEY_PREFIX + targetKey)
        } else {
            editor.putString(KEY_PREFIX + targetKey, "$cleanKey|$cleanTone")
        }
        editor.apply()
    }

    fun deleteSelection(context: Context, profileName: String) {
        val normalized = profileName.trim().lowercase()
        if (normalized.isEmpty()) return
        prefs(context).edit().remove(KEY_PREFIX + normalized).apply()
    }

    private fun fallbackByName(normalized: String): SubagentIconSpec {
        if (normalized.isEmpty()) return customIconOptions.first()
        val index = Math.floorMod(normalized.hashCode(), customIconOptions.size)
        return customIconOptions[index]
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}

internal fun subagentRoleIcon(profile: SubagentProfile): ImageVector =
    SubagentIconCatalog.resolve(profile).icon

@Composable
internal fun SubagentIconPickerSection(
    draft: CustomSubagentDraft,
    onDraftChange: (CustomSubagentDraft) -> Unit,
) {
    val isDark = LocalNexoThemeTokens.current.isDark
    val resolvedIcon = remember(draft.name, draft.iconKey, draft.iconTone) {
        SubagentIconCatalog.resolveForDraft(draft.name, draft.iconKey, draft.iconTone)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NexoIconTile(
                icon = resolvedIcon.icon,
                tone = resolvedIcon.tone,
                size = 40.dp,
                glyphSize = 21.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = draft.name.ifBlank { "图标与主题色" },
                    style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "点选下方图标与色系自定义外观",
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SubagentIconCatalog.customToneOptions.forEach { option ->
                    val color = if (isDark) option.tone.darkAccent else option.tone.accent
                    val selected = resolvedIcon.tone == option.tone
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(color)
                            .then(
                                if (selected) {
                                    Modifier.border(2.dp, MiuixTheme.colorScheme.onSurface.copy(alpha = 0.72f), CircleShape)
                                } else {
                                    Modifier
                                },
                            )
                            .clickable {
                                onDraftChange(draft.copy(iconKey = resolvedIcon.key, iconTone = option.tone))
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            Icon(
                                imageVector = NexoIcons.Check,
                                contentDescription = option.label,
                                tint = Color.White,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }
            }
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(
                items = SubagentIconCatalog.customIconOptions,
                key = { it.key },
            ) { option ->
                val selected = resolvedIcon.key == option.key
                val tileTone = if (selected) resolvedIcon.tone else option.tone
                val ringColor = if (selected) MiuixTheme.colorScheme.primary else Color.Transparent
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .border(1.5.dp, ringColor, RoundedCornerShape(12.dp))
                        .clickable {
                            onDraftChange(draft.copy(iconKey = option.key, iconTone = draft.iconTone ?: option.tone))
                        }
                        .padding(3.dp),
                ) {
                    NexoIconTile(
                        icon = option.icon,
                        tone = tileTone,
                        size = 36.dp,
                        glyphSize = 19.dp,
                    )
                }
            }
        }
    }
}
