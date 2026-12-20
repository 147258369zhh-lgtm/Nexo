package io.github.mangi.nexo.agent.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.core.AndroidAgentLogger
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class EndpointModel(val name: String, private val url: String, private val sha: String, private val size: Long) {
    fun verified(file: File): Boolean {
        if (!file.isFile || file.length() != size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(32_768)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == sha
    }

    suspend fun download(directory: File) {
        check(directory.isDirectory || directory.mkdirs())
        val target = File(directory, name)
        if (verified(target)) return
        val client = AgentHttpClient.client.newBuilder()
            .followRedirects(true).followSslRedirects(false).callTimeout(90, TimeUnit.SECONDS).build()
        suspendCancellableCoroutine<Unit> { continuation ->
            val call = client.newCall(Request.Builder().url(url).build())
            val commitLock = Any()
            continuation.invokeOnCancellation {
                synchronized(commitLock) { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }

                override fun onResponse(call: Call, response: Response) {
                    var temporary: File? = null
                    try {
                        if (!continuation.isActive) return
                        val downloadFile = File.createTempFile("endpoint-", ".download", directory)
                        temporary = downloadFile
                        with(response) {
                            if (code != 200) throw IOException("Model download HTTP $code")
                            body.byteStream().use { input ->
                                downloadFile.outputStream().use { output ->
                                    val buffer = ByteArray(32_768)
                                    var total = 0L
                                    while (continuation.isActive) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        total += count
                                        if (total > size) throw IOException("Model too large")
                                        output.write(buffer, 0, count)
                                    }
                                }
                            }
                        }
                        if (!continuation.isActive) return
                        if (!verified(downloadFile)) throw IOException("Model digest mismatch")
                        synchronized(commitLock) {
                            if (!continuation.isActive) return
                            Files.move(downloadFile.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                            continuation.resume(Unit)
                        }
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    } finally {
                        response.close()
                        temporary?.delete()
                    }
                }
            })
        }
    }
}

internal val SileroVadModel = EndpointModel(
    "silero_vad.onnx", "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
    "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6", 643_854,
)

enum class SpeechEndpointModel { SILERO_VAD, SMART_TURN }
enum class SpeechModelStatus { CHECKING, MISSING, DOWNLOADING, READY, FAILED }

data class SpeechModelState(val status: SpeechModelStatus = SpeechModelStatus.CHECKING, val error: String? = null)

data class SpeechEndpointModelStates(
    val vad: SpeechModelState = SpeechModelState(),
    val turn: SpeechModelState = SpeechModelState(),
)

object SpeechEndpointModels {
    private val mutableStates = MutableStateFlow(SpeechEndpointModelStates())
    val states: StateFlow<SpeechEndpointModelStates> = mutableStates.asStateFlow()

    private val smart = EndpointModel(
        "smart-turn-v3.2-cpu.onnx",
        "https://huggingface.co/pipecat-ai/smart-turn-v3/resolve/f766f81d3cfdf7737ac64aad813d91bbfd56bf93/smart-turn-v3.2-cpu.onnx",
        "2bb026316b14a660486a75b1733cd3fbab8c2fd0314dc9af7be49f8cca967e4f", 8_679_182,
    )
    private val installing = Mutex()
    @Volatile private var retryAt = 0L

    suspend fun refresh(context: Context) = withContext(Dispatchers.IO) {
        installing.withLock {
            val dir = File(context.noBackupFilesDir, "speech-endpoints")
            val vad = endpointAttempt { SileroVadModel.verified(File(dir, SileroVadModel.name)) } == true
            val turn = endpointAttempt { smart.verified(File(dir, smart.name)) } == true
            mutableStates.value = SpeechEndpointModelStates(
                SpeechModelState(if (vad) SpeechModelStatus.READY else SpeechModelStatus.MISSING),
                SpeechModelState(if (turn) SpeechModelStatus.READY else SpeechModelStatus.MISSING),
            )
        }
    }

    suspend fun install(context: Context, selected: SpeechEndpointModel? = null) = withContext(Dispatchers.IO) {
        val dir = File(context.noBackupFilesDir, "speech-endpoints")
        installModels(selected) { it.download(dir) }
    }

    internal suspend fun installModels(selected: SpeechEndpointModel?, download: suspend (EndpointModel) -> Unit) {
        installing.withLock {
            try {
                for (key in SpeechEndpointModel.entries) {
                    if (selected != null && selected != key) continue
                    currentCoroutineContext().ensureActive()
                    val vad = key == SpeechEndpointModel.SILERO_VAD
                    val previous = if (vad) states.value.vad else states.value.turn
                    setState(key, SpeechModelState(SpeechModelStatus.DOWNLOADING))
                    try {
                        download(if (vad) SileroVadModel else smart)
                        setState(key, SpeechModelState(SpeechModelStatus.READY))
                    } catch (error: CancellationException) {
                        setState(key, previous)
                        throw error
                    } catch (error: Exception) {
                        setState(key, SpeechModelState(SpeechModelStatus.FAILED, error.message ?: error.javaClass.simpleName))
                    }
                }
            } finally {
                // A manual download must not delay automatic setup of the other model.
                if (selected == null) retryAt = android.os.SystemClock.elapsedRealtime() + 300_000
            }
        }
    }

    private fun setState(key: SpeechEndpointModel, state: SpeechModelState) {
        val previous = mutableStates.value
        mutableStates.value = if (key == SpeechEndpointModel.SILERO_VAD) previous.copy(vad = state) else previous.copy(turn = state)
    }

    /** Called only for automatic endpointing, off the recorder thread. Never wait for the network. */
    internal fun open(context: Context, scope: CoroutineScope, limitMs: Int): SpeechEndpointDetector {
        val dir = File(context.noBackupFilesDir, "speech-endpoints")
        val vadPath = File(dir, SileroVadModel.name)
        val turnPath = File(dir, smart.name)
        val validVad = endpointAttempt { SileroVadModel.verified(vadPath) } == true
        val validTurn = endpointAttempt { smart.verified(turnPath) } == true
        if ((!validVad || !validTurn) && android.os.SystemClock.elapsedRealtime() >= retryAt && !installing.isLocked) {
            scope.launch { install(context.applicationContext) }
        }
        if (!validVad) return SpeechEndpointDetector(limitMs = limitMs)
        val vad = endpointAttempt {
            Vad(config = VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(model = vadPath.absolutePath)))
        } ?: return SpeechEndpointDetector(limitMs = limitMs)
        val turn = if (validTurn) endpointAttempt { SmartTurnRuntime(turnPath) } else null
        return SpeechEndpointDetector(vad::compute, turn, limitMs) {
            try { turn?.close() } finally { vad.release() }
        }
    }
}

internal inline fun <T> endpointAttempt(block: () -> T): T? = try {
    block()
} catch (error: CancellationException) {
    throw error
} catch (error: Throwable) {
    if (error !is Exception && error !is LinkageError) throw error
    AndroidAgentLogger.warnThrottled("speech_endpoint_unavailable") {
        "Speech endpoint fallback: ${error.javaClass.simpleName}"
    }
    null
}
