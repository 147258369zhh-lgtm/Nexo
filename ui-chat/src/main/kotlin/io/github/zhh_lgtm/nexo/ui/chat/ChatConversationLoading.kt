package io.github.zhh_lgtm.nexo.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Owns selection and paging on the supplied UI scope. The host serializes history edits with the same lock. */
class ChatConversationLoading<Source : Any, Page : Any, Window : Any>(
    private val scope: CoroutineScope,
    private val contentLock: Mutex,
    private val pages: PageHost<Source, Page, Window>,
    private val onSelectionError: (Exception) -> Unit,
    private val onPageError: (Exception) -> Unit,
) {
    enum class Direction { Earlier, Latest }

    interface PageHost<Source : Any, Page : Any, Window : Any> {
        fun capture(conversationId: String): Source?
        suspend fun flushChanges(): Boolean
        suspend fun readPage(conversationId: String, source: Source, direction: Direction): Page
        suspend fun prependWhileStreaming(conversationId: String, source: Source, page: Page, isCurrent: () -> Boolean)
        fun stillMatches(conversationId: String, source: Source): Boolean
        suspend fun prepareWindow(conversationId: String, source: Source, page: Page, direction: Direction): Window
        suspend fun adoptWindow(conversationId: String, source: Source, window: Window, isCurrent: () -> Boolean): Boolean
        fun showWindow(conversationId: String, window: Window)
    }

    private var selectionJob: Job? = null
    private var selectionVersion = 0L
    private var pageJob: Job? = null
    private var pageVersion = 0L
    private var pageDirection: Direction? = null

    var isLoadingConversation by mutableStateOf(false)
        private set
    var conversationLoadFailed by mutableStateOf(false)
        private set
    var historyLoadState by mutableStateOf(ConversationHistoryLoadState.Idle)
        private set

    fun select(
        alreadyLoaded: Boolean,
        showSelection: () -> Unit,
        onSelected: () -> Unit,
        load: suspend () -> Boolean,
        onReady: () -> Unit,
    ) {
        val version = invalidateSelection()
        showSelection()
        conversationLoadFailed = false
        isLoadingConversation = !alreadyLoaded
        onSelected()
        selectionJob = scope.launch {
            try {
                if (!load()) {
                    if (selectionVersion == version) conversationLoadFailed = true
                } else if (selectionVersion == version) {
                    onReady()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onSelectionError(failure)
                if (selectionVersion == version) conversationLoadFailed = true
            } finally {
                if (selectionVersion == version) isLoadingConversation = false
            }
        }
    }

    fun clearSelection() {
        invalidateSelection()
        isLoadingConversation = false
        conversationLoadFailed = false
    }

    private fun invalidateSelection(): Long {
        val version = ++selectionVersion
        cancelPage()
        selectionJob?.cancel()
        return version
    }

    fun leftLatestViewport() {
        if (pageDirection == Direction.Latest) cancelPage()
    }

    fun requestPage(
        conversationId: String?,
        direction: Direction,
        loaded: Boolean,
        hasEarlier: Boolean,
        streaming: Boolean,
        editing: Boolean,
    ) {
        if (conversationId == null || pageJob?.isActive == true || !loaded || editing ||
            (streaming && direction == Direction.Latest) ||
            (direction == Direction.Earlier && !hasEarlier)
        ) return
        val version = ++pageVersion
        pageDirection = direction
        historyLoadState = ConversationHistoryLoadState.Loading
        fun isCurrent() = pageVersion == version
        pageJob = scope.launch {
            try {
                if (streaming) {
                    // Read only the committed prefix. A flush/adopt would race incoming tokens.
                    val source = pages.capture(conversationId) ?: return@launch
                    val page = pages.readPage(conversationId, source, direction)
                    if (isCurrent()) pages.prependWhileStreaming(conversationId, source, page, ::isCurrent)
                    return@launch
                }
                contentLock.withLock {
                    // Save the current window before reading or releasing an older page.
                    val source = pages.capture(conversationId) ?: return@withLock
                    check(pages.flushChanges()) { "Conversation persistence failed" }
                    if (!isCurrent()) return@withLock
                    val page = pages.readPage(conversationId, source, direction)
                    fun canPublish() = isCurrent() && pages.stillMatches(conversationId, source)
                    if (!canPublish()) return@withLock
                    val window = pages.prepareWindow(conversationId, source, page, direction)
                    if (!pages.adoptWindow(conversationId, source, window, ::canPublish)) return@withLock
                    if (canPublish()) pages.showWindow(conversationId, window)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onPageError(failure)
                if (isCurrent() && direction == Direction.Earlier) historyLoadState = ConversationHistoryLoadState.Failed
            } finally {
                if (isCurrent()) {
                    pageDirection = null
                    if (historyLoadState == ConversationHistoryLoadState.Loading) {
                        historyLoadState = ConversationHistoryLoadState.Idle
                    }
                }
            }
        }
    }

    private fun cancelPage() {
        pageVersion += 1
        pageDirection = null
        pageJob?.cancel()
        pageJob = null
        historyLoadState = ConversationHistoryLoadState.Idle
    }
}
