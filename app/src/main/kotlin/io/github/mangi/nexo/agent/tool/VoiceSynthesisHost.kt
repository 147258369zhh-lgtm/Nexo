package io.github.mangi.nexo.agent.tool

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.repository.RunArtifactCapture
import io.github.mangi.nexo.agent.voice.synthesizeSpeech
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import java.io.File
import org.json.JSONObject

internal object VoiceSynthesisTool {
    suspend fun execute(context: Context, args: JSONObject): JSONObject = executeOwned(context, args, synthesis = ::synthesizeSpeech)

    suspend fun executeDirect(context: Context, call: AgentToolProtocol.ToolCall, provider: TtsProvider,
        subjectType: String, subjectId: String): AgentToolProtocol.ToolResult {
        val raw = executeOwned(context, JSONObject(call.argumentsJson), pinnedProvider = provider, synthesis = ::synthesizeSpeech)
        if (!raw.optBoolean("ok")) return AgentToolProtocol.ToolResult(raw.toString(), sensitive = true)
        val captured = JSONObject(RunArtifactCapture.fileResult(context, call, raw.toString(), subjectType, subjectId))
        val id = captured.optString("artifact_id").takeIf { captured.optBoolean("ok") && it.isNotBlank() }
        val name = File(captured.optString("path")).name.take(255).ifBlank { "voice.wav" }
        return AgentToolProtocol.ToolResult(captured.toString(), sensitive = true,
            artifacts = id?.let { listOf(RunArtifactReference(it, name, "audio/wav")) }.orEmpty())
    }

    internal suspend fun executeOwned(context: Context, args: JSONObject,
        credentialsProvider: suspend (Context) -> io.github.mangi.nexo.data.model.SpeechCredentials = SpeechSettingsRepository::credentials,
        pinnedProvider: TtsProvider? = null,
        synthesis: suspend (io.github.mangi.nexo.data.model.SpeechSettings, io.github.mangi.nexo.data.model.SpeechCredentials, String, (ByteArray) -> Unit) -> Unit): JSONObject = VoiceSynthesisExecution.execute(
        context = context,
        args = args,
        workspace = io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage.workspace(context.filesDir),
        settingsProvider = SpeechSettingsRepository::settings,
        resolveCredentials = { settings ->
            io.github.mangi.nexo.agent.voice.SpeechCredentialPolicy.resolve(
                context, settings, credentialsProvider(context), synthesis = true,
            )
        },
        pinnedProvider = pinnedProvider,
        synthesis = synthesis,
    )
}
