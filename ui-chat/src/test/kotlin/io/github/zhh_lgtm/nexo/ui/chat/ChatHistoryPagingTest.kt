package io.github.zhh_lgtm.nexo.ui.chat

import android.app.Application
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.unit.dp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ChatHistoryPagingTest {
    @Test
    fun actualUpwardScrollLoadsOnePageAndPreservesTheVisibleMessageOffset() {
        val controller = Robolectric.buildActivity(HistoryActivity::class.java).setup().visible()
        try {
            val activity = controller.get()
            activity.render()
            assertEquals(0, activity.loadRequests)
            val before = activity.readingPosition()
            val layout = activity.scrollState.layoutInfo
            assertEquals(52, layout.totalItemsCount)
            val types = layout.visibleItemsInfo.associate { it.key to it.contentType }
            assertEquals("visible keys: ${types.keys}", String::class, types["message-102"])
            assertEquals("visible keys: ${types.keys}", AgentTimelineEntry.WorkProcess::class, types["work-message-103"])

            activity.paging.scrollConnection.onPreScroll(Offset(0f, 10f), NestedScrollSource.UserInput)
            activity.render()
            assertEquals(1, activity.loadRequests)
            activity.completePage()
            repeat(3) { activity.render() }

            assertEquals(102, activity.scrollState.layoutInfo.totalItemsCount)
            assertEquals(before, activity.readingPosition())
            assertEquals(1, activity.loadRequests)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun streamingTailCanGrowWhileTheHistoryAnchorStaysAtItsPixelOffset() {
        val controller = Robolectric.buildActivity(HistoryActivity::class.java).setup().visible()
        try {
            val activity = controller.get()
            activity.render()
            // A reader is already viewing earlier messages as the first streaming token arrives.
            val before = activity.readingPosition()
            activity.readHistory()
            activity.streaming = true
            repeat(2) { activity.render() }
            assertEquals(before, activity.readingPosition())
            assertEquals(2, activity.scrollState.firstVisibleItemIndex)
            assertEquals(true, activity.renderedStreaming)
            activity.paging.scrollConnection.onPreScroll(Offset(0f, 10f), NestedScrollSource.UserInput)
            activity.render()
            assertEquals(1, activity.loadRequests)
            activity.completePage()
            repeat(3) { activity.render() }
            assertEquals(103, activity.scrollState.layoutInfo.totalItemsCount)
            assertEquals(before, activity.readingPosition())
            assertEquals(1, activity.loadRequests)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    class HistoryActivity : ComponentActivity() {
        var streaming by mutableStateOf(false)
        var renderedStreaming = false
            private set
        lateinit var scrollState: LazyListState
        internal lateinit var paging: ChatReadingPosition
        var loadRequests = 0
        private var startIndex by mutableStateOf(100)
        private var messages by mutableStateOf(messagesFrom(100))
        private val messageFields = object : ChatTimelineMessageFields<String> {
            override fun id(message: String): String = message
            override fun kind(message: String): ChatTimelineMessageKind =
                if (message == "message-103") ChatTimelineMessageKind.THINKING else ChatTimelineMessageKind.USER
            override fun isStreaming(message: String): Boolean = false
        }
        private var loadState by mutableStateOf(ConversationHistoryLoadState.Idle)
        private var keepBottomAnchored by mutableStateOf(true)
        private lateinit var view: ComposeView
        private val clock = BroadcastFrameClock()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + clock)
        private val recomposer = Recomposer(scope.coroutineContext)

        override fun onDestroy() {
            view.disposeComposition()
            recomposer.cancel()
            scope.cancel()
            super.onDestroy()
        }

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view = ComposeView(this)
            view.setParentCompositionContext(recomposer)
            setContentView(view)
            view.setContent {
                scrollState = rememberLazyListState(initialFirstVisibleItemIndex = 2, initialFirstVisibleItemScrollOffset = 12)
                val activeStream = streaming
                SideEffect { renderedStreaming = activeStream }
                val timeline = rememberChatTimeline(
                    messages = messages,
                    workGroups = emptyMap(),
                    fields = messageFields,
                    isStreaming = streaming,
                    completedReplyIds = null,
                ).projection.entries
                paging = rememberChatReadingPosition(
                    scrollState = scrollState,
                    entryCount = timeline.size,
                    indexOfEntry = { key -> timeline.indexOfFirst { it.key == key } },
                    messageStartIndex = startIndex,
                    messageCount = messages.size,
                    displayEarlier = true,
                    historyLoadState = loadState,
                    displayStreaming = streaming,
                    pageWhileStreaming = true,
                    editingMessage = false,
                    isTailRendering = streaming,
                    displayAnchored = keepBottomAnchored,
                    displayFollow = true,
                    initiallyScrollToBottom = false,
                    onBottomAnchorChanged = { keepBottomAnchored = it },
                    onLoadEarlierMessages = {
                        loadRequests += 1
                        loadState = ConversationHistoryLoadState.Loading
                    },
                    onHistoryViewportChanged = {},
                )
                ChatTimelineList(
                    entries = timeline,
                    scrollState = scrollState,
                    scrollConnection = paging.scrollConnection,
                    topPadding = 16.dp,
                    bottomInset = 40.dp,
                    historyBoundary = { Spacer(Modifier.height(48.dp)) },
                    messageItem = { _, modifier -> Spacer(modifier.fillMaxWidth().height(48.dp)) },
                    workProcessItem = { _, modifier -> Spacer(modifier.fillMaxWidth().height(48.dp)) },
                )
            }
        }

        fun readHistory() {
            keepBottomAnchored = false
        }

        fun completePage() {
            startIndex -= 50
            messages = messagesFrom(startIndex) + if (streaming) listOf("new-stream-tail") else emptyList()
            loadState = ConversationHistoryLoadState.Idle
        }

        fun readingPosition(): Pair<Any, Int> = scrollState.layoutInfo.visibleItemsInfo.first {
            it.key != ChatHistoryBoundaryKey && it.key != ChatBottomSentinelKey
        }.let { it.key to it.offset }

        fun render() {
            // Robolectric resets the main queue between tests. Dispatch writes made outside composition.
            Snapshot.sendApplyNotifications()
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            clock.sendFrame(android.os.SystemClock.uptimeMillis() * 1_000_000L)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 320, 640)
            (view.getChildAt(0) as ViewRootForTest).measureAndLayoutForTest()
            Snapshot.sendApplyNotifications()
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        }

        private fun messagesFrom(start: Int): List<String> = (start until 150).map { "message-$it" }
    }
}
