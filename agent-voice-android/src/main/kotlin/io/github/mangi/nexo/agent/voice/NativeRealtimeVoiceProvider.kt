package io.github.mangi.nexo.agent.voice

import io.github.zhh_lgtm.nexo.kernel.api.*
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

internal interface RealtimeSocket {
    val messages: ReceiveChannel<ByteArray>
    suspend fun awaitReady()
    fun text(value: String)
    fun close()
}

private class RealRealtimeSocket(request: Request) : RealtimeSocket {
    private val socket = SpeechSocket(request)
    override val messages: ReceiveChannel<ByteArray> get() = socket.messages
    override suspend fun awaitReady() = socket.awaitReady()
    override fun text(value: String) = socket.text(value)
    override fun close() = socket.close()
}

/** Credentials are supplied only when a session is opened and are never persisted here. */
class NativeRealtimeVoiceProvider(
    private val service: Service,
    private val model: String,
    private val owner: CoroutineScope,
    private val apiKey: suspend () -> String,
) : RealtimeVoiceProvider {
    internal constructor(
        service: Service, model: String, owner: CoroutineScope, apiKey: suspend () -> String,
        socketFactory: (Request) -> RealtimeSocket,
    ) : this(service, model, owner, apiKey) {
        this.socketFactory = socketFactory
    }

    private var socketFactory: (Request) -> RealtimeSocket = ::RealRealtimeSocket

    enum class Service { GEMINI_LIVE, OPENAI_REALTIME }

    override val id = when (service) {
        Service.GEMINI_LIVE -> "gemini-live"
        Service.OPENAI_REALTIME -> "openai-realtime"
    }
    override val displayName = when (service) {
        Service.GEMINI_LIVE -> "Gemini Live"
        Service.OPENAI_REALTIME -> "OpenAI Realtime"
    }
    override fun isAvailable() = model.isNotBlank()

    override suspend fun openSession(config: RealtimeVoiceSessionConfig): RealtimeVoiceSession {
        require(config.sampleRateHz == if (service == Service.GEMINI_LIVE) 16_000 else 24_000) {
            "Unsupported realtime input sample rate"
        }
        require(config.outputSampleRateHz == 24_000) { "Unsupported realtime output sample rate" }
        val key = apiKey().trim()
        require(key.isNotEmpty() && model.isNotBlank()) { "Realtime credentials or model missing" }
        val request = when (service) {
            Service.GEMINI_LIVE -> Request.Builder()
                .url("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent")
                .header("x-goog-api-key", key)
            Service.OPENAI_REALTIME -> Request.Builder()
                .url(okhttp3.HttpUrl.Builder().scheme("https").host("api.openai.com")
                    .addPathSegments("v1/realtime").addQueryParameter("model", model).build())
                .header("Authorization", "Bearer $key")
        }.build()
        val socket = socketFactory(request)
        try {
            socket.awaitReady()
        } catch (failure: Throwable) {
            socket.close()
            throw failure
        }
        val session = NativeRealtimeSession(service, model, config, socket, id, owner)
        try {
            session.start()
            return session
        } catch (failure: Throwable) {
            session.close()
            throw failure
        }
    }
}

internal interface ManagedRealtimeSession : RealtimeVoiceSession {
    val termination: Job
}

private class NativeRealtimeSession(
    private val service: NativeRealtimeVoiceProvider.Service,
    private val model: String,
    private val config: RealtimeVoiceSessionConfig,
    private val socket: RealtimeSocket,
    override val providerId: String,
    private val owner: CoroutineScope,
) : ManagedRealtimeSession {
    override val termination = CompletableDeferred<Unit>()
    override val sessionId = UUID.randomUUID().toString()
    private var reader: Job? = null
    @Volatile private var terminalError: RealtimeVoiceEvent.Error? = null
    private val queue = Channel<RealtimeVoiceEvent>(32)
    // A stalled audio consumer must never stall the caller that interrupts it.
    // Coalesce repeated interruptions only when the regular queue is already full.
    private val interruptions = Channel<RealtimeVoiceEvent.BargeInCancelled>(Channel.CONFLATED)
    override val events: Flow<RealtimeVoiceEvent> =
        kotlinx.coroutines.flow.merge(queue.receiveAsFlow(), interruptions.receiveAsFlow())
            .onCompletion { cause -> if (cause == null) terminalError?.let { emit(it) } }
    private val ready = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean(false)
    private val sendMutex = kotlinx.coroutines.sync.Mutex()
    private var activityStarted = false
    private var hasInputAudio = false
    private val serverVad = config.metadata["nexo_native_call_server_vad"] == "true"

    suspend fun start() {
        reader = owner.launch(Dispatchers.IO) {
            try {
                for (bytes in socket.messages) handle(JSONObject(bytes.toString(Charsets.UTF_8)))
                if (!closed.get()) throw IllegalStateException("Realtime connection closed")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ready.completeExceptionally(IllegalStateException("Realtime connection failed"))
                if (!closed.get()) terminalError = RealtimeVoiceEvent.Error("REALTIME_CONNECTION", "Realtime connection failed")
            }
        }.also { job ->
            job.invokeOnCompletion { terminate(disconnected = !job.isCancelled) }
        }
        socket.text(setup().toString())
        withTimeout(15_000) { ready.await() }
    }

    private fun setup(): JSONObject = when (service) {
        NativeRealtimeVoiceProvider.Service.GEMINI_LIVE -> {
            val generation = JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
            if (config.voiceId.isNotBlank()) generation.put("speechConfig", JSONObject().put("voiceConfig",
                JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", config.voiceId))))
            val setup = JSONObject().put("model", if (model.startsWith("models/")) model else "models/$model")
                .put("generationConfig", generation)
                .put("realtimeInputConfig", JSONObject().put("automaticActivityDetection", JSONObject()
                    .put("disabled", !serverVad)))
            if (!serverVad) setup.put("inputAudioTranscription", JSONObject()).put("outputAudioTranscription", JSONObject())
            if (config.systemInstruction.isNotBlank()) setup.put("systemInstruction", JSONObject().put("parts",
                JSONArray().put(JSONObject().put("text", config.systemInstruction))))
            JSONObject().put("setup", setup)
        }
        NativeRealtimeVoiceProvider.Service.OPENAI_REALTIME -> {
            val input = JSONObject().put("format", JSONObject().put("type", "audio/pcm").put("rate", 24_000))
                .put("turn_detection", if (serverVad)
                    JSONObject().put("type", "server_vad").put("create_response", true).put("interrupt_response", true)
                else JSONObject.NULL)
            if (!serverVad) input.put("transcription", JSONObject().put("model", "gpt-4o-mini-transcribe"))
            val output = JSONObject().put("format", JSONObject().put("type", "audio/pcm").put("rate", 24_000))
            if (config.voiceId.isNotBlank()) output.put("voice", config.voiceId)
            val session = JSONObject().put("type", "realtime").put("output_modalities", JSONArray().put("audio"))
                .put("audio", JSONObject().put("input", input).put("output", output))
            if (config.systemInstruction.isNotBlank()) session.put("instructions", config.systemInstruction)
            JSONObject().put("type", "session.update").put("session", session)
        }
    }

    override suspend fun sendAudioIn(pcmChunk: ByteArray) {
        require(pcmChunk.size % 2 == 0) { "Expected mono PCM16 audio" }
        if (pcmChunk.isEmpty()) return
        sendMutex.lock()
        try {
            check(!closed.get())
            val audio = Base64.getEncoder().encodeToString(pcmChunk)
            if (service == NativeRealtimeVoiceProvider.Service.GEMINI_LIVE) {
                if (!serverVad && !activityStarted) {
                    socket.text(JSONObject().put("realtimeInput", JSONObject().put("activityStart", JSONObject())).toString())
                    activityStarted = true
                }
                socket.text(JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000").put("data", audio))).toString())
            } else socket.text(JSONObject().put("type", "input_audio_buffer.append").put("audio", audio).toString())
            hasInputAudio = true
        } finally { sendMutex.unlock() }
    }

    override suspend fun commitAudioIn() {
        sendMutex.lock()
        try {
            check(!closed.get())
            if (service == NativeRealtimeVoiceProvider.Service.GEMINI_LIVE) {
                if (!serverVad && activityStarted) {
                    socket.text(JSONObject().put("realtimeInput", JSONObject().put("activityEnd", JSONObject())).toString())
                    activityStarted = false
                }
            } else if (hasInputAudio) {
                socket.text(JSONObject().put("type", "input_audio_buffer.commit").toString())
                hasInputAudio = false
                socket.text(JSONObject().put("type", "response.create").toString())
            }
            hasInputAudio = false
        } finally { sendMutex.unlock() }
    }

    override suspend fun cancelBargeIn(reason: String) {
        sendMutex.lock()
        try {
            check(!closed.get())
            if (service == NativeRealtimeVoiceProvider.Service.GEMINI_LIVE) {
                if (!serverVad && !activityStarted) {
                    socket.text(JSONObject().put("realtimeInput", JSONObject().put("activityStart", JSONObject())).toString())
                    activityStarted = true
                }
            } else socket.text(JSONObject().put("type", "response.cancel").toString())
        } finally { sendMutex.unlock() }
        val event = RealtimeVoiceEvent.BargeInCancelled(reason)
        if (queue.trySend(event).isFailure) interruptions.trySend(event)
    }

    private suspend fun handle(message: JSONObject) {
        if (service == NativeRealtimeVoiceProvider.Service.GEMINI_LIVE) {
            if (message.has("setupComplete")) { ready.complete(Unit); queue.send(RealtimeVoiceEvent.SessionReady) }
            message.optJSONObject("serverContent")?.let { content ->
                content.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }
                    ?.let { queue.send(RealtimeVoiceEvent.TranscriptDelta(it)) }
                content.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }
                    ?.let { queue.send(RealtimeVoiceEvent.ResponseTextDelta(it)) }
                val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
                if (parts != null) for (i in 0 until parts.length()) {
                    val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                    if (inline.optString("mimeType").startsWith("audio/pcm"))
                        queue.send(RealtimeVoiceEvent.AudioOut(Base64.getDecoder().decode(inline.getString("data")), 24_000))
                }
                if (content.optBoolean("interrupted")) queue.send(RealtimeVoiceEvent.BargeInCancelled())
                if (content.optBoolean("turnComplete")) queue.send(RealtimeVoiceEvent.TurnCompleted)
            }
            if (message.has("error")) fail()
        } else when (message.optString("type")) {
            "input_audio_buffer.speech_started" -> if (serverVad) queue.send(RealtimeVoiceEvent.BargeInCancelled())
            "session.updated" -> { ready.complete(Unit); queue.send(RealtimeVoiceEvent.SessionReady) }
            "response.output_audio.delta" -> queue.send(RealtimeVoiceEvent.AudioOut(Base64.getDecoder().decode(message.getString("delta")), 24_000))
            "conversation.item.input_audio_transcription.delta" -> queue.send(RealtimeVoiceEvent.TranscriptDelta(message.optString("delta")))
            "conversation.item.input_audio_transcription.completed" -> queue.send(RealtimeVoiceEvent.TranscriptDelta(message.optString("transcript"), true))
            "response.output_audio_transcript.delta", "response.output_text.delta" -> queue.send(RealtimeVoiceEvent.ResponseTextDelta(message.optString("delta")))
            "response.output_audio_transcript.done", "response.output_text.done" -> queue.send(RealtimeVoiceEvent.ResponseTextDelta(message.optString("transcript", message.optString("text")), true))
            "response.done" -> {
                val status = message.optJSONObject("response")?.optString("status")
                if (status == "failed" || status == "incomplete") fail()
                else if (status == "completed") queue.send(RealtimeVoiceEvent.TurnCompleted)
            }
            "error" -> fail()
        }
    }

    private suspend fun fail() {
        ready.completeExceptionally(IllegalStateException("Realtime service rejected request"))
        queue.send(RealtimeVoiceEvent.Error("REALTIME_SERVER", "Realtime service rejected request"))
    }

    private fun terminate(disconnected: Boolean = false) {
        if (!closed.compareAndSet(false, true)) return
        ready.completeExceptionally(IllegalStateException("Realtime session closed"))
        try {
            socket.close()
        } finally {
            queue.close()
            interruptions.close()
            if (disconnected) termination.completeExceptionally(IllegalStateException("Realtime connection closed"))
            else termination.complete(Unit)
        }
    }

    override suspend fun close() {
        terminate()
        reader?.cancel()
    }
}
