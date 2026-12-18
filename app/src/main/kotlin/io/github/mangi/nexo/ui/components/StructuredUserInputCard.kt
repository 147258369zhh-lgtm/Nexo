package io.github.mangi.nexo.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.runtime.RunInputForms
import io.github.mangi.nexo.ui.app.LocalAppearanceSettings
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.zhh_lgtm.nexo.kernel.api.UserInputPart
import io.github.zhh_lgtm.nexo.kernel.api.UserInputQuestion
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Serializable form draft held via [rememberSaveable] so configuration changes, IME toggles,
 * and theme switches never erase in-progress user answers.
 */
internal class StructuredUserInputDraftState(
    initialEncoded: String,
    private val onEncodedChange: (String) -> Unit,
) {
    var selected by mutableStateOf(decodeSelected(initialEncoded))
        private set
    var texts by mutableStateOf(decodeStringMap(initialEncoded, "texts"))
        private set
    var others by mutableStateOf(decodeStringMap(initialEncoded, "others"))
        private set
    var custom by mutableStateOf(decodeStringSet(initialEncoded, "custom"))
        private set
    var error by mutableStateOf<String?>(null)
    var invalidQuestionIds by mutableStateOf<Set<String>>(emptySet())
    var limitHintQuestionId by mutableStateOf<String?>(null)

    private fun persist() {
        val root = JSONObject()
        val selObj = JSONObject()
        selected.forEach { (k, v) -> selObj.put(k, JSONArray(v.toList())) }
        root.put("selected", selObj)
        root.put("texts", JSONObject(texts))
        root.put("others", JSONObject(others))
        root.put("custom", JSONArray(custom.toList()))
        onEncodedChange(root.toString())
    }

    fun updateSelected(questionId: String, ids: Set<String>) {
        selected = selected + (questionId to ids)
        invalidQuestionIds = invalidQuestionIds - questionId
        limitHintQuestionId = null
        error = null
        persist()
    }

    fun removeSelected(questionId: String) {
        selected = selected - questionId
        invalidQuestionIds = invalidQuestionIds - questionId
        limitHintQuestionId = null
        error = null
        persist()
    }

    fun setCustomEnabled(questionId: String, enabled: Boolean) {
        custom = if (enabled) custom + questionId else custom - questionId
        invalidQuestionIds = invalidQuestionIds - questionId
        limitHintQuestionId = null
        error = null
        persist()
    }

    fun updateText(questionId: String, value: String) {
        texts = texts + (questionId to value)
        invalidQuestionIds = invalidQuestionIds - questionId
        error = null
        persist()
    }

    fun updateOther(questionId: String, value: String) {
        others = others + (questionId to value)
        invalidQuestionIds = invalidQuestionIds - questionId
        error = null
        persist()
    }

    fun answeredCountFor(question: UserInputQuestion): Int {
        val forceCustom = question.kind != "text" && question.allowOther && question.options.isEmpty()
        return selected[question.id].orEmpty().size +
            (if ((forceCustom || question.id in custom) && others[question.id]?.isNotBlank() == true) 1 else 0) +
            (if (question.kind == "text" && texts[question.id]?.isNotBlank() == true) 1 else 0)
    }

    fun isQuestionValid(question: UserInputQuestion): Boolean {
        val count = answeredCountFor(question)
        if (question.kind == "text") {
            return !question.required || texts[question.id]?.isNotBlank() == true
        }
        if (question.id in custom && others[question.id].isNullOrBlank()) return false
        val minRequired = if (question.required) maxOf(1, question.minSelections) else question.minSelections
        if (count == 0 && !question.required) return true
        return count in minRequired..question.maxSelections.coerceAtLeast(1)
    }

    fun buildPayload(part: UserInputPart): String? {
        val invalid = part.questions.filterNot(::isQuestionValid).mapTo(linkedSetOf()) { it.id }
        val answers = JSONArray()
        part.questions.forEach { question ->
            answers.put(
                JSONObject()
                    .put("id", question.id)
                    .put(
                        "selected_ids",
                        JSONArray(
                            question.options
                                .filter { it.id in selected[question.id].orEmpty() }
                                .map { it.id },
                        ),
                    )
                    .put("text", texts[question.id].orEmpty())
                    .put(
                        "other_text",
                        others[question.id].orEmpty()
                            .takeIf { question.allowOther && (question.options.isEmpty() || question.id in custom) }
                            .orEmpty(),
                    ),
            )
        }
        val raw = JSONObject().put("answers", answers).toString()
        val parsedOk = invalid.isEmpty() && runCatching { RunInputForms.answer(part.questions, raw) }.isSuccess
        if (!parsedOk) {
            invalidQuestionIds = invalid.ifEmpty {
                part.questions.filter { it.required }.mapTo(linkedSetOf()) { it.id }
            }
            error = if (invalid.size == 1) {
                val idx = part.questions.indexOfFirst { it.id == invalid.first() }
                if (part.questions.size > 1 && idx >= 0) "请先完成第 ${idx + 1} 题的必填内容或核对选项数量"
                else "请完成必填项，并核对选项数量"
            } else {
                "还有 ${invalid.size.coerceAtLeast(1)} 道题未完成必填项或超出选项数量限制"
            }
            return null
        }
        invalidQuestionIds = emptySet()
        error = null
        return raw
    }

    companion object {
        private fun decodeSelected(encoded: String): Map<String, Set<String>> {
            val obj = runCatching { JSONObject(encoded).optJSONObject("selected") }.getOrNull() ?: return emptyMap()
            return buildMap {
                obj.keys().forEach { key ->
                    val arr = obj.optJSONArray(key) ?: return@forEach
                    put(key, List(arr.length()) { arr.optString(it) }.filter(String::isNotBlank).toSet())
                }
            }
        }

        private fun decodeStringMap(encoded: String, field: String): Map<String, String> {
            val obj = runCatching { JSONObject(encoded).optJSONObject(field) }.getOrNull() ?: return emptyMap()
            return buildMap { obj.keys().forEach { key -> put(key, obj.optString(key)) } }
        }

        private fun decodeStringSet(encoded: String, field: String): Set<String> {
            val arr = runCatching { JSONObject(encoded).optJSONArray(field) }.getOrNull() ?: return emptySet()
            return List(arr.length()) { arr.optString(it) }.filter(String::isNotBlank).toSet()
        }
    }
}

@Composable
internal fun rememberStructuredUserInputDraft(requestId: String): StructuredUserInputDraftState {
    var encoded by rememberSaveable(requestId) { mutableStateOf("{}") }
    return remember(requestId) { StructuredUserInputDraftState(encoded) { encoded = it } }
}

/**
 * Scrollable structured question list with multi-question progress pills, explicit required/min/max
 * cues, inline error highlighting, and auto-focus/BringIntoView for custom free-text supplements.
 */
@Composable
internal fun StructuredUserInputBody(
    part: UserInputPart,
    draft: StructuredUserInputDraftState,
    enabled: Boolean = true,
) {
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val dark = colors.surface.luminance() < 0.42f
    val accent = colors.primary
    val blockShape = remember { smoothShape(16.dp) }
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val requesters = remember(part.requestId, part.questions.size) {
        part.questions.associate { it.id to BringIntoViewRequester() }
    }

    LaunchedEffect(draft.invalidQuestionIds) {
        val firstInvalid = part.questions.firstOrNull { it.id in draft.invalidQuestionIds } ?: return@LaunchedEffect
        requesters[firstInvalid.id]?.bringIntoView()
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (part.questions.size > 1) {
            val answeredTotal = part.questions.count { draft.answeredCountFor(it) > 0 && draft.isQuestionValid(it) }
            val progress by animateFloatAsState(
                targetValue = (answeredTotal.toFloat() / part.questions.size).coerceIn(0f, 1f),
                animationSpec = tween(220),
                label = "user-input-progress",
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "已完成 $answeredTotal / ${part.questions.size} 题",
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurfaceVariantSummary,
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        part.questions.forEachIndexed { idx, q ->
                            val isInvalid = q.id in draft.invalidQuestionIds
                            val isDone = draft.answeredCountFor(q) > 0 && draft.isQuestionValid(q)
                            val pillBg = when {
                                isInvalid -> colors.error.copy(alpha = if (dark) 0.24f else 0.14f)
                                isDone -> accent.copy(alpha = if (dark) 0.22f else 0.14f)
                                else -> tokens.surface.nestedWell
                            }
                            val pillFg = when {
                                isInvalid -> colors.error
                                isDone -> accent
                                else -> colors.onSurfaceVariantSummary
                            }
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(pillBg)
                                    .clickable { scope.launch { requesters[q.id]?.bringIntoView() } }
                                    .padding(horizontal = 9.dp, vertical = 3.dp),
                            ) {
                                Text(
                                    text = if (isDone) "Q${idx + 1} ✓" else "Q${idx + 1}",
                                    style = MiuixTheme.textStyles.footnote2.copy(
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = pillFg,
                                )
                            }
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.5.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(accent.copy(alpha = if (dark) 0.16f else 0.12f)),
                ) {
                    if (progress > 0f) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(2.dp))
                                .background(accent),
                        )
                    }
                }
            }
        }

        part.questions.forEachIndexed { index, question ->
            val isInvalid = question.id in draft.invalidQuestionIds
            val kindLabel = when (question.kind) {
                "multiple" -> buildString {
                    append("多选")
                    if (question.minSelections > 1) append(" · 至少 ${question.minSelections} 项")
                    if (question.maxSelections in 2..12) append(" · 最多 ${question.maxSelections} 项")
                }
                "text" -> "自由回答"
                else -> "单选"
            }
            val customFocus = remember(question.id) { FocusRequester() }
            val customBringIntoView = remember(question.id) { BringIntoViewRequester() }
            val answeredCount = draft.answeredCountFor(question)
            val sectionBg = if (isInvalid) {
                colors.error.copy(alpha = if (dark) 0.11f else 0.06f)
            } else {
                tokens.surface.nestedWell
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .bringIntoViewRequester(requesters.getValue(question.id))
                    .clip(blockShape)
                    .background(sectionBg, blockShape)
                    .then(
                        if (isInvalid) Modifier.border(1.dp, colors.error.copy(alpha = 0.55f), blockShape)
                        else Modifier,
                    )
                    .padding(horizontal = 14.dp, vertical = 13.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(smoothShape(8.dp))
                                .background(
                                    (if (isInvalid) colors.error else accent)
                                        .copy(alpha = if (dark) 0.20f else 0.13f),
                                )
                                .padding(horizontal = 8.dp, vertical = 2.5.dp),
                        ) {
                            Text(
                                text = if (part.questions.size > 1) "Q${index + 1}" else "提问",
                                style = MiuixTheme.textStyles.footnote2.copy(
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = if (isInvalid) colors.error else accent,
                            )
                        }
                        Text(
                            text = kindLabel,
                            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                            color = colors.onSurfaceVariantSummary,
                        )
                        Box(
                            modifier = Modifier
                                .clip(smoothShape(6.dp))
                                .background(
                                    (if (question.required) accent else colors.onSurfaceVariantSummary)
                                        .copy(alpha = if (dark) 0.14f else 0.09f),
                                )
                                .padding(horizontal = 6.dp, vertical = 1.5.dp),
                        ) {
                            Text(
                                text = if (question.required) "必答" else "选填",
                                style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                                color = if (question.required) accent else colors.onSurfaceVariantSummary,
                            )
                        }
                    }
                    if (answeredCount > 0 && !isInvalid) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(accent.copy(alpha = if (dark) 0.20f else 0.13f))
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = if (question.kind == "multiple") "已选 $answeredCount 项" else "已选",
                                style = MiuixTheme.textStyles.footnote2.copy(
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = accent,
                            )
                        }
                    }
                }

                Text(
                    text = question.title,
                    style = MiuixTheme.textStyles.body1.copy(
                        fontSize = 15.5.sp,
                        lineHeight = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = colors.onSurface,
                )

                if (question.options.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        question.options.forEachIndexed { optIdx, option ->
                            val checked = option.id in draft.selected[question.id].orEmpty()
                            DecisionOption(
                                label = option.label,
                                description = option.description,
                                selected = checked,
                                enabled = enabled,
                                multiple = question.kind == "multiple",
                                badgeIndex = optIdx,
                            ) {
                                val current = draft.selected[question.id].orEmpty()
                                if (question.kind == "single") {
                                    draft.updateSelected(question.id, setOf(option.id))
                                    draft.setCustomEnabled(question.id, false)
                                } else if (checked) {
                                    draft.updateSelected(question.id, current - option.id)
                                } else if (current.size < question.maxSelections) {
                                    draft.updateSelected(question.id, current + option.id)
                                } else {
                                    runCatching { view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) }
                                    draft.limitHintQuestionId = question.id
                                }
                            }
                        }

                        if (question.allowOther && question.kind != "text") {
                            val expanded = question.id in draft.custom
                            DecisionOption(
                                label = "我自己填写",
                                description = "输入自定义方案或补充要求",
                                selected = expanded,
                                enabled = enabled,
                                multiple = question.kind == "multiple",
                                isCustomOption = true,
                            ) {
                                val nextExpanded = !expanded
                                draft.setCustomEnabled(question.id, nextExpanded)
                                if (nextExpanded && question.kind == "single") {
                                    draft.removeSelected(question.id)
                                }
                            }
                        }
                    }
                }

                if (draft.limitHintQuestionId == question.id) {
                    Text(
                        text = "最多选择 ${question.maxSelections} 项，请先取消一项再选",
                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                        color = colors.error,
                    )
                }

                if (question.kind == "text") {
                    TextField(
                        value = draft.texts[question.id].orEmpty(),
                        onValueChange = { draft.updateText(question.id, it.take(question.maxLength)) },
                        enabled = enabled,
                        label = "请输入你的回答…",
                        useLabelAsPlaceholder = true,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (question.allowOther) {
                    val expanded = question.options.isEmpty() || question.id in draft.custom
                    LaunchedEffect(expanded) {
                        if (expanded && question.options.isNotEmpty()) {
                            runCatching {
                                customBringIntoView.bringIntoView()
                                customFocus.requestFocus()
                            }
                        }
                    }
                    AnimatedVisibility(
                        visible = expanded,
                        enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                        exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
                    ) {
                        TextField(
                            value = draft.others[question.id].orEmpty(),
                            onValueChange = { draft.updateOther(question.id, it.take(question.maxLength)) },
                            enabled = enabled,
                            label = "输入你的具体方案或补充说明…",
                            useLabelAsPlaceholder = true,
                            maxLines = 4,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 2.dp)
                                .bringIntoViewRequester(customBringIntoView)
                                .focusRequester(customFocus),
                        )
                    }
                }

                if (isInvalid) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = colors.error,
                        )
                        Text(
                            text = if (question.id in draft.custom && draft.others[question.id].isNullOrBlank()) {
                                "请填写自定义说明，或取消勾选「我自己填写」"
                            } else {
                                "请完成这道必答题"
                            },
                            style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                            color = colors.error,
                        )
                    }
                }
            }
        }
    }
}

/** Answers are kept under stable IDs; labels are never used as identifiers or approval evidence. */
@Composable
internal fun StructuredUserInputCard(
    part: UserInputPart,
    onSubmit: (String) -> Unit,
    enabled: Boolean = true,
    onLater: (() -> Unit)? = null,
    onCancel: (() -> Unit)? = null,
) {
    val draft = rememberStructuredUserInputDraft(part.requestId)
    val colors = MiuixTheme.colorScheme

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        StructuredUserInputBody(part = part, draft = draft, enabled = enabled)

        draft.error?.let { errText ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(smoothShape(12.dp))
                    .background(colors.error.copy(alpha = 0.12f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = errText,
                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                    color = colors.error,
                )
            }
        }

        DecisionFooter(
            onLater = onLater,
            enableSubmit = enabled,
            enabled = enabled,
            onCancel = onCancel,
            onSubmit = { draft.buildPayload(part)?.let(onSubmit) },
        )
    }
}

@Composable
internal fun DecisionOption(
    label: String,
    description: String = "",
    selected: Boolean,
    enabled: Boolean,
    multiple: Boolean = false,
    badgeIndex: Int = -1,
    isCustomOption: Boolean = false,
    onSelect: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val dark = scheme.surface.luminance() < 0.42f
    val accent = scheme.primary
    val appearance = LocalAppearanceSettings.current
    val cornerScale = appearance.buttonCornerScale.coerceIn(0.4f, 1.6f)
    val cardRadius = (14f * cornerScale).coerceIn(8f, 22f).dp
    val cardShape = remember(cardRadius) { smoothShape(cardRadius) }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()

    val cardFill by animateColorAsState(
        targetValue = when {
            selected -> accent.copy(alpha = if (dark) 0.18f else 0.11f)
            pressed && enabled -> scheme.onSurface.copy(alpha = if (dark) 0.10f else 0.06f)
            else -> tokens.surface.card.copy(alpha = if (dark) 0.65f else 0.88f)
        },
        animationSpec = tween(150),
        label = "decision-card-fill",
    )
    val cardBorder by animateColorAsState(
        targetValue = when {
            selected -> accent.copy(alpha = if (dark) 0.72f else 0.58f)
            else -> tokens.border.hairlineColor
        },
        animationSpec = tween(150),
        label = "decision-card-border",
    )
    val indicatorShape = if (multiple) smoothShape(6.dp) else CircleShape
    val indicatorFill by animateColorAsState(
        targetValue = if (selected) accent else Color.Transparent,
        animationSpec = tween(150),
        label = "decision-ind-fill",
    )
    val indicatorBorder by animateColorAsState(
        targetValue = if (selected) accent else scheme.onSurfaceVariantSummary.copy(alpha = 0.48f),
        animationSpec = tween(150),
        label = "decision-ind-border",
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .semantics {
                this.selected = selected
                role = if (multiple) Role.Checkbox else Role.RadioButton
            }
            .nexoPressScale(interaction, enabled = enabled, pressedScale = 0.975f, label = "decision-opt-$label")
            .clip(cardShape)
            .background(cardFill, cardShape)
            .border(
                width = if (selected) 1.dp else tokens.border.hairlineWidth,
                color = cardBorder,
                shape = cardShape,
            )
            .clickable(
                interactionSource = interaction,
                indication = nexoRippleIndication(),
                enabled = enabled,
                onClick = onSelect,
            )
            .padding(horizontal = 13.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(indicatorShape)
                .background(indicatorFill, indicatorShape)
                .then(
                    if (!selected) Modifier.border(1.5.dp, indicatorBorder, indicatorShape)
                    else Modifier,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                if (multiple) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = tokens.onAccent,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(tokens.onAccent),
                    )
                }
            } else if (isCustomOption) {
                Icon(
                    imageVector = Icons.Rounded.EditNote,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = scheme.onSurfaceVariantSummary,
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!isCustomOption && badgeIndex in 0..25) {
                    Text(
                        text = "${'A' + badgeIndex}.",
                        style = MiuixTheme.textStyles.footnote1.copy(
                            fontWeight = FontWeight.Bold,
                            lineHeight = 20.sp,
                        ),
                        color = if (selected) accent else scheme.onSurfaceVariantSummary,
                    )
                }
                Text(
                    text = label,
                    style = MiuixTheme.textStyles.body2.copy(
                        fontSize = 14.5.sp,
                        lineHeight = 20.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = if (selected) accent else scheme.onSurface,
                )
            }
            if (description.isNotBlank()) {
                Text(
                    text = description,
                    style = MiuixTheme.textStyles.footnote2.copy(
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    ),
                    color = scheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
internal fun DecisionFooter(
    onLater: (() -> Unit)?,
    enableSubmit: Boolean,
    enabled: Boolean,
    onSubmit: () -> Unit,
    onCancel: (() -> Unit)? = null,
    submitLabel: String = "确认并继续",
) {
    val secondary = buildList {
        onLater?.let { add(NexoDialogActionSpec(text = "稍后回答", onClick = it, enabled = enabled)) }
        onCancel?.let { add(NexoDialogActionSpec(text = "放弃提问", onClick = it, enabled = enabled)) }
    }
    if (secondary.size >= 2) {
        NexoDialogActionStack(
            primary = NexoDialogActionSpec(
                text = submitLabel,
                onClick = onSubmit,
                enabled = enableSubmit,
                primary = true,
            ),
            secondaryPair = secondary,
        )
    } else {
        NexoEqualButtonRow(
            actions = secondary + NexoDialogActionSpec(
                text = submitLabel,
                onClick = onSubmit,
                enabled = enableSubmit,
                primary = true,
            ),
            buttonHeight = 46.dp,
        )
    }
}
