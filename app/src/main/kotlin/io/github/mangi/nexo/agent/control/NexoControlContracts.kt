package io.github.mangi.nexo.agent.control

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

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
