package io.github.mangi.nexo.agent.model

import android.content.Context
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

data class LiteRtWarmupEntry(
    val nativeContext: Int,
)

/**
 * Scoped warm-up verification cache for LiteRT-LM. Keys include model hash, backend, context window,
 * speculation mode, and native runtime version so configuration or runtime changes always re-verify,
 * and persists the observed native context ceiling for clamping when warm-up is skipped.
 */
object LiteRtWarmupCache {
    private const val PREFS = "nexo_local_model_warmup_v2"

    fun key(
        sha256: String,
        backendKey: String,
        contextWindow: Int,
        speculationMode: SpeculativeDecodingMode,
        runtimeId: String = NativeModelEngine.LITERT_LM.runtimeId,
    ): String = "${sha256.take(24)}:$backendKey:$contextWindow:${speculationMode.name}:$runtimeId"

    fun read(context: Context, key: String): LiteRtWarmupEntry? {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, null) ?: return null
        return runCatching {
            val json = JSONObject(raw)
            if (!json.optBoolean("verified", false)) return null
            LiteRtWarmupEntry(nativeContext = json.optInt("nativeContext", 0).coerceAtLeast(0))
        }.getOrNull()
    }

    fun record(context: Context, key: String, nativeContext: Int) {
        val payload = JSONObject()
            .put("verified", true)
            .put("nativeContext", nativeContext.coerceAtLeast(0))
            .toString()
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(key, payload)
            .commit()
    }

    fun invalidate(context: Context, key: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(key)
            .commit()
    }

    fun invalidateForModel(context: Context, sha256: String) {
        if (sha256.isBlank()) return
        val prefix = "${sha256.take(24)}:"
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val matching = prefs.all.keys.filter { it.startsWith(prefix) }
        if (matching.isEmpty()) return
        val editor = prefs.edit()
        matching.forEach { editor.remove(it) }
        editor.commit()
    }

    fun clampContextWindow(requestedContextWindow: Int, nativeContext: Int): Int =
        if (nativeContext > 0) minOf(requestedContextWindow, nativeContext) else requestedContextWindow

    fun isUserCancellation(failure: Throwable, controllerCancelled: Boolean): Boolean =
        controllerCancelled ||
            failure is AgentRunCancelledException ||
            failure is CancellationException ||
            failure.message?.contains("LITERT_RUN_CANCELED") == true
}
