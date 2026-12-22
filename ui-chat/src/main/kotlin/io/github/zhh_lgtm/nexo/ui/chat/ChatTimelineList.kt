package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

class ChatTimelinePresentation<T : Any> internal constructor(
    val projection: ChatTimelineProjection<T>,
    val activeWorkProcessKey: String?,
    val finalResultMessageIds: Set<String>,
)

@Composable
fun <T : Any> rememberChatTimeline(
    messages: List<T>,
    workGroups: Map<String, String?>,
    fields: ChatTimelineMessageFields<T>,
    isStreaming: Boolean,
    completedReplyIds: Set<String>?,
): ChatTimelinePresentation<T> {
    // 上一版条目只用于复用比对，不参与组合观察。
    val previous = remember(fields) { arrayOfNulls<ChatTimelineProjection<T>>(1) }
    val projection = remember(messages, workGroups, fields) { projectChatTimeline(messages, workGroups, previous[0], fields) }
    SideEffect { previous[0] = projection }
    val activeKey = if (isStreaming) (projection.entries.lastOrNull() as? AgentTimelineEntry.WorkProcess<T>)?.key else null
    // 流式进行中的最后一条正文仍是中间步骤，收尾后才出现在整轮结果复制入口。
    val finalIds = completedReplyIds ?: remember(projection.structure, isStreaming) {
        resolveFinalResultMessageIds(messages, fields, isStreaming)
    }
    return remember(projection, activeKey, finalIds) { ChatTimelinePresentation(projection, activeKey, finalIds) }
}

/** Owns the shared chat list, item identity and layout. The host supplies only its item controls and scroll effects. */
@Composable
fun <T : Any> ChatTimelineList(
    entries: List<AgentTimelineEntry<T>>,
    scrollState: LazyListState,
    scrollConnection: NestedScrollConnection,
    topPadding: Dp,
    bottomInset: Dp,
    historyBoundary: (@Composable () -> Unit)?,
    messageItem: @Composable (T, Modifier) -> Unit,
    workProcessItem: @Composable (AgentTimelineEntry.WorkProcess<T>, Modifier) -> Unit,
    scrollEndFeedback: @Composable Modifier.() -> Modifier = { this },
    overscroll: @Composable Modifier.() -> Modifier = { this },
    entryFooter: @Composable (String?) -> Unit = {},
) {
    LazyColumn(
        state = scrollState,
        verticalArrangement = Arrangement.Top,
        modifier = Modifier.fillMaxSize()
            .scrollEndFeedback()
            .nestedScroll(scrollConnection)
            .overscroll(),
        contentPadding = PaddingValues(top = topPadding, bottom = bottomInset + 16.dp),
        overscrollEffect = null,
    ) {
        if (historyBoundary != null) {
            item(key = ChatHistoryBoundaryKey, contentType = ChatHistoryBoundaryKey) { historyBoundary() }
        }
        items(
            items = entries,
            key = { it.key },
            contentType = {
                when (it) {
                    is AgentTimelineEntry.Message -> it.message::class
                    is AgentTimelineEntry.WorkProcess -> AgentTimelineEntry.WorkProcess::class
                }
            },
        ) { entry ->
            val itemModifier = Modifier.animateItem(
                fadeInSpec = tween(durationMillis = 180),
                placementSpec = null,
                // 被编辑、删除或重新生成的旧消息要立即退出，避免与新流式消息重叠。
                fadeOutSpec = null,
            )
            when (entry) {
                is AgentTimelineEntry.Message -> messageItem(entry.message, itemModifier)
                is AgentTimelineEntry.WorkProcess -> workProcessItem(entry, itemModifier)
            }
            entryFooter(entry.key)
        }
        item(key = ChatBottomSentinelKey, contentType = ChatBottomSentinelKey) {
            if (entries.isEmpty()) entryFooter(null)
            Spacer(Modifier.fillMaxWidth().height(1.dp))
        }
    }
}
