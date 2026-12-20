package io.github.mangi.nexo.agent.cli

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class ClipboardCliBridgeHandler(
    private val context: Context? = null,
    private val reader: (() -> String?)? = null,
    private val writer: ((String) -> Boolean)? = null,
) : CliBridgeHandler {
    override val namespace: String = "clipboard"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand(
            namespace = "clipboard",
            action = "get",
            summary = "Read Android system clipboard text (PRIVATE_READ_ONLY; Option B RL4 tracked)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ),
        CliBridgeCommand(
            namespace = "clipboard",
            action = "set",
            summary = "Write text to Android system clipboard",
            effectClass = EffectClass.REVERSIBLE_WRITE,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "get" -> cliResult {
            val text = if (reader != null) reader.invoke() else readHostClipboard()
            val payload = JSONObject()
                .put("has_text", !text.isNullOrEmpty())
                .put("text", text.orEmpty())
                .put("data_sensitivity", DataSensitivity.PRIVATE_READ_ONLY.wireValue)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse {
            CliBridgeResponse.error("CLIPBOARD_READ_FAILED", "Clipboard read unavailable")
        }

        "set" -> {
            val text = (request.args["text"] ?: request.positional.joinToString(" ").ifBlank { request.args["stdin"].orEmpty() })
            if (text.isEmpty()) {
                return CliBridgeResponse.error("MISSING_TEXT", "Usage: nexo clipboard set <text>")
            }
            if (text.length > MAX_CLIPBOARD_CHARS) {
                return CliBridgeResponse.error("CLIPBOARD_TOO_LARGE", "Clipboard text exceeds 256 KiB limit")
            }
            cliResult {
                val ok = writer?.invoke(text) ?: writeHostClipboard(text)
                if (!ok) return CliBridgeResponse.error("CLIPBOARD_WRITE_FAILED", "Unable to write system clipboard")
                CliBridgeResponse.ok(JSONObject().put("written", true).put("length", text.length).toString())
            }.getOrElse {
                CliBridgeResponse.error("CLIPBOARD_WRITE_FAILED", "Clipboard write failed")
            }
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported clipboard action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun readHostClipboard(): String? = runOnMainSync {
        val ctx = requireNotNull(context) { "Clipboard context unavailable" }
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runOnMainSync null
        val clip = cm.primaryClip ?: return@runOnMainSync null
        if (clip.itemCount <= 0) return@runOnMainSync null
        clip.getItemAt(0).coerceToText(ctx)?.toString()
    }

    private suspend fun writeHostClipboard(text: String): Boolean = runOnMainSync {
        val ctx = requireNotNull(context) { "Clipboard context unavailable" }
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runOnMainSync false
        cm.setPrimaryClip(ClipData.newPlainText("Nexo CLI", text))
        true
    }

    // Cancellation before the main dispatcher resumes must also remove a pending clipboard write.
    private suspend fun <T> runOnMainSync(block: () -> T): T {
        val completed = kotlinx.coroutines.withTimeoutOrNull(2_000L) {
            withContext(Dispatchers.Main.immediate) { Result.success(block()) }
        } ?: error("Clipboard main thread timed out")
        return completed.getOrThrow()
    }

    private companion object {
        const val MAX_CLIPBOARD_CHARS = 256 * 1024
    }
}
