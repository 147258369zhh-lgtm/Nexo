package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import org.json.JSONObject

class ShareCliBridgeHandler(
    private val shareExecutor: (target: String, label: String?, launchIntent: Boolean, runId: String?) -> JSONObject,
) : CliBridgeHandler {
    override val namespace: String = "share"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("share", "send", "Deliver a workspace file or text into NexoArtifactBus and optional Android share sheet", EffectClass.REVERSIBLE_WRITE),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        if (request.action != "send") {
            return CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported share action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
        val target = (request.args["path"] ?: request.args["text"] ?: request.positional.joinToString(" ").ifBlank { request.args["stdin"].orEmpty() }).trim()
        if (target.isBlank()) {
            return CliBridgeResponse.error("MISSING_TARGET", "Usage: nexo share <workspace-file-or-text> [--label <name>] [--intent]")
        }
        val label = request.args["label"]?.trim()?.takeIf(String::isNotEmpty)
        val launchIntent = request.args["intent"].equals("true", ignoreCase = true)
        return cliResult {
            val payload = shareExecutor(target, label, launchIntent, request.runId)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse {
            CliBridgeResponse.error("SHARE_FAILED", "Share delivery failed")
        }
    }
}

fun cliShareFileName(label: String?): String =
    (label?.replace(Regex("[^A-Za-z0-9._-]"), "_")?.take(48)?.ifBlank { null }
        ?: "share-${System.currentTimeMillis()}") + ".txt"
