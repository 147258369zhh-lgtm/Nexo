package io.github.mangi.nexo.agent.model

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Process
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.EmbeddingOptions
import com.google.ai.edge.litertlm.InputData
import com.google.ai.edge.litertlm.ModelInfo
import com.google.ai.edge.litertlm.ModelType

/** Hosts all LiteRT-LM embedding JNI and model metadata calls in a private same-UID process. */
class EmbeddingHostService : Service() {
    private val engineLock = Any()
    private var expectedDimension: Int? = null
    private val requestLock = Any()
    private val requestLedger = EmbeddingRequestLedger()
    @Volatile private var engine: EmbeddingEngine? = null
    private val host = object : IEmbeddingHost.Stub() {
        private fun checkCaller() = check(Binder.getCallingUid() == applicationInfo.uid) { "EMBEDDING_HOST_CALLER_DENIED" }

        override fun pid(): Int { checkCaller(); return Process.myPid() }
        override fun processName(): String { checkCaller(); return android.app.Application.getProcessName() }

        override fun initialize(modelPath: String, cachePath: String, backend: String, cpuThreads: Int): Int {
            checkCaller()
            check(modelPath.isNotBlank() && cachePath.isNotBlank()) { "EMBEDDING_MODEL_PATH_REQUIRED" }
            check(cpuThreads in 1..256) { "EMBEDDING_CPU_THREADS_INVALID" }
            val backendConfig = when (backend) {
                "CPU" -> Backend.CPU(cpuThreads)
                "GPU" -> Backend.GPU()
                "NPU" -> Backend.NPU(applicationInfo.nativeLibraryDir)
                else -> error("EMBEDDING_BACKEND_INVALID")
            }
            val info = ModelInfo.from(modelPath)
            val modelDimension = try {
                require(info.modelType == ModelType.EMBEDDING) { "所选 LiteRT-LM 文件不是向量模型" }
                (info as? ModelInfo.Embedding)?.dimension()
            } finally { info.close() }
            return synchronized(engineLock) {
                // Close any existing engine BEFORE allocating the replacement to avoid 2x peak RAM and JNI UAF.
                val previous = engine
                engine = null
                expectedDimension = null
                runCatching { previous?.close() }
                val created = EmbeddingEngine(EmbeddingEngineConfig(modelPath = modelPath, backend = backendConfig, cacheDir = cachePath))
                try {
                    created.initialize()
                    engine = created
                    expectedDimension = modelDimension?.takeIf { it > 0 }
                    expectedDimension ?: 0
                } catch (failure: Throwable) {
                    runCatching { created.close() }
                    throw failure
                }
            }
        }

        override fun compute(requestId: String, requestDigest: String, modelId: String, modelSha256: String,
            modelPath: String, cachePath: String, backend: String, cpuThreads: Int, text: String): FloatArray {
            checkCaller()
            require(requestId.isNotBlank() && requestDigest.matches(Regex("[a-f0-9]{64}"))) { "EMBEDDING_REQUEST_ID_INVALID" }
            require(text.isNotBlank() && text.length <= 16_000) { "EMBEDDING_INPUT_INVALID" }
            val request = EmbeddingRequest(
                requestId = requestId, modelId = modelId, modelSha256 = modelSha256,
                modelPath = modelPath, cachePath = cachePath, backend = backend,
                cpuThreads = cpuThreads, inputText = text,
            )
            check(request.digest() == requestDigest) { "EMBEDDING_REQUEST_DIGEST_MISMATCH" }
            synchronized(requestLock) {
                val prior = requestLedger.admit(request)
                check(prior == EmbeddingRequestAdmission.NEW) { "EMBEDDING_REQUEST_NO_REPLAY" }
            }
            return try {
                synchronized(engineLock) {
                    val result = requireNotNull(engine) { "EMBEDDING_ENGINE_NOT_INITIALIZED" }
                        .computeEmbedding(listOf(InputData.Text(text)), EmbeddingOptions(normalize = true)).embedding
                    validateEmbeddingResult(result, expectedDimension)
                    expectedDimension = result.size
                    result
                }
            } catch (failure: Throwable) {
                synchronized(requestLock) { requestLedger.finish(requestId, EmbeddingRequestOutcome.FAILED) }
                throw failure
            }.also { synchronized(requestLock) { requestLedger.finish(requestId, EmbeddingRequestOutcome.SUCCESS) } }
        }

        override fun closeEngine() {
            checkCaller()
            synchronized(engineLock) {
                val current = engine
                engine = null
                expectedDimension = null
                runCatching { current?.close() }
            }
        }
    }

    override fun onBind(intent: Intent) = host.asBinder()
    override fun onDestroy() {
        synchronized(engineLock) {
            val current = engine
            engine = null
            expectedDimension = null
            runCatching { current?.close() }
        }
        super.onDestroy()
    }
}
