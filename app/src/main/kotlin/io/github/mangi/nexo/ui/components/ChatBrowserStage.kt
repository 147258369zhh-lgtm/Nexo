package io.github.mangi.nexo.ui.components

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import io.github.mangi.nexo.ui.model.ToolActivityMessageUi
import io.github.zhh_lgtm.nexo.ui.chat.BrowserTraceStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun ChatBrowserStage(session: AgentBrowserSession, messages: List<ToolActivityMessageUi>, wide: Boolean, onOpen: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val sessionKey = io.github.mangi.nexo.ui.screens.control.LocalRunInputChatId.current
    val snapshot by session.snapshots.collectAsStateWithLifecycle()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
    var image by remember(session, snapshot.url) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(session, snapshot.url, lifecycle) {
        while (lifecycle.isAtLeast(Lifecycle.State.RESUMED)) {
            val frame = try {
                withContext(Dispatchers.IO) { session.capturePreview()?.let { decodeDataUrlBitmap(it.dataUrl) } }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                android.util.Log.w("BrowserStage", "Preview unavailable: " + failure.javaClass.simpleName)
                null
            }
            if (frame != null) image = frame
            delay(1000)
        }
    }
    BrowserTraceStage(image, snapshot.title.ifBlank { snapshot.displayUrl }, messages.map { it.argumentsSummary },
        onTakeControl = {
            if (sessionKey.isNullOrBlank()) onOpen()
            else context.startActivity(io.github.mangi.nexo.ui.screens.browser.AgentBrowserActivity.createIntent(
                context, sessionKey, takeover = true,
            ))
        }, wide = wide)
}
