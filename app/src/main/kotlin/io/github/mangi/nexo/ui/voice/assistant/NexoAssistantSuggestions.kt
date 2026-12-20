package io.github.mangi.nexo.ui.voice.assistant

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.fork.tasks.ProactiveProposalCategory
import io.github.mangi.nexo.fork.tasks.ProactiveProposalRepository
import io.github.mangi.nexo.fork.tasks.ProactiveScreenshotWatcher
import io.github.mangi.nexo.ui.components.nexoPressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class AssistantSuggestionContext(
    val packageName: String? = null,
    val windowTitle: String? = null,
    val screenText: String? = null,
    val pendingProposalCategories: List<ProactiveProposalCategory> = emptyList(),
    val hasRecentScreenshot: Boolean = false,
)

internal data class AssistantSuggestionChip(
    val label: String,
    val prompt: String = label,
)

/**
 * Pure deterministic context-aware chip resolver.
 * Every chip label is guaranteed concise (<= 6 Chinese characters) with clean fallback.
 */
internal object AssistantSuggestionResolver {
    const val MAX_LABEL_LENGTH = 6

    private val fallbackChips = listOf(
        AssistantSuggestionChip("总结屏幕", "总结当前屏幕内容"),
        AssistantSuggestionChip("解释页面", "解释当前页面内容"),
        AssistantSuggestionChip("提取文字", "提取当前屏幕的关键文字"),
    )

    private val expressTextRegex = Regex("取件码|提货码|菜鸟|丰巢|驿站|快递柜")
    private val scheduleTextRegex = Regex("会议|日程|预约|提醒我|周[一二三四五六日天]|明天|后天|腾讯会议|飞书会议")
    private val shoppingTextRegex = Regex("加入购物车|领券|券后|到手价|拼单|商品详情|月销|评价")
    private val billTextRegex = Regex("账单|发票|实付|合计|扣款|续费|消费记录")

    private val shoppingPackages = setOf(
        "com.taobao.taobao", "com.tmall.wireless", "com.jingdong.app.mall",
        "com.xunmeng.pinduoduo", "com.xingin.xhs", "com.smzdm.client.android",
    )
    private val expressPackages = setOf(
        "com.cainiao.wireless", "com.sf.activity", "com.fcbox.hivebox",
    )
    private val travelPackages = setOf(
        "com.MobileTicket", "com.umetrip.android.msky.app", "com.feeyo.vz.pro.cdm",
        "ctrip.android.view", "com.Qunar", "com.autonavi.minimap",
    )
    private val readerOrBrowserPackages = setOf(
        "com.android.chrome", "com.heytap.browser", "com.quark.browser",
        "com.zhihu.android", "com.ss.android.article.news", "cn.wps.moffice_eng",
        "com.ss.android.lark", "com.alibaba.android.rimet", "notion.id",
    )
    private val chatPackages = setOf(
        "com.tencent.mm", "com.tencent.mobileqq", "org.telegram.messenger",
    )
    private val galleryPackages = setOf(
        "com.coloros.gallery3d", "com.oneplus.gallery", "com.google.android.apps.photos",
        "com.miui.gallery", "com.android.gallery3d",
    )

    fun resolve(
        context: AssistantSuggestionContext,
        maxChips: Int = 4,
    ): List<AssistantSuggestionChip> {
        val targetCount = maxChips.coerceIn(1, 6)
        val candidates = linkedMapOf<String, AssistantSuggestionChip>()

        fun add(label: String, prompt: String) {
            val safeLabel = label.trim().take(MAX_LABEL_LENGTH)
            if (safeLabel.isNotEmpty() && safeLabel !in candidates) {
                candidates[safeLabel] = AssistantSuggestionChip(safeLabel, prompt)
            }
        }

        // 1. Recent pending proactive proposals
        for (category in context.pendingProposalCategories) {
            when (category) {
                ProactiveProposalCategory.EXPRESS -> add("提取取件码", "查看并提取最近的取件码")
                ProactiveProposalCategory.TRAVEL -> add("查行程", "汇总即将出发的航班或车次信息")
                ProactiveProposalCategory.BILL -> add("核对账单", "核对最近的扣款和账单提醒")
                ProactiveProposalCategory.MEETING -> add("整理日程", "整理即将开始的会议和日程要点")
                ProactiveProposalCategory.DIGEST -> add("今日简报", "播报今天的主动简报和待办")
                ProactiveProposalCategory.SCREENSHOT -> add("提取文字", "提取最近截屏中的文字和关键信息")
                ProactiveProposalCategory.NOTEBOOK -> add("笔记待办", "处理笔记中提取的待办提醒")
                ProactiveProposalCategory.ROUTINE -> add("建自动任务", "把高频习惯整理为自动任务")
                ProactiveProposalCategory.COMMITMENT -> add("跟进待办", "跟进到期或临期的待办与承诺")
                ProactiveProposalCategory.STATUS_ALERT -> add("查任务异常", "查看并排查最近的后台任务异常")
                ProactiveProposalCategory.CHECK_IN -> add("今日轻聊", "一起梳理今天的重点安排或聊聊近况")
                ProactiveProposalCategory.PLUGIN -> Unit
            }
        }
        if (context.hasRecentScreenshot) {
            add("提取文字", "识别并提取刚刚截屏里的关键文字")
        }

        // 2. Visible screen text & window title cues
        val text = listOfNotNull(context.windowTitle, context.screenText)
            .joinToString(" ")
            .trim()
        if (text.isNotEmpty()) {
            if (expressTextRegex.containsMatchIn(text)) {
                add("提取取件码", "提取当前页面的取件码和驿站位置")
            }
            if (isForeignTextHeavy(text)) {
                add("翻译当前页", "将当前屏幕内容翻译为中文")
            }
            if (scheduleTextRegex.containsMatchIn(text)) {
                add("整理日程", "从当前页面提取时间地点并整理日程")
            }
            if (shoppingTextRegex.containsMatchIn(text)) {
                add("比价查券", "分析当前商品价格并整理对比要点")
            }
            if (billTextRegex.containsMatchIn(text)) {
                add("记一笔", "提取当前页面金额和商户信息用于记账")
            }
            if (text.length >= 160) {
                add("总结长文", "提炼当前页面的核心结论和要点")
            }
        }

        // 3. Foreground package context
        val pkg = context.packageName?.trim().orEmpty()
        when {
            pkg in shoppingPackages -> {
                add("比价查券", "分析当前商品价格并整理对比要点")
                add("提取重点", "提取商品关键参数和评价要点")
            }
            pkg in expressPackages -> {
                add("提取取件码", "提取当前页面里的取件码和物流状态")
            }
            pkg in travelPackages -> {
                add("查行程", "整理当前页面的行程时间与检票信息")
                add("整理日程", "将当前行程信息整理为日程提醒")
            }
            pkg in readerOrBrowserPackages -> {
                add("总结长文", "总结当前文章或网页的核心观点")
                add("翻译当前页", "翻译当前网页中的外文内容")
            }
            pkg in chatPackages -> {
                add("整理日程", "从当前对话提取待办和时间安排")
                add("提取重点", "总结当前聊天记录里的关键结论")
            }
            pkg in galleryPackages -> {
                add("提取文字", "识别并提取当前图片里的文字")
                add("记一笔", "识别票据金额并整理记账条目")
            }
        }

        // 4. Clean fallback when no context or fewer than 3 chips
        for (chip in fallbackChips) {
            if (candidates.size >= minOf(3, targetCount)) break
            add(chip.label, chip.prompt)
        }
        return candidates.values.take(targetCount)
    }

    private fun isForeignTextHeavy(text: String): Boolean {
        var latinOrKana = 0
        var cjk = 0
        for (ch in text) {
            when {
                ch in 'a'..'z' || ch in 'A'..'Z' -> latinOrKana++
                ch in '\u3040'..'\u30ff' || ch in '\uac00'..'\ud7af' -> latinOrKana++
                ch in '\u4e00'..'\u9fff' -> cjk++
            }
        }
        val total = latinOrKana + cjk
        return total >= 24 && latinOrKana * 4 >= total * 3
    }
}

private val suggestionEnterEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

@Composable
internal fun NexoAssistantSuggestions(
    onSuggestionClick: (String) -> Unit,
    colors: NexoVoicePanelColors,
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    screenContext: AssistantSuggestionContext? = null,
) {
    val context = LocalContext.current
    var liveContext by remember { mutableStateOf(screenContext ?: AssistantSuggestionContext()) }

    LaunchedEffect(visible, screenContext) {
        if (screenContext != null) {
            liveContext = screenContext
            return@LaunchedEffect
        }
        if (!visible) return@LaunchedEffect
        liveContext = withContext(Dispatchers.IO) {
            val app = context.applicationContext ?: context
            val client = runCatching { AgentAccessibilityBridge.client(app) }.getOrNull()
            val pkg = runCatching { client?.currentPackageName() }.getOrNull()
            val snippet = runCatching {
                client?.queryNodes(maxNodes = 24)
                    ?.mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }
                    ?.distinct()
                    ?.take(12)
                    ?.joinToString(" ")
                    ?.take(600)
            }.getOrNull()
            val pendingCategories = runCatching {
                ProactiveProposalRepository.forContext(app)
                    .listActive(limit = 6)
                    .map { it.parsedCategory() }
                    .distinct()
            }.getOrDefault(emptyList())
            AssistantSuggestionContext(
                packageName = pkg,
                screenText = snippet,
                pendingProposalCategories = pendingCategories,
                hasRecentScreenshot = ProactiveScreenshotWatcher.hasRecentScreenshotHint(),
            )
        }
    }

    val chips = remember(liveContext) { AssistantSuggestionResolver.resolve(liveContext) }

    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = EnterTransition.None,
        exit = shrinkVertically(
            shrinkTowards = Alignment.Bottom,
            animationSpec = tween(150, easing = FastOutSlowInEasing),
        ) + fadeOut(tween(110)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(modifier = Modifier.width(10.dp))
            chips.forEachIndexed { index, chip ->
                val progress = remember(chip.label) { Animatable(0f) }
                val opacity = remember(chip.label) { Animatable(0f) }
                LaunchedEffect(visible, chip.label) {
                    if (visible) {
                        progress.snapTo(0f)
                        opacity.snapTo(0f)
                        if (index > 0) delay(index * 40L)
                        coroutineScope {
                            launch {
                                progress.animateTo(
                                    targetValue = 1f,
                                    animationSpec = tween(220, easing = suggestionEnterEasing),
                                )
                            }
                            launch { opacity.animateTo(1f, tween(180, easing = FastOutSlowInEasing)) }
                        }
                    } else {
                        coroutineScope {
                            launch { progress.animateTo(0f, tween(110)) }
                            launch { opacity.animateTo(0f, tween(110)) }
                        }
                    }
                }
                val chipInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .nexoPressScale(chipInteraction, enabled = visible, pressedScale = 0.94f, label = "voice-suggest")
                        .graphicsLayer {
                            alpha = opacity.value
                            translationY = (1f - progress.value) * 6.dp.toPx()
                        }
                        .clip(CircleShape)
                        .background(colors.chipBackground)
                        .border(0.75.dp, colors.chipStroke, CircleShape)
                        .clickable(
                            interactionSource = chipInteraction,
                            indication = null,
                            enabled = visible,
                        ) { onSuggestionClick(chip.prompt) }
                        .padding(horizontal = 13.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    NexoSingleLineText(
                        text = chip.label,
                        color = colors.inputSecondary,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
        }
    }
}
