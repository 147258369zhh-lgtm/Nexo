package io.github.zhh_lgtm.nexo.run

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Cross-run admission. Only host-defined keys enter the registry, never paths or model arguments. */
class ToolResourceGate {
    private val reads = Semaphore(ToolBatchScheduler.MAX_PARALLEL_READ_TOOLS)
    private val resources = mutableMapOf<String, Mutex>()
    private val filesystemReadersLock = Mutex()
    private var filesystemReaders = 0
    private class Lease(val gate: ToolResourceGate, val reading: Boolean, val keys: Set<String>) :
        AbstractCoroutineContextElement(Key) {
        var owner: Job? = null
        companion object Key : CoroutineContext.Key<Lease>
    }

    suspend fun <T> withResource(key: String, readOnly: Boolean, action: suspend () -> T): T {
        val context = currentCoroutineContext()
        context.ensureActive()
        val held = context[Lease]?.takeIf { it.gate === this }
        if (held != null && held.owner !== context[Job]) {
            throw ToolResourceBusy("目标资源正在使用，请稍后重试。")
        }
        val lock = synchronized(resources) { resources.getOrPut(key) { Mutex() } }
        suspend fun enter(): T {
            val next = Lease(this, readOnly || held?.reading == true, held?.keys.orEmpty() + key)
            return withContext(next) {
                next.owner = currentCoroutineContext()[Job]
                action()
            }
        }
        // Delegating hosts can call back into the same resource. A nested call must never wait
        // on a second held resource in reverse order.
        if (held != null) {
            if (key in held.keys) {
                if (key == "filesystem" && held.reading && !readOnly) {
                    throw ToolResourceBusy("读取期间无法写入目标资源，请稍后重试。")
                }
                return action()
            }
            if (!lock.tryLock()) throw ToolResourceBusy("目标资源正在使用，请稍后重试。")
            try {
                if (!readOnly || held.reading) return enter()
                if (!reads.tryAcquire()) throw ToolResourceBusy("读取队列繁忙，请稍后重试。")
                try { return enter() } finally { reads.release() }
            } finally { lock.unlock() }
        }
        if (key == "filesystem" && readOnly) {
            return reads.withPermit {
                filesystemReadersLock.withLock {
                    if (filesystemReaders == 0) lock.lock()
                    filesystemReaders++
                }
                try {
                    enter()
                } finally {
                    // Cleanup must run even when the tool or its parent is cancelled.
                    withContext(kotlinx.coroutines.NonCancellable) {
                        filesystemReadersLock.withLock {
                            filesystemReaders--
                            if (filesystemReaders == 0) lock.unlock()
                        }
                    }
                }
            }
        }
        return lock.withLock {
            if (readOnly) reads.withPermit { enter() } else enter()
        }
    }

    companion object { val shared = ToolResourceGate() }
}

class ToolResourceBusy(message: String) : IllegalStateException(message)
