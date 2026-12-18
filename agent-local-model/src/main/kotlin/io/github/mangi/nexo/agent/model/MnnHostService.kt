package io.github.mangi.nexo.agent.model

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import com.iris.localai.engine.mnn.MnnNative
import com.iris.localai.engine.mnn.MnnSink
import java.util.concurrent.ConcurrentHashMap

/** Hosts every MNN JNI entry in the private same-UID :mnn process. */
class MnnHostService : Service() {
    private val handles = ConcurrentHashMap.newKeySet<Long>()
    private val admissionLock = Any()
    private val admittedRequests = LinkedHashMap<String, String>()
    private val host = object : IMnnHost.Stub() {
        private fun checkCaller() = check(Binder.getCallingUid() == applicationInfo.uid) { "MNN_HOST_CALLER_DENIED" }
        private fun requireHandle(handle: Long) = check(handles.contains(handle)) { "MNN_HOST_HANDLE_INVALID" }
        override fun pid(): Int { checkCaller(); return Process.myPid() }
        override fun processName(): String { checkCaller(); return android.app.Application.getProcessName() }
        override fun unavailableReason(): String { checkCaller(); return MnnNative.unavailableReason.orEmpty() }
        override fun create(): Long {
            checkCaller(); MnnNative.unavailableReason?.let { throw IllegalStateException(it) }
            val handle = MnnNative.nativeCreate()
            check(handle != 0L) { "无法创建 MNN 引擎实例" }
            handles.add(handle)
            return handle
        }
        override fun openClProbe(): String { checkCaller(); return MnnNative.nativeOpenClProbe() }
        override fun load(handle: Long, configPath: String, backend: String, threads: Int, contextWindow: Int,
            tempDir: String, useMmap: Boolean, cpus: IntArray, nice: Int, applyPolicy: Boolean): String {
            checkCaller(); requireHandle(handle)
            return MnnNative.nativeLoad(handle, configPath.toByteArray(Charsets.UTF_8), backend, threads, contextWindow,
                tempDir.toByteArray(Charsets.UTF_8), useMmap, cpus, nice, applyPolicy).orEmpty()
        }
        override fun generate(handle: Long, runId: String, requestDigest: String, prompt: SharedMemory,
            floats: FloatArray, ints: IntArray, cpus: IntArray, events: IMnnEvents): String {
            checkCaller(); requireHandle(handle)
            require(runId.isNotBlank() && requestDigest.matches(Regex("[a-f0-9]{64}"))) { "MNN_RUN_ID_INVALID" }
            synchronized(admissionLock) {
                val previous = admittedRequests[runId]
                check(previous == null) { if (previous == requestDigest) "MNN_RUN_NO_REPLAY" else "MNN_RUN_ID_CONFLICT" }
                admittedRequests[runId] = requestDigest
                while (admittedRequests.size > MAX_ADMITTED_REQUESTS) {
                    admittedRequests.remove(admittedRequests.entries.first().key)
                }
            }
            val (roles, contents) = prompt.use {
                val mapping = it.mapReadOnly()
                try { GgufPromptParcel.decode(mapping) } finally { SharedMemory.unmap(mapping) }
            }
            return MnnNative.nativeGenerate(handle, roles, contents, floats, ints, cpus, MnnSink { bytes ->
                try { events.piece(bytes) } catch (_: RemoteException) { false }
            })
        }
        override fun cancel(handle: Long) { checkCaller(); requireHandle(handle); MnnNative.nativeCancel(handle) }
        override fun clearCancel(handle: Long) { checkCaller(); requireHandle(handle); MnnNative.nativeClearCancel(handle) }
        override fun reset(handle: Long) { checkCaller(); requireHandle(handle); MnnNative.nativeReset(handle) }
        override fun unload(handle: Long) { checkCaller(); requireHandle(handle); MnnNative.nativeUnload(handle) }
        override fun destroy(handle: Long) {
            checkCaller()
            if (handles.remove(handle)) {
                runCatching { MnnNative.nativeUnload(handle) }
                MnnNative.nativeDestroy(handle)
            }
        }
    }
    override fun onBind(intent: Intent) = host.asBinder()
    override fun onDestroy() {
        handles.toList().forEach { handle -> if (handles.remove(handle)) {
            runCatching { MnnNative.nativeUnload(handle) }; runCatching { MnnNative.nativeDestroy(handle) }
        } }
        super.onDestroy()
    }

    private companion object { const val MAX_ADMITTED_REQUESTS = 256 }
}
