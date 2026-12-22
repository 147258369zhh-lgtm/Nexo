package io.github.mangi.nexo.ui.screens.browser

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import io.github.zhh_lgtm.nexo.ui.foundation.NexoNotice
import io.github.mangi.nexo.agent.browser.BrowserBookmarksStore
import io.github.mangi.nexo.agent.browser.BrowserSearchEnginePrefs
import io.github.mangi.nexo.agent.browser.BrowserSearchEngine
import io.github.mangi.nexo.agent.browser.BrowserBookmark
import io.github.mangi.nexo.agent.browser.BrowserFeaturePrefs
import io.github.mangi.nexo.agent.browser.resolveBrowserAddress
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import io.github.mangi.nexo.agent.browser.BrowserAdBlockPolicy
import io.github.mangi.nexo.agent.browser.BrowserHitTarget
import io.github.mangi.nexo.agent.browser.BrowserUserEnhancements
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseRepository
import io.github.mangi.nexo.appBrowserSessions
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.ui.app.LocalNexoDesignTokens
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.components.nexoGlassSurface
import io.github.mangi.nexo.ui.components.nexoPageAtmosphere
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.screens.tasks.launchProactiveChatPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class BrowserReaderContent(
    val title: String,
    val url: String,
    val markdown: String,
)

/** 挂载会话原有的 WebView，页面自身持有地址栏、原生起始页、阅读/剪藏工具栏及系统栏 Insets。 */
@Composable
internal fun AgentBrowserScreen(
    session: AgentBrowserSession,
    onBack: () -> Unit,
    onScanQr: () -> Unit = {},
    modifier: Modifier = Modifier,
    manualTakeover: Boolean = false,
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val noExternalAppMessage = stringResource(R.string.browser_no_external_app)
    val snapshot by session.snapshots.collectAsStateWithLifecycle()
    val addressFocusRequester = remember { FocusRequester() }

    var address by remember(session) { mutableStateOf(TextFieldValue("")) }
    var addressFocused by remember(session) { mutableStateOf(false) }
    var actionPending by remember(session) { mutableStateOf(false) }
    var searchEngine by remember(context) { mutableStateOf(BrowserSearchEnginePrefs.load(context)) }
    var adBlockEnabled by remember(context) {
        val initial = BrowserFeaturePrefs.isAdBlockEnabled(context)
        BrowserAdBlockPolicy.enabled = initial
        mutableStateOf(initial)
    }
    var darkWebEnabled by remember(context) { mutableStateOf(BrowserFeaturePrefs.isDarkWebEnabled(context)) }
    val library by BrowserBookmarksStore.state.collectAsStateWithLifecycle()

    var showSearchEngineDialog by remember { mutableStateOf(false) }
    var showPageInfoDialog by remember { mutableStateOf(false) }
    var showDebugTelemetry by remember(session) { mutableStateOf(false) }
    var showClearDataDialog by remember { mutableStateOf(false) }
    var showBookmarksDialog by remember { mutableStateOf(false) }
    var showAddBookmarkDialog by remember { mutableStateOf(false) }
    var addBookmarkTitle by remember { mutableStateOf("") }
    var addBookmarkUrl by remember { mutableStateOf("https://") }
    var editingBookmark by remember { mutableStateOf<BrowserBookmark?>(null) }
    var editBookmarkTitle by remember { mutableStateOf("") }
    var editBookmarkUrl by remember { mutableStateOf("") }

    var showFindBar by remember(session) { mutableStateOf(false) }
    var findQuery by remember(session) { mutableStateOf("") }
    var findActiveMatch by remember(session) { mutableIntStateOf(0) }
    var findTotalMatches by remember(session) { mutableIntStateOf(0) }
    var readerContent by remember(session) { mutableStateOf<BrowserReaderContent?>(null) }
    var longPressTarget by remember(session) { mutableStateOf<BrowserHitTarget?>(null) }
    var showTabsDialog by remember { mutableStateOf(false) }
    var showMoreDialog by remember { mutableStateOf(false) }

    suspend fun libraryAction(notify: Boolean = true, action: suspend () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AndroidAgentLogger.warn("Browser library operation failed: type=${failure.safeLogType()}")
            if (notify) NexoNotice.show(context, R.string.browser_user_action_failed, NexoNotice.SHORT)
        }
    }

    LaunchedEffect(context) {
        libraryAction(notify = false) { BrowserBookmarksStore.load(context) }
    }

    // 编辑期间不覆盖用户输入；非编辑态仅显示域名，进入编辑时还原完整地址。
    LaunchedEffect(addressFocused) {
        if (addressFocused) {
            address = TextFieldValue(snapshot.displayUrl, TextRange(0, snapshot.displayUrl.length))
        }
    }
    LaunchedEffect(snapshot.displayUrl, snapshot.host, snapshot.activeTabId, addressFocused) {
        if (!addressFocused) address = TextFieldValue(snapshot.host.ifBlank { snapshot.displayUrl })
    }
    LaunchedEffect(snapshot.error) {
        snapshot.error?.let { NexoNotice.show(context, it, NexoNotice.SHORT) }
    }

    val isHttpPage = snapshot.url.startsWith("http://") || snapshot.url.startsWith("https://")
    LaunchedEffect(session, snapshot.activeTabId, snapshot.url, snapshot.hasCommittedPage, snapshot.isLoading, darkWebEnabled) {
        if (isHttpPage) {
            BrowserUserEnhancements.applyDarkWebMode(session, darkWebEnabled)
            BrowserUserEnhancements.attachLongPressListener(session) { longPressTarget = it }
        }
    }

    LaunchedEffect(session, snapshot.url, snapshot.title, snapshot.hasCommittedPage, snapshot.isLoading) {
        if (isHttpPage && snapshot.hasCommittedPage && !snapshot.isLoading) {
            val visit = snapshot
            libraryAction(notify = false) {
                BrowserBookmarksStore.recordHistory(context, visit.url, visit.title)
            }
        }
    }

    fun editLibrary(action: suspend () -> Unit) {
        scope.launch { libraryAction(action = action) }
    }

    fun launchBrowserAction(action: () -> Unit) {
        if (actionPending) return
        actionPending = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warn("Browser user action failed: type=${failure.safeLogType()}")
                NexoNotice.show(context, R.string.browser_user_action_failed, NexoNotice.SHORT)
            } finally {
                actionPending = false
            }
        }
    }

    fun openTarget(target: String) {
        if (target.isBlank()) return
        focusManager.clearFocus()
        keyboard?.hide()
        if (showFindBar) {
            showFindBar = false
            findQuery = ""
            BrowserUserEnhancements.clearFindInPage(session)
        }
        val result = session.loadUrlFromUser(context.applicationContext, target)
        val parsed = runCatching { JSONObject(result.content) }.getOrNull()
        if (parsed != null && !parsed.optBoolean("ok", false)) {
            val message = parsed.optString("message").ifBlank { context.getString(R.string.browser_user_action_failed) }
            NexoNotice.show(context, message, NexoNotice.SHORT)
        }
    }

    fun openResolvedUrl(rawTarget: String) {
        resolveBrowserAddress(rawTarget, searchEngine)?.let(::openTarget)
    }

    fun navigate() {
        val input = address.text.trim()
        val target = if (input.isNotBlank() && input == snapshot.displayUrl) {
            snapshot.url
        } else {
            resolveBrowserAddress(input, searchEngine) ?: return
        }
        openTarget(target)
    }

    fun clipCurrentPage(providedTitle: String? = null, providedMarkdown: String? = null) {
        val currentUrl = snapshot.url
        if (!currentUrl.startsWith("http://") && !currentUrl.startsWith("https://")) {
            NexoNotice.show(context, "当前无可剪藏网页", NexoNotice.SHORT)
            return
        }
        val doClip: (String, String) -> Unit = { title, md ->
            NexoNotice.show(context, "正在剪藏到本地知识库…", NexoNotice.SHORT)
            scope.launch {
                val res = KnowledgeBaseRepository.clipWebPage(
                    context = context,
                    url = currentUrl,
                    title = title.ifBlank { snapshot.title },
                    markdown = md.takeIf(String::isNotBlank),
                )
                val msg = res.fold(
                    onSuccess = { "已剪藏到知识库：${it.title}" },
                    onFailure = { "剪藏失败：${it.message ?: "请稍后重试"}" },
                )
                NexoNotice.show(context, msg, NexoNotice.LONG)
            }
        }
        if (!providedMarkdown.isNullOrBlank()) {
            doClip(providedTitle.orEmpty(), providedMarkdown)
        } else {
            BrowserUserEnhancements.extractReadableMarkdown(session) { extractedTitle, extractedMd ->
                doClip(extractedTitle, extractedMd)
            }
        }
    }

    fun askNexoAboutCurrentPage(providedTitle: String? = null, providedMarkdown: String? = null) {
        val currentUrl = snapshot.url
        if (!currentUrl.startsWith("http://") && !currentUrl.startsWith("https://")) return
        val dispatch: (String, String) -> Unit = { title, md ->
            val cleanTitle = title.ifBlank { snapshot.title }.ifBlank { currentUrl }
            val excerpt = md.trim().take(3_200)
            val prompt = buildString {
                appendLine("请帮我阅读并总结当前浏览的网页要点：")
                appendLine("标题：$cleanTitle")
                appendLine("链接：$currentUrl")
                if (excerpt.isNotEmpty()) {
                    appendLine()
                    appendLine("网页正文摘录：")
                    append(excerpt)
                }
            }
            launchProactiveChatPrompt(context, prompt, attachmentUri = null)
        }
        if (!providedMarkdown.isNullOrBlank()) {
            dispatch(providedTitle.orEmpty(), providedMarkdown)
        } else {
            BrowserUserEnhancements.extractReadableMarkdown(session) { extractedTitle, extractedMd ->
                dispatch(extractedTitle, extractedMd)
            }
        }
    }

    fun openReaderMode() {
        val currentUrl = snapshot.url
        if (!currentUrl.startsWith("http://") && !currentUrl.startsWith("https://")) return
        BrowserUserEnhancements.extractReadableMarkdown(session) { title, markdown ->
            readerContent = BrowserReaderContent(
                title = title.ifBlank { snapshot.title.ifBlank { "阅读模式" } },
                url = currentUrl,
                markdown = markdown,
            )
        }
    }

    val showStartPage = !isHttpPage && !snapshot.isLoading && snapshot.error.isNullOrBlank()
    val suggestions = remember(address.text, addressFocused, library) {
        if (addressFocused && address.text.isNotBlank()) {
            BrowserBookmarksStore.suggest(address.text, library)
        } else {
            emptyList()
        }
    }
    val currentBookmarked = remember(library, snapshot.url) {
        BrowserBookmarksStore.isBookmarked(library, snapshot.url)
    }

    BackHandler(enabled = showFindBar || snapshot.canGoBack) {
        if (showFindBar) {
            showFindBar = false
            findQuery = ""
            BrowserUserEnhancements.clearFindInPage(session)
        } else {
            session.goBackFromUser()
        }
    }

    val browserGlass = LocalNexoDesignTokens.current.skin.isGlass
    Column(
        modifier = modifier
            .fillMaxSize()
            .then(if (browserGlass) Modifier.nexoPageAtmosphere() else Modifier.background(MiuixTheme.colorScheme.background))
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .imePadding()
            .navigationBarsPadding(),
    ) {
        if (showStartPage) {
            // Minimalist Start Page top bar: Back to chat · Spacer · Tabs [N] · More (...)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = NexoIcons.MirroredArrowBack,
                        contentDescription = stringResource(R.string.action_back),
                        tint = MiuixTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .clickable { showTabsDialog = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .background(
                                MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f),
                                smoothShape(6.dp),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = snapshot.tabs.size.coerceAtLeast(1).toString(),
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .clickable { showMoreDialog = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = NexoIcons.MoreHoriz,
                        contentDescription = "更多功能",
                        tint = MiuixTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        } else {
            io.github.zhh_lgtm.nexo.ui.browser.MinimalBrowserTopBar(
                address = address,
                onAddressChange = { address = it },
                focused = addressFocused,
                onFocusChange = { addressFocused = it },
                isSecure = snapshot.url.startsWith("https://"),
                isLoading = snapshot.isLoading,
                progress = snapshot.progress,
                searchEngineLabel = searchEngine.label,
                addressFocusRequester = addressFocusRequester,
                onExit = onBack,
                onGo = ::navigate,
                onRefreshOrStop = {
                    if (snapshot.isLoading) session.stopLoadingFromUser() else session.reloadFromUser()
                },
                onChooseSearchEngine = { showSearchEngineDialog = true },
                onShowPageInfo = { showPageInfoDialog = true },
                leadingFavicon = if (isHttpPage) {
                    {
                        BrowserSiteFavicon(
                            url = snapshot.url,
                            title = snapshot.title,
                            size = 18.dp,
                            cornerRadius = 5.dp,
                        )
                    }
                } else null,
            )
        }
        if (!showStartPage && suggestions.isNotEmpty()) {
            BrowserOmniboxSuggestions(
                suggestions = suggestions,
                onSelect = ::openResolvedUrl,
            )
        }
        if (showFindBar && isHttpPage) {
            BrowserFindInPageBar(
                query = findQuery,
                activeMatch = findActiveMatch,
                totalMatches = findTotalMatches,
                onQueryChange = { next ->
                    findQuery = next
                    BrowserUserEnhancements.findInPage(session, next) { active, total ->
                        findActiveMatch = active
                        findTotalMatches = total
                    }
                },
                onPrev = { BrowserUserEnhancements.findNext(session, forward = false) },
                onNext = { BrowserUserEnhancements.findNext(session, forward = true) },
                onClose = {
                    showFindBar = false
                    findQuery = ""
                    findActiveMatch = 0
                    findTotalMatches = 0
                    BrowserUserEnhancements.clearFindInPage(session)
                },
            )
        }
        snapshot.error?.let { message ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message, Modifier.weight(1f), style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.error, maxLines = 3, overflow = TextOverflow.Ellipsis)
                NexoCompactAction(text = stringResource(R.string.browser_refresh), enabled = snapshot.available, onClick = { session.reloadFromUser() })
            }
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            BrowserWebViewHost(
                session = session,
                onTouchWebView = { if (addressFocused) focusManager.clearFocus() },
                modifier = Modifier.fillMaxSize(),
                manualTakeover = manualTakeover,
            )
            if (showStartPage) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(
                            if (browserGlass) Modifier.nexoPageAtmosphere()
                            else Modifier.background(MiuixTheme.colorScheme.background),
                        ),
                ) {
                    val shortcutModels = remember(library.bookmarks) {
                        library.bookmarks.map { bm ->
                            io.github.zhh_lgtm.nexo.ui.browser.BrowserShortcutUi(
                                id = bm.url,
                                title = bm.title.ifBlank { bm.url.toUri().host.orEmpty().ifBlank { bm.url } },
                                url = bm.url,
                            )
                        }
                    }
                    val historyModels = remember(library.history) {
                        library.history.take(5).map { entry ->
                            io.github.zhh_lgtm.nexo.ui.browser.BrowserHistoryRowUi(
                                title = entry.title,
                                url = entry.url,
                                host = entry.url.toUri().host.orEmpty(),
                            )
                        }
                    }
                    val suggestionModels = remember(suggestions) {
                        suggestions.map { s ->
                            io.github.zhh_lgtm.nexo.ui.browser.BrowserSuggestionRowUi(
                                title = s.title,
                                url = s.url,
                            )
                        }
                    }
                    io.github.zhh_lgtm.nexo.ui.browser.MinimalBrowserStartPage(
                        searchEngineLabel = searchEngine.label,
                        address = address,
                        onAddressChange = { address = it },
                        onFocusChange = { addressFocused = it },
                        addressFocusRequester = addressFocusRequester,
                        suggestions = suggestionModels,
                        shortcuts = shortcutModels,
                        recentHistory = historyModels,
                        onGo = ::navigate,
                        onChooseSearchEngine = { showSearchEngineDialog = true },
                        onOpenUrl = ::openResolvedUrl,
                        onAddBookmark = {
                            addBookmarkTitle = ""
                            addBookmarkUrl = "https://"
                            showAddBookmarkDialog = true
                        },
                        onLongPressShortcut = { shortcut ->
                            library.bookmarks.firstOrNull { it.url == shortcut.url }?.let { bm ->
                                editingBookmark = bm
                                editBookmarkTitle = bm.title
                                editBookmarkUrl = bm.url
                            }
                        },
                        onOpenBookmarksHistory = { showBookmarksDialog = true },
                        onScanQr = onScanQr,
                        renderFavicon = { url, title ->
                            BrowserSiteFavicon(url = url, title = title, size = 22.dp, cornerRadius = 6.dp)
                        },
                    )
                }
            }
        }
        if (snapshot.isAgentTakeover || manualTakeover) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                val tokens = LocalNexoDesignTokens.current
                if (tokens.skin.isGlass) {
                    Box(Modifier.matchParentSize().nexoGlassSurface(cornerRadius = 22.dp, elevated = true))
                } else {
                    Box(Modifier.matchParentSize().background(tokens.surfaceElevated, smoothShape(22.dp)))
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    NexoCompactAction(text = stringResource(R.string.browser_scan_qr), icon = NexoIcons.QrCodeScanner, enabled = !actionPending, onClick = onScanQr)
                    NexoCompactAction(text = stringResource(if (manualTakeover) R.string.browser_return_to_agent else R.string.browser_finish_takeover), icon = NexoIcons.MirroredArrowBack, onClick = onBack)
                }
            }
        } else if (!showStartPage) {
            io.github.zhh_lgtm.nexo.ui.browser.MinimalBrowserBottomBar(
                canGoBack = snapshot.canGoBack,
                canGoForward = snapshot.canGoForward,
                canAskNexo = isHttpPage && !actionPending,
                tabCount = snapshot.tabs.size,
                onBack = { session.goBackFromUser() },
                onForward = { session.goForwardFromUser() },
                onAskNexo = { askNexoAboutCurrentPage() },
                onOpenTabs = { showTabsDialog = true },
                onOpenMore = { showMoreDialog = true },
            )
        }
    }

    if (showTabsDialog) {
        io.github.zhh_lgtm.nexo.ui.browser.MinimalBrowserTabsDialog(
            tabs = snapshot.tabs.map { tab ->
                val tabHost = runCatching { tab.url.toUri().host }.getOrNull().orEmpty()
                io.github.zhh_lgtm.nexo.ui.browser.BrowserTabItemUi(
                    id = tab.tabId,
                    title = tab.title.ifBlank { tabHost.ifBlank { "新标签页" } },
                    host = tabHost,
                    active = tab.tabId == snapshot.activeTabId,
                )
            },
            busy = actionPending,
            onSelectTab = { tabId ->
                focusManager.clearFocus()
                keyboard?.hide()
                launchBrowserAction { session.switchTab(tabId) }
            },
            onCloseTab = { tabId ->
                focusManager.clearFocus()
                keyboard?.hide()
                launchBrowserAction { session.closeTab(tabId) }
            },
            onNewTab = {
                focusManager.clearFocus()
                keyboard?.hide()
                launchBrowserAction { session.createTab(context.applicationContext) }
            },
            onDismiss = { showTabsDialog = false },
        )
    }

    if (showMoreDialog) {
        val moreActions = listOf(
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = "书签历史",
                icon = NexoIcons.Bookmarks,
                onClick = { showBookmarksDialog = true },
            ),
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = if (currentBookmarked) "已收藏" else "收藏",
                icon = if (currentBookmarked) NexoIcons.Bookmark else NexoIcons.BookmarkBorder,
                active = currentBookmarked,
                enabled = isHttpPage,
                onClick = {
                    val page = snapshot
                    editLibrary {
                        val (_, added) = BrowserBookmarksStore.toggleBookmark(context, page.url, page.title)
                        NexoNotice.show(context, if (added) "已加入书签" else "已取消收藏", NexoNotice.SHORT)
                    }
                },
            ),
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = "阅读模式",
                icon = NexoIcons.Description,
                enabled = isHttpPage,
                onClick = ::openReaderMode,
            ),
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = "剪藏知识库",
                icon = NexoIcons.LibraryAdd,
                enabled = isHttpPage,
                onClick = { clipCurrentPage() },
            ),
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = "页内查找",
                icon = NexoIcons.Search,
                active = showFindBar,
                enabled = isHttpPage,
                onClick = { showFindBar = !showFindBar },
            ),
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = "桌面版",
                icon = NexoIcons.Computer,
                active = snapshot.desktopMode,
                enabled = !actionPending,
                onClick = { launchBrowserAction { session.setDesktopModeFromUser(!snapshot.desktopMode) } },
            ),
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = "广告拦截",
                icon = NexoIcons.Shield,
                active = adBlockEnabled,
                onClick = {
                    val next = !adBlockEnabled
                    adBlockEnabled = next
                    BrowserAdBlockPolicy.enabled = next
                    BrowserFeaturePrefs.setAdBlockEnabled(context, next)
                    NexoNotice.show(context, if (next) "已开启广告与追踪器拦截" else "已关闭广告拦截", NexoNotice.SHORT)
                },
            ),
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = "深色网页",
                icon = NexoIcons.DarkMode,
                active = darkWebEnabled,
                onClick = {
                    val next = !darkWebEnabled
                    darkWebEnabled = next
                    BrowserFeaturePrefs.setDarkWebEnabled(context, next)
                    BrowserUserEnhancements.applyDarkWebMode(session, next)
                    NexoNotice.show(context, if (next) "已开启网页深色适配" else "已关闭网页深色适配", NexoNotice.SHORT)
                },
            ),
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = "扫一扫",
                icon = NexoIcons.QrCodeScanner,
                onClick = onScanQr,
            ),
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = "返回主页",
                icon = NexoIcons.Home,
                enabled = !showStartPage && !actionPending,
                onClick = {
                    focusManager.clearFocus()
                    keyboard?.hide()
                    launchBrowserAction { session.resetFromUser() }
                },
            ),
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = "外部打开",
                icon = NexoIcons.OpenInBrowser,
                enabled = isHttpPage,
                onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, snapshot.url.toUri()))
                    } catch (_: android.content.ActivityNotFoundException) {
                        NexoNotice.show(context, noExternalAppMessage, NexoNotice.SHORT)
                    }
                },
            ),
            io.github.zhh_lgtm.nexo.ui.browser.BrowserMoreActionUi(
                label = "清除数据",
                icon = NexoIcons.DeleteOutline,
                destructive = true,
                onClick = { showClearDataDialog = true },
            ),
        )
        io.github.zhh_lgtm.nexo.ui.browser.MinimalBrowserMoreDialog(
            actions = moreActions,
            onDismiss = { showMoreDialog = false },
        )
    }

    readerContent?.let { content ->
        BrowserReaderDialog(
            title = content.title,
            url = content.url,
            markdown = content.markdown,
            onClipToKb = {
                readerContent = null
                clipCurrentPage(content.title, content.markdown)
            },
            onAskNexo = {
                readerContent = null
                askNexoAboutCurrentPage(content.title, content.markdown)
            },
            onDismiss = { readerContent = null },
        )
    }

    if (showBookmarksDialog) {
        BrowserBookmarksHistoryDialog(
            library = library,
            onOpenUrl = ::openResolvedUrl,
            onAddBookmark = { url, title ->
                editLibrary {
                    BrowserBookmarksStore.addBookmark(context, url, title)
                    NexoNotice.show(context, "已保存书签", NexoNotice.SHORT)
                }
            },
            onRemoveBookmark = { bm ->
                editLibrary {
                    BrowserBookmarksStore.removeBookmark(context, bm.url)
                }
            },
            onClearHistory = {
                editLibrary {
                    BrowserBookmarksStore.clearHistory(context)
                    NexoNotice.show(context, "已清空浏览历史", NexoNotice.SHORT)
                }
            },
            onDismiss = { showBookmarksDialog = false },
        )
    }

    if (showAddBookmarkDialog) {
        WindowDialog(
            show = true,
            title = "添加快速访问书签",
            onDismissRequest = { showAddBookmarkDialog = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TextField(value = addBookmarkTitle, onValueChange = { addBookmarkTitle = it }, label = "名称", singleLine = true)
                TextField(value = addBookmarkUrl, onValueChange = { addBookmarkUrl = it }, label = "网址 (https://...)", singleLine = true)
                MiuixDialogActions(
                    confirmText = "添加",
                    cancelText = stringResource(R.string.action_cancel),
                    confirmEnabled = addBookmarkUrl.trim().startsWith("http"),
                    onCancel = { showAddBookmarkDialog = false },
                    onConfirm = {
                        val u = addBookmarkUrl.trim()
                        val t = addBookmarkTitle.trim()
                        showAddBookmarkDialog = false
                        editLibrary {
                            BrowserBookmarksStore.addBookmark(context, u, t)
                            NexoNotice.show(context, "已添加快速访问", NexoNotice.SHORT)
                        }
                    },
                )
            }
        }
    }

    editingBookmark?.let { bm ->
        WindowDialog(
            show = true,
            title = "管理快捷方式",
            onDismissRequest = { editingBookmark = null },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                TextField(value = editBookmarkTitle, onValueChange = { editBookmarkTitle = it }, label = "名称", singleLine = true)
                TextField(value = editBookmarkUrl, onValueChange = { editBookmarkUrl = it }, label = "网址 (https://...)", singleLine = true)
                MiuixDialogActions(
                    confirmText = "保存修改",
                    cancelText = stringResource(R.string.action_cancel),
                    confirmEnabled = editBookmarkUrl.trim().startsWith("http"),
                    onCancel = { editingBookmark = null },
                    onConfirm = {
                        val nextUrl = editBookmarkUrl.trim()
                        val nextTitle = editBookmarkTitle.trim()
                        editingBookmark = null
                        editLibrary {
                            BrowserBookmarksStore.updateBookmark(context, bm.url, nextUrl, nextTitle)
                            NexoNotice.show(context, "已更新快捷方式", NexoNotice.SHORT)
                        }
                    },
                )
                NexoCompactAction(
                    text = "移除此快捷方式",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        editingBookmark = null
                        editLibrary {
                            BrowserBookmarksStore.removeBookmark(context, bm.url)
                            NexoNotice.show(context, "已移除快捷方式", NexoNotice.SHORT)
                        }
                    },
                )
            }
        }
    }

    longPressTarget?.let { target ->
        WindowDialog(
            show = true,
            title = if (target.isImage) "图片链接操作" else "链接操作",
            summary = target.url.take(180),
            onDismissRequest = { longPressTarget = null },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                NexoCompactAction(
                    text = "在新标签页打开",
                    selected = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val url = target.url
                        longPressTarget = null
                        launchBrowserAction { session.createTab(context.applicationContext, url) }
                    },
                )
                NexoCompactAction(
                    text = "复制链接地址",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("url", target.url))
                        longPressTarget = null
                        NexoNotice.show(context, "已复制链接", NexoNotice.SHORT)
                    },
                )
                NexoCompactAction(
                    text = "剪藏该链接到知识库",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val url = target.url
                        longPressTarget = null
                        NexoNotice.show(context, "正在后台剪藏链接…", NexoNotice.SHORT)
                        scope.launch {
                            val res = KnowledgeBaseRepository.clipWebPage(context, url)
                            val msg = res.fold(
                                onSuccess = { "已剪藏：${it.title}" },
                                onFailure = { "剪藏失败：${it.message ?: "请检查网络"}" },
                            )
                            NexoNotice.show(context, msg, NexoNotice.LONG)
                        }
                    },
                )
                NexoCompactAction(
                    text = "在外部浏览器打开",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val url = target.url
                        longPressTarget = null
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri())) }
                            .onFailure { NexoNotice.show(context, noExternalAppMessage, NexoNotice.SHORT) }
                    },
                )
                MiuixDialogActions(confirmText = "取消", cancelText = null, onCancel = { longPressTarget = null }, onConfirm = { longPressTarget = null })
            }
        }
    }

    if (showSearchEngineDialog) {
        WindowDialog(
            show = true,
            title = "选择搜索引擎",
            onDismissRequest = { showSearchEngineDialog = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BrowserSearchEngine.entries.forEach { engine ->
                    val selected = engine == searchEngine
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(smoothShape(12.dp))
                            .background(if (selected) MiuixTheme.colorScheme.primary.copy(alpha = 0.12f) else MiuixTheme.colorScheme.surface)
                            .clickable {
                                searchEngine = engine
                                BrowserSearchEnginePrefs.save(context, engine)
                                showSearchEngineDialog = false
                                NexoNotice.show(context, "已切换搜索引擎：${engine.label}", NexoNotice.SHORT)
                            }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = engine.label,
                                style = MiuixTheme.textStyles.body2,
                                color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = engine.authority,
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        if (selected) {
                            Icon(
                                imageVector = NexoIcons.Check,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MiuixTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showPageInfoDialog) {
        WindowDialog(
            show = true,
            title = "页面信息 / 调试",
            summary = buildString {
                append("标题：").append(snapshot.title.ifBlank { "无标题" }).append('\n')
                append("地址：").append(snapshot.url.ifBlank { "尚未加载" }).append('\n')
                append("搜索引擎：").append(searchEngine.label).append(" · 视图：")
                append(if (snapshot.desktopMode) "桌面版" else "移动版").append('\n')
                append("广告拦截：").append(if (adBlockEnabled) "开" else "关")
                append(" · 网页深色：").append(if (darkWebEnabled) "开" else "关").append('\n')
                append("控制台错误：").append(snapshot.consoleErrorCount)
                append(" · 网络异常：").append(snapshot.networkErrorCount)
            },
            onDismissRequest = { showPageInfoDialog = false },
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NexoCompactAction(
                    text = if (showDebugTelemetry) "隐藏状态栏计数" else "显示状态栏计数",
                    onClick = {
                        showDebugTelemetry = !showDebugTelemetry
                        showPageInfoDialog = false
                    },
                )
                NexoCompactAction(
                    text = stringResource(R.string.action_cancel),
                    onClick = { showPageInfoDialog = false },
                )
            }
        }
    }

    if (showClearDataDialog) {
        WindowDialog(
            show = true,
            title = stringResource(R.string.browser_clear_shared_data),
            summary = stringResource(R.string.browser_clear_shared_data_message),
            onDismissRequest = { showClearDataDialog = false },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.browser_clear_shared_data),
                confirmEnabled = !actionPending,
                destructive = true,
                onCancel = { showClearDataDialog = false },
                onConfirm = {
                    showClearDataDialog = false
                    launchBrowserAction { appBrowserSessions.clearSharedBrowsingData(context.applicationContext) }
                },
            )
        }
    }
}
