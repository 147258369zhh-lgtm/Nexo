package io.github.mangi.nexo.ui.screens.control

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.runtime.RunInputPhase
import io.github.mangi.nexo.agent.runtime.RunInputRequest
import io.github.mangi.nexo.agent.runtime.RunUserInput
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.DecisionFooter
import io.github.mangi.nexo.ui.components.DecisionOption
import io.github.mangi.nexo.ui.components.NexoGlassPopupSurface
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoPetAvatarBadge
import io.github.mangi.nexo.ui.components.NexoPetMood
import io.github.mangi.nexo.ui.components.NexoPetPreferencesBridge
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextField
import io.github.mangi.nexo.ui.components.NexoTextButton
import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.zhh_lgtm.nexo.ui.foundation.NexoFloatingDialog
import io.github.zhh_lgtm.nexo.ui.foundation.NexoDialogKind
import io.github.mangi.nexo.ui.components.StructuredUserInputBody
import io.github.mangi.nexo.ui.components.nexoPressScale
import io.github.mangi.nexo.ui.components.rememberStructuredUserInputDraft
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.run.input.RunInputForms
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class SubmittedInput(val scope: String, val run: String, val id: String, val title: String, val summary: String)

internal class RunInputDockState {
    var preferredInputId by mutableStateOf<String?>(null)
    val minimized = mutableStateMapOf<String, Boolean>()
    val fieldKeys = mutableMapOf<String, String>()
    // Retain confirmed answers only while this app host lives, outside saved instance state.
    val submitted = mutableStateListOf<SubmittedInput>()

    fun accepted(request: RunInputRequest, answer: String) {
        val scope = request.conversationId ?: return
        if (request.source in meetingSources) return
        val part = request.part
        val title = part.question.ifBlank { part.questions.firstOrNull()?.title.orEmpty() }
        val summary = if (part.questions.isEmpty()) answer else try {
            RunInputForms.summary(part.questions, RunInputForms.answer(part.questions, answer))
        } catch (failure: Exception) {
            android.util.Log.w("NexoRunInput", "Unable to format accepted answer", failure)
            "已提交回答"
        }
        submitted.removeAll { it.scope == scope && it.run == request.runId && it.id == part.requestId }
        if (submitted.size >= 32) submitted.removeAt(0)
        submitted.add(SubmittedInput(scope, request.runId, part.requestId, title, summary.take(1000)))
    }
}

internal val LocalRunInputChatId = staticCompositionLocalOf<String?> { null }
internal val LocalRunInputDock = staticCompositionLocalOf<RunInputDockState?> { null }
private val meetingSources = setOf(RunSource.MEETING_HOST, RunSource.MEETING_PARTICIPANT)

private fun RunInputRequest.matches(id: String?, meeting: Boolean): Boolean = id != null &&
    if (meeting) source in meetingSources && targetId == id else source !in meetingSources && conversationId == id

@Composable
private fun rememberRemainingSeconds(deadlineAtMillis: Long?): Long? {
    if (deadlineAtMillis == null || deadlineAtMillis <= 0L) return null
    fun secondsLeft() = ((deadlineAtMillis - System.currentTimeMillis()).coerceAtLeast(0L) + 999L) / 1000L
    var remaining by remember(deadlineAtMillis) { mutableLongStateOf(secondsLeft()) }
    LaunchedEffect(deadlineAtMillis) {
        while (true) {
            val left = secondsLeft()
            remaining = left
            if (left <= 0L) break
            delay(1000L)
        }
    }
    return remaining
}

private fun formatCountdown(seconds: Long): String {
    val mins = seconds / 60L
    val secs = seconds % 60L
    return if (mins > 0L) "${mins}:${secs.toString().padStart(2, '0')}" else "${secs}s"
}

@Composable
internal fun PendingRunDecisionChip(subjectId: String?, meeting: Boolean = false) {
    PendingApprovalInboxBanner(subjectId = subjectId)
    val dock = LocalRunInputDock.current ?: return
    val minimized by RunUserInput.minimized.collectAsStateWithLifecycle()
    val pending by RunUserInput.pending.collectAsStateWithLifecycle()
    val matching = pending.filter { it.matches(subjectId, meeting) }
    val request = matching.firstOrNull { it.part.requestId in minimized } ?: return
    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val rawQuestion = request.part.question.ifBlank {
        request.part.questions.firstOrNull()?.title.orEmpty()
    }
    val question = rawQuestion.replace(Regex("\\s+"), " ").take(48)
    val remaining = rememberRemainingSeconds(request.part.deadlineAtMillis)
    val questionCount = request.part.questions.size.coerceAtLeast(1)
    val interaction = remember { MutableInteractionSource() }

    NexoGlassPopupSurface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.97f, label = "pending-decision-chip")
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = {
                    dock.minimized.remove(request.part.requestId)
                    RunUserInput.expand(request.part.requestId)
                },
            ),
        cornerRadius = 20.dp,
        contentPadding = PaddingValues(horizontal = 13.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (NexoPetPreferencesBridge.current().showInDialogs) {
                NexoPetAvatarBadge(
                    mood = NexoPetMood.LISTENING,
                    size = 40.dp,
                    contentDescription = null,
                    accentOverride = accent,
                )
            } else {
                NexoIconTile(
                    icon = NexoIcons.AutoAwesome,
                    tone = NexoIconTone.AUTOMATION,
                    accentColor = accent,
                    size = 34.dp,
                    glyphSize = 18.dp,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    NexoSingleLineText(
                        modifier = Modifier.weight(1f, fill = false),
                        text = if (questionCount > 1) "待你回答 · 共 $questionCount 题" else "待你回答",
                        color = accent,
                        style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.SemiBold),
                    )
                    if (remaining != null) {
                        Text(
                            text = formatCountdown(remaining),
                            style = MiuixTheme.textStyles.footnote2.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            color = if (remaining <= 60L) colors.error else colors.onSurfaceVariantSummary,
                        )
                    }
                }
                NexoSingleLineText(
                    text = question.ifBlank { "点击展开提问卡片并继续执行" },
                    color = colors.onSurface,
                    style = MiuixTheme.textStyles.body2,
                )
            }
            val context = LocalContext.current.applicationContext
            val scope = rememberCoroutineScope()
            val id = request.part.requestId
            var busy by remember(id) { mutableStateOf(false) }
            fun finish(skip: Boolean) {
                if (busy) return
                busy = true
                scope.launch {
                    try {
                        val accepted = withContext(Dispatchers.IO) {
                            if (request.recovered) RunUserInput.finishRecovered(
                                context, id, if (skip) RunInputPhase.DECLINED else RunInputPhase.CANCELLED,
                            ) else if (skip) RunUserInput.decline(id) else RunUserInput.cancel(id)
                        }
                        if (!accepted) NexoNotice.show(context, "请求已结束或已处理")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        NexoNotice.show(context, "处理失败，请重新打开提问")
                    } finally {
                        busy = false
                    }
                }
            }
            NexoTextButton("跳过", { finish(true) }, enabled = !busy, minWidth = 48.dp, minHeight = 28.dp)
            NexoTextButton("取消", { finish(false) }, enabled = !busy, minWidth = 48.dp, minHeight = 28.dp)
        }
    }
}

@Composable
internal fun RunUserInputHost(
    onRecoveredAnswer: suspend (RunInputRequest, String) -> Boolean = { _, _ -> false },
    conversationId: String? = null,
    meetingRoomId: String? = null,
    fields: SaveableStateHolder,
) {
    val context = LocalContext.current
    val pending by RunUserInput.pending.collectAsStateWithLifecycle()
    val approval by NexoAppControlConfirmation.pending.collectAsStateWithLifecycle()
    val dock = LocalRunInputDock.current ?: return
    val minimizedIds by RunUserInput.minimized.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeCount by remember { mutableIntStateOf(0) }
    // Recovered requests no longer have a live worker to remove them at their deadline.
    val nextDeadline = pending.asSequence().filter { it.recovered }
        .mapNotNull { it.part.deadlineAtMillis }.filter { it > 0L }.minOrNull()
    LaunchedEffect(nextDeadline) {
        if (nextDeadline != null) {
            delay((nextDeadline - System.currentTimeMillis()).coerceAtLeast(0L) + 1L)
            resumeCount++
        }
    }
    LaunchedEffect(conversationId, meetingRoomId, resumeCount) {
        if (conversationId != null || meetingRoomId != null || resumeCount > 0) {
            try {
                RunUserInput.restore(context.applicationContext)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w("NexoRunInput", "Unable to restore pending questions", failure)
            }
        }
    }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeCount++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(pending) {
        val live = pending.mapTo(hashSetOf()) { it.part.requestId }
        dock.fieldKeys.keys.filterNot(live::contains).toList().forEach { id ->
            dock.minimized.remove(id)
            dock.fieldKeys.remove(id)?.let(fields::removeState)
        }
    }
    val matchingRequests = pending.filter { it.matches(meetingRoomId ?: conversationId, meetingRoomId != null) }
    val activeRequest = matchingRequests.firstOrNull {
        it.part.requestId == dock.preferredInputId && it.part.requestId !in minimizedIds
    } ?: matchingRequests.firstOrNull { it.part.requestId !in minimizedIds } ?: matchingRequests.firstOrNull()
    val request = activeRequest ?: return
    val scope = rememberCoroutineScope()
    var busy by remember(request.part.requestId) { mutableStateOf(false) }
    var error by remember(request.part.requestId) { mutableStateOf<String?>(null) }
    val requestId = request.part.requestId
    val minimized = requestId in minimizedIds
    val later = {
        if (!busy) {
            dock.minimized[requestId] = true
            RunUserInput.minimize(requestId)
        }
    }
    val colors = MiuixTheme.colorScheme
    val tokens = LocalNexoThemeTokens.current
    val accent = colors.primary
    val remaining = rememberRemainingSeconds(request.part.deadlineAtMillis)

    fun resolve(answer: String? = null, declined: Boolean = false) {
        if (busy) return
        if (request.part.deadlineAtMillis?.let { it > 0L && System.currentTimeMillis() >= it } == true) {
            error = "此问题已过期，请重新提问"
            resumeCount++
            return
        }
        busy = true
        error = null
        scope.launch {
            try {
                val accepted = if (request.recovered) {
                    val resumed = if (answer == null) true else onRecoveredAnswer(request, answer)
                    resumed && withContext(Dispatchers.IO) {
                        RunUserInput.finishRecovered(
                            context.applicationContext,
                            request.part.requestId,
                            if (declined) RunInputPhase.DECLINED else if (answer == null) RunInputPhase.CANCELLED else RunInputPhase.ANSWERED,
                        )
                    }
                } else withContext(Dispatchers.IO) {
                    if (declined) RunUserInput.decline(request.part.requestId)
                    else if (answer == null) RunUserInput.cancel(request.part.requestId)
                    else RunUserInput.answer(request.part.requestId, answer)
                }
                if (!accepted) error = "请求已结束或回答无效"
                else if (answer != null) dock.accepted(request, answer)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "回答未提交，请核对任务状态"
            } finally {
                busy = false
            }
        }
    }

    val totalQuestions = request.part.questions.size.coerceAtLeast(1)
    val inboxOpen by io.github.mangi.nexo.application.approval.PendingApprovalInboxService.sheetOpen.collectAsStateWithLifecycle()
    val blocked = approval?.let { it.conversationId == null || it.conversationId == conversationId } == true
    val shouldShowSheet = !blocked && !inboxOpen && !minimized

    if (shouldShowSheet) NexoFloatingDialog(
        onDismissRequest = later,
        kind = NexoDialogKind.Question,
        cornerRadius = 18.dp,
        contentPadding = 16.dp,
    ) {
        val dark = colors.surface.luminance() < 0.42f
        val questionBlockShape = remember { smoothShape(16.dp) }
        val subtitle = when {
            request.recovered -> stringResource(R.string.run_input_recovered_notice)
            !request.actorId.isNullOrBlank() -> "来自 ${request.actorId} · 确认后将继续推进任务"
            else -> "确认你的偏好或补充说明，回答后将继续推进任务"
        }

        val fieldKey = "${request.conversationId}:${request.targetId}:${request.runId}:$requestId"
        dock.fieldKeys[requestId] = fieldKey
        fields.SaveableStateProvider(fieldKey) {
            val isStructured = request.part.questions.isNotEmpty()
            val structuredDraft = if (isStructured) rememberStructuredUserInputDraft(requestId) else null
            var picked by rememberSaveable(requestId) { mutableIntStateOf(-1) }
            var freeText by rememberSaveable(requestId) { mutableStateOf("") }
            val fallbackFocus = remember(requestId) { FocusRequester() }
            val options = request.part.options
            val fallbackCustom = request.part.allowFreeText && (options.isEmpty() || picked == options.size)
            val fallbackAnswer = if (fallbackCustom) freeText.trim() else options.getOrNull(picked).orEmpty()

            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 540.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Sticky header: stays pinned while scrolling multi-question forms
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 2.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(11.dp),
                    ) {
                        if (NexoPetPreferencesBridge.current().showInDialogs) {
                            val headerMood = if (isStructured || options.isNotEmpty()) {
                                NexoPetMood.APPROVAL
                            } else {
                                NexoPetMood.LISTENING
                            }
                            NexoPetAvatarBadge(
                                mood = headerMood,
                                size = 44.dp,
                                contentDescription = null,
                                accentOverride = accent,
                            )
                        } else {
                            NexoIconTile(
                                icon = NexoIcons.AutoAwesome,
                                tone = NexoIconTone.AUTOMATION,
                                accentColor = accent,
                                size = 40.dp,
                                glyphSize = 20.dp,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                NexoSingleLineText(
                                    text = "智能体向你提问",
                                    style = MiuixTheme.textStyles.title4.copy(
                                        fontSize = 17.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = colors.onSurface,
                                )
                                if (matchingRequests.size > 1) {
                                    NexoStatusPill(
                                        text = "1/${matchingRequests.size}",
                                        tone = NexoStatusTone.Neutral,
                                    )
                                }
                            }
                            Text(
                                text = subtitle,
                                style = MiuixTheme.textStyles.footnote2,
                                color = colors.onSurfaceVariantSummary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        NexoStatusPill(
                            text = when {
                                remaining != null -> formatCountdown(remaining)
                                totalQuestions > 1 -> "共 $totalQuestions 题"
                                else -> "待回答"
                            },
                            tone = when {
                                remaining != null && remaining <= 60L -> NexoStatusTone.Warning
                                else -> NexoStatusTone.Neutral
                            },
                        )
                        // Safe minimize button (collapses to chip without cancelling the agent's question)
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(colors.onSurface.copy(alpha = if (dark) 0.12f else 0.07f))
                                .clickable(enabled = !busy, onClickLabel = "收起到悬浮条", onClick = later),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = NexoIcons.KeyboardArrowDown,
                                contentDescription = "收起到悬浮条",
                                tint = colors.onSurfaceVariantSummary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    NexoHairlineDivider()
                }

                // Scrollable middle question area (shrinks smoothly when keyboard opens)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (isStructured && structuredDraft != null) {
                        StructuredUserInputBody(
                            part = request.part,
                            draft = structuredDraft,
                            enabled = !busy,
                        )
                    } else {
                        LaunchedEffect(fallbackCustom) {
                            if (fallbackCustom && options.isNotEmpty()) {
                                runCatching { fallbackFocus.requestFocus() }
                            }
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(questionBlockShape)
                                .background(tokens.surface.nestedWell, questionBlockShape)
                                .padding(horizontal = 14.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(11.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(smoothShape(8.dp))
                                        .background(accent.copy(alpha = if (dark) 0.20f else 0.13f))
                                        .padding(horizontal = 8.dp, vertical = 2.5.dp),
                                ) {
                                    Text(
                                        text = "提问",
                                        style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Bold),
                                        color = accent,
                                    )
                                }
                                Text(
                                    text = if (options.isEmpty()) "自由回答" else "单选决策",
                                    style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium),
                                    color = colors.onSurfaceVariantSummary,
                                )
                            }

                            Text(
                                text = request.part.question,
                                style = MiuixTheme.textStyles.body1.copy(
                                    fontSize = 15.5.sp,
                                    lineHeight = 22.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = colors.onSurface,
                            )

                            if (options.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    options.forEachIndexed { i, option ->
                                        DecisionOption(
                                            label = option,
                                            selected = picked == i,
                                            enabled = !busy,
                                            badgeIndex = i,
                                            onSelect = {
                                                picked = i
                                                error = null
                                            },
                                        )
                                    }
                                    if (request.part.allowFreeText) {
                                        DecisionOption(
                                            label = "我自己填写",
                                            description = "输入自定义要求或补充指示",
                                            selected = fallbackCustom,
                                            enabled = !busy,
                                            isCustomOption = true,
                                            onSelect = {
                                                picked = options.size
                                                error = null
                                            },
                                        )
                                    }
                                }
                            }

                            AnimatedVisibility(
                                visible = fallbackCustom,
                                enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                                exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
                            ) {
                                NexoTextField(
                                    value = freeText,
                                    onValueChange = {
                                        freeText = it.take(4_000)
                                        error = null
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 2.dp)
                                        .focusRequester(fallbackFocus),
                                    label = "输入你的具体要求或回答…",
                                    useLabelAsPlaceholder = true,
                                    enabled = !busy,
                                    maxLines = 4,
                                )
                            }
                        }
                    }
                }

                // Sticky footer: errors + actions always remain visible above the keyboard
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    NexoHairlineDivider()
                    val activeError = error ?: structuredDraft?.error
                    activeError?.let { errText ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(smoothShape(12.dp))
                                .background(colors.error.copy(alpha = if (dark) 0.16f else 0.10f))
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
                        onLater = later,
                        enableSubmit = !busy && remaining != 0L && (isStructured || fallbackAnswer.isNotBlank()),
                        enabled = !busy,
                        submitLabel = if (busy) "正在提交…" else "确认并继续",
                        onCancel = { resolve(answer = null, declined = true) },
                        onSubmit = {
                            if (isStructured && structuredDraft != null) {
                                structuredDraft.buildPayload(request.part)?.let { resolve(it) }
                            } else if (fallbackAnswer.isNotBlank()) {
                                resolve(fallbackAnswer)
                            }
                        },
                    )

                }
            }
        }
    }
}
