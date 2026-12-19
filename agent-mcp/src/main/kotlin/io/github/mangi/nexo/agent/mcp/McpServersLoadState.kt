package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.repository.McpServerStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow

sealed interface McpServersLoadState {
    data object Loading : McpServersLoadState
    data class Loaded(val servers: List<McpServerSetting>) : McpServersLoadState
    data object Failed : McpServersLoadState
}

fun mcpExpiryTimes(
    deadlines: List<Long>,
    clock: () -> Long = System::currentTimeMillis,
    wait: suspend (Long) -> Unit = { delay(it) },
) = flow {
    var now = clock()
    emit(now)
    for (deadline in deadlines.sorted()) {
        if (deadline <= now) continue
        do {
            val remaining = deadline - clock()
            if (remaining > 0) wait(remaining)
            now = clock()
        } while (now < deadline)
        emit(now)
    }
}

suspend fun McpServerStore<*>.observeServers(publish: (McpServersLoadState) -> Unit) {
    publish(McpServersLoadState.Loading)
    try {
        serversFlow().collect { servers -> publish(McpServersLoadState.Loaded(servers)) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        publish(McpServersLoadState.Failed)
    }
}
