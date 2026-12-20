package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class MiniAppAuthorization(
    private val store: Plugin2Store,
    private val permissions: MiniAppPermissionStore,
    val currentRun: () -> RunExecutionScope?,
    val appendAudit: (JSONObject) -> Unit,
) {
    suspend fun <T> whileAuthorized(check: suspend () -> Unit, wait: suspend () -> T): T = coroutineScope {
        val changes = launch {
            combine(permissions.revisionFlow, store.revisionFlow()) { _, _ -> Unit }.collect { check() }
        }
        try {
            check()
            wait().also { check() }
        } finally {
            changes.cancel()
        }
    }

    companion object {
        const val APPROVAL_TIMEOUT_MS = 120_000L
    }
}
