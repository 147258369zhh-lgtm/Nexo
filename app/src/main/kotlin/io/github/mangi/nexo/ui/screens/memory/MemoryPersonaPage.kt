package io.github.mangi.nexo.ui.screens.memory

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.memory.NexoMemoryWorkspace
import io.github.mangi.nexo.agent.memory.PersonaEmojiPolicy
import io.github.mangi.nexo.agent.memory.PersonaMarkdownSnapshot
import io.github.mangi.nexo.agent.memory.PersonaProfile
import io.github.mangi.nexo.agent.memory.PersonaTone
import io.github.mangi.nexo.agent.memory.PersonaVerbosity
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoEqualButtonRow
import io.github.mangi.nexo.ui.components.NexoIconButton
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.memory.PersonaMarkdownDocument
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class PersonaEditField(
    val title: String,
    val label: String,
    val hint: String,
    val maxChars: Int,
    val minLines: Int,
    val maxLines: Int,
) {
    CustomStyle("自定义基础风格", "表达风格", "留空将恢复默认风格（例如：回答简明直白，多用类比解释）", NexoMemoryWorkspace.MAX_LEGACY_PERSONA_CHARS, 3, 6),
    UserCallName("称呼设置", "对你的称呼", "留空表示不指定（例如：老板、老张、Alex）", NexoMemoryWorkspace.MAX_USER_CALL_NAME_CHARS, 1, 2),
    AssistantIdentity("助手定位", "角色与自称", "留空使用默认定位（例如：资深 Android 架构搭档）", NexoMemoryWorkspace.MAX_IDENTITY_CHARS, 1, 3),
    Structure("结构偏好", "输出结构要求", "留空不限制（例如：结论先行，善用分点与对比表格）", NexoMemoryWorkspace.MAX_STRUCTURE_CHARS, 2, 4),
    UserBackground("用户背景简介", "专业与场景背景", "留空不设定（例如：Android 架构师，专注端侧 AI 与 Kotlin 性能）", PersonaMarkdownDocument.MAX_USER_BACKGROUND_CHARS, 2, 5),
    CustomNotes("补充规则与忌讳", "补充要求", "可填写长期偏好或避坑提醒，不改变权限与工具策略", NexoMemoryWorkspace.MAX_CUSTOM_NOTES_CHARS, 3, 8),
}

private data class PersonaScenePreset(
    val id: String,
    val title: String,
    val subtitle: String,
    val presetId: String,
    val identity: String,
    val verbosityId: String,
    val toneId: String,
    val emojiPolicyId: String,
    val critiqueStyleId: String,
)

private val PERSONA_SCENE_PRESETS = listOf(
    PersonaScenePreset(
        id = "balanced",
        title = "默认平衡",
        subtitle = "自然均衡 · 通用日常",
        presetId = "default",
        identity = "",
        verbosityId = "default",
        toneId = "default",
        emojiPolicyId = "default",
        critiqueStyleId = "default",
    ),
    PersonaScenePreset(
        id = "engineering",
        title = "工程效率",
        subtitle = "直奔本质 · 精简直指",
        presetId = "geek",
        identity = "资深工程效率搭档",
        verbosityId = "concise",
        toneId = "objective",
        emojiPolicyId = "none",
        critiqueStyleId = "direct",
    ),
    PersonaScenePreset(
        id = "research",
        title = "严谨研究",
        subtitle = "深度拆解 · 客观权衡",
        presetId = "analytical",
        identity = "严谨分析研究助手",
        verbosityId = "detailed",
        toneId = "objective",
        emojiPolicyId = "none",
        critiqueStyleId = "neutral",
    ),
    PersonaScenePreset(
        id = "companion",
        title = "轻松陪伴",
        subtitle = "温暖自然 · 温和建议",
        presetId = "friendly",
        identity = "温暖随和的日常搭档",
        verbosityId = "default",
        toneId = "warm",
        emojiPolicyId = "moderate",
        critiqueStyleId = "gentle",
    ),
)

private val RESPONSE_LANGUAGE_OPTIONS = listOf(
    "default" to "跟随提问",
    "zh" to "始终中文",
    "en" to "始终英文",
    "bilingual" to "中英对照",
)

private val CRITIQUE_STYLE_OPTIONS = listOf(
    "default" to "默认平衡",
    "direct" to "直指问题",
    "gentle" to "温和建议",
    "neutral" to "中立客观",
)

internal data class PromptOptimizationModelOption(
    val providerId: String,
    val modelId: String,
    val label: String,
)

/** [save] / [saveProfile] / [saveMarkdown] persists the persona preference and refreshes caller state. */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun MemoryPersonaPage(
    persona: Result<String>?,
    profile: Result<PersonaProfile>? = null,
    markdownSnapshot: Result<PersonaMarkdownSnapshot>? = null,
    modelRoles: ModelRoleSettings,
    optimizationModels: List<PromptOptimizationModelOption>,
    retry: () -> Unit,
    save: suspend (String) -> Result<Boolean>,
    saveProfile: (suspend (PersonaProfile) -> Result<Boolean>)? = null,
    saveMarkdown: (suspend (String) -> Result<PersonaMarkdownSnapshot>)? = null,
    saveModelRoles: suspend (ModelRoleSettings) -> Result<Boolean>,
) {
    val scope = rememberCoroutineScope()
    val scheme = MiuixTheme.colorScheme
    val current = persona?.getOrNull()
    val fallbackProfile = profile?.getOrNull() ?: current?.let {
        val matching = NexoMemoryWorkspace.PERSONA_PRESETS.firstOrNull { p -> p.style == it }
        PersonaProfile(presetId = matching?.id ?: if (it.isBlank()) "default" else "custom", styleText = it)
    } ?: PersonaProfile()

    val currentDoc = markdownSnapshot?.getOrNull()?.document ?: PersonaMarkdownDocument(
        presetId = fallbackProfile.presetId,
        styleText = fallbackProfile.styleText,
        userCallName = fallbackProfile.userCallName,
        assistantIdentity = fallbackProfile.assistantIdentity,
        verbosityId = fallbackProfile.verbosity.id,
        toneId = fallbackProfile.tone.id,
        structurePreference = fallbackProfile.structurePreference,
        emojiPolicyId = fallbackProfile.emojiPolicy.id,
        proactiveFollowUp = fallbackProfile.proactiveFollowUp,
        customNotes = fallbackProfile.customNotes,
        extraRules = fallbackProfile.extraRules,
    )

    val presets = NexoMemoryWorkspace.PERSONA_PRESETS
    val personaOptions = remember(presets) { presets.map { it.label } + "自定义" }
    val presetIndex = presets.indexOfFirst { it.id == currentDoc.presetId }
    val isCustom = current != null && (currentDoc.presetId == "custom" || presetIndex < 0)

    var editingField by rememberSaveable { mutableStateOf<PersonaEditField?>(null) }
    var draft by rememberSaveable { mutableStateOf("") }
    var ruleDialogOpen by rememberSaveable { mutableStateOf(false) }
    var editingRuleIndex by rememberSaveable { mutableIntStateOf(-1) }
    var ruleDraft by rememberSaveable { mutableStateOf("") }
    var showMarkdownDialog by rememberSaveable { mutableStateOf(false) }
    var markdownDraft by rememberSaveable { mutableStateOf("") }
    var markdownError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }

    val cleanDraft = draft.trim()
    val activeField = editingField
    val tooLong = activeField != null && cleanDraft.length > activeField.maxChars
    val canSaveDialog = activeField != null && !saving && current != null && !tooLong

    val cleanRuleDraft = ruleDraft.trim().replace('\n', ' ')
    val ruleTooLong = cleanRuleDraft.length > PersonaMarkdownDocument.MAX_EXTRA_RULE_CHARS
    val canSaveRule = !saving && current != null && cleanRuleDraft.isNotEmpty() && !ruleTooLong

    fun PersonaMarkdownDocument.toProfile(): PersonaProfile = PersonaProfile(
        presetId = presetId,
        styleText = styleText,
        userCallName = userCallName,
        assistantIdentity = assistantIdentity,
        verbosity = PersonaVerbosity.entries.firstOrNull { it.id == verbosityId } ?: PersonaVerbosity.Default,
        tone = PersonaTone.entries.firstOrNull { it.id == toneId } ?: PersonaTone.Default,
        structurePreference = structurePreference,
        emojiPolicy = PersonaEmojiPolicy.entries.firstOrNull { it.id == emojiPolicyId } ?: PersonaEmojiPolicy.Default,
        proactiveFollowUp = proactiveFollowUp,
        customNotes = customNotes,
        extraRules = extraRules,
    )

    fun openEditor(field: PersonaEditField) {
        if (saving || current == null) return
        draft = when (field) {
            PersonaEditField.CustomStyle -> if (isCustom) currentDoc.styleText else ""
            PersonaEditField.UserCallName -> currentDoc.userCallName
            PersonaEditField.AssistantIdentity -> currentDoc.assistantIdentity
            PersonaEditField.Structure -> currentDoc.structurePreference
            PersonaEditField.UserBackground -> currentDoc.userBackground
            PersonaEditField.CustomNotes -> currentDoc.customNotes
        }
        saveFailed = false
        editingField = field
    }

    fun persistDocument(nextDoc: PersonaMarkdownDocument, onSuccess: () -> Unit = {}) {
        if (saving || current == null) return
        saving = true
        saveFailed = false
        scope.launch {
            try {
                val ok = if (saveMarkdown != null) {
                    saveMarkdown(PersonaMarkdownDocument.render(nextDoc)).isSuccess
                } else if (saveProfile != null) {
                    saveProfile(nextDoc.toProfile()).getOrDefault(false)
                } else {
                    save(NexoMemoryWorkspace.compilePersona(nextDoc.toProfile())).getOrDefault(false)
                }
                if (ok) {
                    editingField = null
                    ruleDialogOpen = false
                    onSuccess()
                } else {
                    saveFailed = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                saveFailed = true
            } finally {
                saving = false
            }
        }
    }

    val compiledPreview = remember(currentDoc, current) {
        val base = NexoMemoryWorkspace.compilePersona(currentDoc.toProfile())
        val extended = PersonaMarkdownDocument.compileExtendedDirectives(currentDoc)
        buildList {
            if (base.isNotBlank()) add(base)
            addAll(extended)
        }.joinToString("\n").ifBlank { current.orEmpty() }
    }

    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    Column(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 1. Multi-persona quick presets (preserves user call name, background & standing rules)
        NexoSettingsSmallTitle("场景人格快选")
        NexoSettingsCard(
            Modifier.fillMaxWidth().padding(horizontal = pageHorizontal),
            insideMargin = PaddingValues(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PERSONA_SCENE_PRESETS.chunked(2).forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowItems.forEach { scene ->
                            val selected = currentDoc.presetId == scene.presetId &&
                                currentDoc.verbosityId == scene.verbosityId &&
                                currentDoc.toneId == scene.toneId &&
                                currentDoc.critiqueStyleId == scene.critiqueStyleId
                            val tileShape = smoothShape(14.dp)
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(tileShape)
                                    .background(
                                        if (selected) scheme.primary.copy(alpha = 0.13f)
                                        else scheme.surfaceContainerHigh.copy(alpha = 0.55f),
                                    )
                                    .border(
                                        width = if (selected) 1.dp else 0.7.dp,
                                        color = if (selected) scheme.primary.copy(alpha = 0.55f)
                                        else scheme.dividerLine.copy(alpha = 0.45f),
                                        shape = tileShape,
                                    )
                                    .clickable(enabled = current != null && !saving) {
                                        val presetStyle = presets.firstOrNull { it.id == scene.presetId }?.style.orEmpty()
                                        persistDocument(
                                            currentDoc.copy(
                                                presetId = scene.presetId,
                                                styleText = presetStyle,
                                                assistantIdentity = scene.identity,
                                                verbosityId = scene.verbosityId,
                                                toneId = scene.toneId,
                                                emojiPolicyId = scene.emojiPolicyId,
                                                critiqueStyleId = scene.critiqueStyleId,
                                            ),
                                        )
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = scene.title,
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (selected) scheme.primary else scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = scene.subtitle,
                                    fontSize = 11.5.sp,
                                    lineHeight = 15.sp,
                                    color = scheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                Text(
                    text = "切换场景仅调整风格与表达维度，保留你的称呼、背景简介和长期守则。",
                    style = MiuixTheme.textStyles.footnote2,
                    color = scheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(horizontal = 2.dp),
                )
            }
        }

        // 2. Base style
        NexoSettingsSmallTitle("基础风格")
        NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal), insideMargin = PaddingValues(0.dp)) {
            NexoSettingsDropdownPreference(
                title = "基础风格",
                items = personaOptions,
                selectedIndex = if (isCustom) personaOptions.lastIndex else presetIndex.coerceAtLeast(0),
                showValue = current != null,
                enabled = current != null && !saving,
                onSelectedIndexChange = { index ->
                    if (index == personaOptions.lastIndex) {
                        openEditor(PersonaEditField.CustomStyle)
                    } else {
                        presets.getOrNull(index)?.let { preset ->
                            persistDocument(currentDoc.copy(presetId = preset.id, styleText = preset.style))
                        }
                    }
                },
            )
            if (isCustom) {
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                NexoSettingsArrowPreference(
                    title = "自定义风格描述",
                    trailingValue = currentDoc.styleText.ifBlank { "未设置" },
                    enabled = current != null && !saving,
                    onClick = { openEditor(PersonaEditField.CustomStyle) },
                )
            }
        }

        // 3. Call name & assistant identity (right-aligned ColorOS rows)
        NexoSettingsSmallTitle("称呼与定位")
        NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal), insideMargin = PaddingValues(0.dp)) {
            NexoSettingsArrowPreference(
                title = "对你的称呼",
                trailingValue = currentDoc.userCallName.ifBlank { "未设置" },
                enabled = current != null && !saving,
                onClick = { openEditor(PersonaEditField.UserCallName) },
            )
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            NexoSettingsArrowPreference(
                title = "助手定位",
                trailingValue = currentDoc.assistantIdentity.ifBlank { "未设置" },
                enabled = current != null && !saving,
                onClick = { openEditor(PersonaEditField.AssistantIdentity) },
            )
        }

        // 4. Expression dimensions
        NexoSettingsSmallTitle("表达维度")
        NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal), insideMargin = PaddingValues(0.dp)) {
            NexoSettingsDropdownPreference(
                title = "回复篇幅",
                items = PersonaVerbosity.entries.map { it.label },
                selectedIndex = PersonaVerbosity.entries.indexOfFirst { it.id == currentDoc.verbosityId }.coerceAtLeast(0),
                enabled = current != null && !saving,
                onSelectedIndexChange = { idx ->
                    PersonaVerbosity.entries.getOrNull(idx)?.let {
                        persistDocument(currentDoc.copy(verbosityId = it.id))
                    }
                },
            )
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            NexoSettingsDropdownPreference(
                title = "语气温度",
                items = PersonaTone.entries.map { it.label },
                selectedIndex = PersonaTone.entries.indexOfFirst { it.id == currentDoc.toneId }.coerceAtLeast(0),
                enabled = current != null && !saving,
                onSelectedIndexChange = { idx ->
                    PersonaTone.entries.getOrNull(idx)?.let {
                        persistDocument(currentDoc.copy(toneId = it.id))
                    }
                },
            )
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            NexoSettingsArrowPreference(
                title = "结构偏好",
                trailingValue = currentDoc.structurePreference.ifBlank { "未设置" },
                enabled = current != null && !saving,
                onClick = { openEditor(PersonaEditField.Structure) },
            )
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            NexoSettingsDropdownPreference(
                title = "Emoji 风格",
                items = PersonaEmojiPolicy.entries.map { it.label },
                selectedIndex = PersonaEmojiPolicy.entries.indexOfFirst { it.id == currentDoc.emojiPolicyId }.coerceAtLeast(0),
                enabled = current != null && !saving,
                onSelectedIndexChange = { idx ->
                    PersonaEmojiPolicy.entries.getOrNull(idx)?.let {
                        persistDocument(currentDoc.copy(emojiPolicyId = it.id))
                    }
                },
            )
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            NexoSettingsSwitchPreference(
                title = "主动给出下一步建议",
                summary = "在回答结尾按需附带 1–2 条可执行的后续建议",
                checked = currentDoc.proactiveFollowUp,
                enabled = current != null && !saving,
                onCheckedChange = { checked ->
                    persistDocument(currentDoc.copy(proactiveFollowUp = checked))
                },
            )
        }

        // 5. Stance & User Background
        NexoSettingsSmallTitle("沟通立场与背景")
        NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal), insideMargin = PaddingValues(0.dp)) {
            NexoSettingsDropdownPreference(
                title = "回应语言",
                items = RESPONSE_LANGUAGE_OPTIONS.map { it.second },
                selectedIndex = RESPONSE_LANGUAGE_OPTIONS.indexOfFirst { it.first == currentDoc.responseLanguage }.coerceAtLeast(0),
                enabled = current != null && !saving,
                onSelectedIndexChange = { idx ->
                    RESPONSE_LANGUAGE_OPTIONS.getOrNull(idx)?.let { (id, _) ->
                        persistDocument(currentDoc.copy(responseLanguage = id))
                    }
                },
            )
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            NexoSettingsDropdownPreference(
                title = "批判与质疑风格",
                items = CRITIQUE_STYLE_OPTIONS.map { it.second },
                selectedIndex = CRITIQUE_STYLE_OPTIONS.indexOfFirst { it.first == currentDoc.critiqueStyleId }.coerceAtLeast(0),
                enabled = current != null && !saving,
                onSelectedIndexChange = { idx ->
                    CRITIQUE_STYLE_OPTIONS.getOrNull(idx)?.let { (id, _) ->
                        persistDocument(currentDoc.copy(critiqueStyleId = id))
                    }
                },
            )
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            NexoSettingsArrowPreference(
                title = "用户背景简介",
                trailingValue = currentDoc.userBackground.ifBlank { "未设置" },
                enabled = current != null && !saving,
                onClick = { openEditor(PersonaEditField.UserBackground) },
            )
        }

        // 6. Standing Rules interactive card (wired directly to PersonaMarkdownDocument.extraRules)
        NexoSettingsSmallTitle("长期守则")
        NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal), insideMargin = PaddingValues(0.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "固定约束条目",
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "${currentDoc.extraRules.size}/${PersonaMarkdownDocument.MAX_EXTRA_RULES}",
                        style = MiuixTheme.textStyles.footnote2,
                        color = scheme.onSurfaceVariantSummary,
                    )
                }
                if (currentDoc.extraRules.size < PersonaMarkdownDocument.MAX_EXTRA_RULES) {
                    NexoIconButton(
                        onClick = {
                            editingRuleIndex = -1
                            ruleDraft = ""
                            saveFailed = false
                            ruleDialogOpen = true
                        },
                        enabled = current != null && !saving,
                        minWidth = 36.dp,
                        minHeight = 36.dp,
                    ) {
                        Icon(
                            imageVector = NexoIcons.Add,
                            contentDescription = "添加长期守则",
                            tint = scheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
            if (currentDoc.extraRules.isEmpty()) {
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = current != null && !saving) {
                            editingRuleIndex = -1
                            ruleDraft = ""
                            saveFailed = false
                            ruleDialogOpen = true
                        }
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                ) {
                    Text(
                        text = "点击添加长期守则（最多 12 条，例如：先核对代码再下结论）",
                        style = MiuixTheme.textStyles.footnote1,
                        color = scheme.onSurfaceVariantSummary,
                    )
                }
            } else {
                currentDoc.extraRules.forEachIndexed { index, rule ->
                    NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = current != null && !saving) {
                                editingRuleIndex = index
                                ruleDraft = rule
                                saveFailed = false
                                ruleDialogOpen = true
                            }
                            .padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${index + 1}. $rule",
                            style = MiuixTheme.textStyles.body2,
                            color = scheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        NexoIconButton(
                            onClick = {
                                val nextRules = currentDoc.extraRules.filterIndexed { i, _ -> i != index }
                                persistDocument(currentDoc.copy(extraRules = nextRules))
                            },
                            enabled = current != null && !saving,
                            minWidth = 34.dp,
                            minHeight = 34.dp,
                        ) {
                            Icon(
                                imageVector = NexoIcons.DeleteOutline,
                                contentDescription = "删除守则",
                                tint = scheme.onSurfaceVariantSummary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }

        // 7. Supplemental custom notes
        NexoSettingsSmallTitle("补充规则与忌讳")
        NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal), insideMargin = PaddingValues(0.dp)) {
            NexoSettingsArrowPreference(
                title = "补充要求",
                trailingValue = currentDoc.customNotes.ifBlank { "未设置" },
                enabled = current != null && !saving,
                onClick = { openEditor(PersonaEditField.CustomNotes) },
            )
        }

        // 8. Effective persona preview & PERSONA.md audit card
        if (current != null) {
            NexoSettingsCard(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal), insideMargin = PaddingValues(16.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("当前生效人格预览", style = MiuixTheme.textStyles.title4)
                        if (compiledPreview.isNotBlank()) {
                            Text(
                                "${compiledPreview.length}/${NexoMemoryWorkspace.MAX_COMPILED_PERSONA_CHARS}",
                                style = MiuixTheme.textStyles.footnote2,
                                color = scheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                    Text(
                        compiledPreview.ifBlank { "使用模型默认表达，不额外添加人格指令。" },
                        style = MiuixTheme.textStyles.body2,
                        color = scheme.onSurface,
                    )
                    val snap = markdownSnapshot?.getOrNull()
                    if (snap != null) {
                        Text(
                            "Layer 1 审计文件：PERSONA.md · rev ${snap.revision.take(8)}",
                            style = MiuixTheme.textStyles.footnote2,
                            color = scheme.onSurfaceVariantSummary,
                        )
                    }
                    val previewActions = buildList {
                        if (snap != null && saveMarkdown != null) {
                            add(
                                NexoDialogActionSpec(
                                    text = "编辑 PERSONA.md",
                                    enabled = !saving,
                                    primary = compiledPreview.isBlank(),
                                    onClick = {
                                        markdownDraft = snap.markdown
                                        markdownError = null
                                        showMarkdownDialog = true
                                    },
                                ),
                            )
                        }
                        if (!currentDoc.isDefault || compiledPreview.isNotBlank()) {
                            add(
                                NexoDialogActionSpec(
                                    text = "恢复默认人格",
                                    enabled = !saving,
                                    onClick = { persistDocument(PersonaMarkdownDocument()) },
                                ),
                            )
                        }
                    }
                    if (previewActions.isNotEmpty()) {
                        NexoEqualButtonRow(actions = previewActions, buttonHeight = 42.dp)
                    }
                }
            }
        }

        if (persona == null) {
            Text(
                "正在读取…",
                modifier = Modifier.padding(horizontal = pageHorizontal),
                style = MiuixTheme.textStyles.footnote1,
            )
        } else if (persona.isFailure) {
            Text(
                "人格设定读取失败。",
                modifier = Modifier.padding(horizontal = pageHorizontal),
                style = MiuixTheme.textStyles.footnote1,
                color = scheme.error,
            )
            NexoTextButton(
                "重试",
                onClick = retry,
                modifier = Modifier.padding(horizontal = pageHorizontal),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
        if (saveFailed && editingField == null && !ruleDialogOpen) {
            Text(
                "人格设定未保存，请检查内容（避免敏感凭据或越权指令）后重试。",
                modifier = Modifier.padding(horizontal = pageHorizontal),
                style = MiuixTheme.textStyles.footnote1,
                color = scheme.error,
            )
        }
    }

    if (activeField != null) {
        NexoWindowDialog(
            show = true,
            title = activeField.title,
            onDismissRequest = { if (!saving) { editingField = null; saveFailed = false } },
        ) {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                NexoTextField(
                    value = draft,
                    onValueChange = { draft = it; saveFailed = false },
                    label = activeField.label,
                    enabled = !saving,
                    minLines = activeField.minLines,
                    maxLines = activeField.maxLines,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "${cleanDraft.length} / ${activeField.maxChars} · ${activeField.hint}",
                    modifier = Modifier.padding(top = 6.dp),
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (tooLong) scheme.error else scheme.onSurfaceVariantSummary,
                )
                val error = when {
                    tooLong -> "最多 ${activeField.maxChars} 字符。"
                    saveFailed -> "内容未保存，请确认不包含敏感信息或越权指令。"
                    else -> null
                }
                if (error != null) {
                    Text(
                        error,
                        modifier = Modifier.padding(top = 6.dp),
                        style = MiuixTheme.textStyles.footnote1,
                        color = scheme.error,
                    )
                }
            }
            MiuixDialogActions(
                confirmText = if (saving) "正在保存…" else "保存",
                cancelText = "取消",
                confirmEnabled = canSaveDialog,
                cancelEnabled = !saving,
                onCancel = { editingField = null; saveFailed = false },
                onConfirm = {
                    if (!canSaveDialog) return@MiuixDialogActions
                    val nextDoc = when (activeField) {
                        PersonaEditField.CustomStyle -> if (cleanDraft.isEmpty()) {
                            currentDoc.copy(presetId = "default", styleText = "")
                        } else {
                            currentDoc.copy(presetId = "custom", styleText = cleanDraft)
                        }
                        PersonaEditField.UserCallName -> currentDoc.copy(userCallName = cleanDraft)
                        PersonaEditField.AssistantIdentity -> currentDoc.copy(assistantIdentity = cleanDraft)
                        PersonaEditField.Structure -> currentDoc.copy(structurePreference = cleanDraft)
                        PersonaEditField.UserBackground -> currentDoc.copy(userBackground = cleanDraft)
                        PersonaEditField.CustomNotes -> currentDoc.copy(customNotes = cleanDraft)
                    }
                    persistDocument(nextDoc)
                },
            )
        }
    }

    if (ruleDialogOpen) {
        NexoWindowDialog(
            show = true,
            title = if (editingRuleIndex >= 0) "编辑长期守则" else "添加长期守则",
            onDismissRequest = { if (!saving) { ruleDialogOpen = false; saveFailed = false } },
        ) {
            Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                NexoTextField(
                    value = ruleDraft,
                    onValueChange = { ruleDraft = it; saveFailed = false },
                    label = "守则内容",
                    enabled = !saving,
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "${cleanRuleDraft.length} / ${PersonaMarkdownDocument.MAX_EXTRA_RULE_CHARS} · 简明约束，不改变权限与安全边界",
                    modifier = Modifier.padding(top = 6.dp),
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (ruleTooLong) scheme.error else scheme.onSurfaceVariantSummary,
                )
                val error = when {
                    ruleTooLong -> "单条守则最多 ${PersonaMarkdownDocument.MAX_EXTRA_RULE_CHARS} 字符。"
                    saveFailed -> "守则未保存，请确认不包含敏感信息或越权指令。"
                    else -> null
                }
                if (error != null) {
                    Text(
                        error,
                        modifier = Modifier.padding(top = 6.dp),
                        style = MiuixTheme.textStyles.footnote1,
                        color = scheme.error,
                    )
                }
            }
            MiuixDialogActions(
                confirmText = if (saving) "正在保存…" else "保存",
                cancelText = "取消",
                confirmEnabled = canSaveRule,
                cancelEnabled = !saving,
                onCancel = { ruleDialogOpen = false; saveFailed = false },
                onConfirm = {
                    if (!canSaveRule) return@MiuixDialogActions
                    val nextRules = currentDoc.extraRules.toMutableList()
                    if (editingRuleIndex in nextRules.indices) {
                        nextRules[editingRuleIndex] = cleanRuleDraft
                    } else if (nextRules.size < PersonaMarkdownDocument.MAX_EXTRA_RULES) {
                        nextRules.add(cleanRuleDraft)
                    }
                    persistDocument(currentDoc.copy(extraRules = nextRules))
                },
            )
        }
    }

    if (showMarkdownDialog && saveMarkdown != null) {
        NexoWindowDialog(
            show = true,
            title = "审计与编辑 PERSONA.md",
            onDismissRequest = { if (!saving) { showMarkdownDialog = false; markdownError = null } },
        ) {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                NexoTextField(
                    value = markdownDraft,
                    onValueChange = { markdownDraft = it; markdownError = null },
                    label = "PERSONA.md",
                    enabled = !saving,
                    minLines = 8,
                    maxLines = 16,
                    modifier = Modifier.fillMaxWidth(),
                )
                markdownError?.let { err ->
                    Text(
                        err,
                        modifier = Modifier.padding(top = 6.dp),
                        style = MiuixTheme.textStyles.footnote1,
                        color = scheme.error,
                    )
                }
            }
            MiuixDialogActions(
                confirmText = if (saving) "正在保存…" else "保存 PERSONA.md",
                cancelText = "取消",
                confirmEnabled = !saving && markdownDraft.isNotBlank(),
                cancelEnabled = !saving,
                onCancel = { showMarkdownDialog = false; markdownError = null },
                onConfirm = {
                    if (saving) return@MiuixDialogActions
                    saving = true
                    markdownError = null
                    scope.launch {
                        try {
                            val res = saveMarkdown(markdownDraft)
                            if (res.isSuccess) {
                                showMarkdownDialog = false
                            } else {
                                markdownError = res.exceptionOrNull()?.message ?: "保存 PERSONA.md 失败"
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            markdownError = "保存 PERSONA.md 失败"
                        } finally {
                            saving = false
                        }
                    }
                },
            )
        }
    }
}
