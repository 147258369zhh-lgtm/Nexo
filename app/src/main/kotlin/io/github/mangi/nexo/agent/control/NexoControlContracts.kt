package io.github.mangi.nexo.agent.control

import android.content.Context
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import org.json.JSONObject

internal enum class NexoControlDanger {
    SAFE,
    WRITE,
    CONFIRM,
}

internal data class NexoControlCapabilityInfo(
    val id: String,
    val title: String,
    val category: String,
    val summary: String,
    val danger: NexoControlDanger,
    val parameters: JSONObject,
    val canRead: Boolean,
)

/** Provider contract for feature modules that own app-shell capabilities. */
internal data class NexoControlRegistration(
    val info: NexoControlCapabilityInfo,
    val read: (suspend (Context) -> JSONObject)? = null,
    val snapshot: (suspend (Context, JSONObject) -> JSONObject)? = null,
    val rollback: (suspend (Context, JSONObject) -> JSONObject)? = null,
    val execute: suspend (Context, JSONObject) -> JSONObject,
)

internal interface NexoControlProvider {
    val providerId: String

    fun capabilities(): List<NexoControlRegistration>
}

internal sealed interface NexoAppControlEvent {
    data class Navigate(val routeKey: String) : NexoAppControlEvent
}

/** Runtime service and the app shell share the main process, so navigation stays in-process. */
internal object NexoAppControlEvents {
    private val channel = Channel<NexoAppControlEvent>(Channel.BUFFERED)
    val events: Flow<NexoAppControlEvent> = channel.receiveAsFlow()

    fun navigate(routeKey: String) {
        channel.trySend(NexoAppControlEvent.Navigate(routeKey))
    }
}

internal class NexoControlException(
    val code: String,
    override val message: String,
) : IllegalArgumentException(message)
