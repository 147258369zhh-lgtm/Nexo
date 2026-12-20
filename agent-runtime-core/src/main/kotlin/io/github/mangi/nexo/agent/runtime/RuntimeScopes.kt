package io.github.mangi.nexo.agent.runtime

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job

/** The application owns long-lived work. A destroyed service cannot cancel unrelated app work. */
class AppScope : CoroutineScope {
    override val coroutineContext = SupervisorJob() + Dispatchers.IO + CoroutineName("Nexo")
    fun service(name: String): CoroutineScope = object : CoroutineScope {
        override val coroutineContext = SupervisorJob(this@AppScope.coroutineContext.job) +
            Dispatchers.Main.immediate + CoroutineName(name)
    }
}

/** Sessions live only while at least one claim is outstanding. Run failures do not cancel siblings. */
class RuntimeScopes(private val owner: CoroutineScope) {
    private class SessionScope(parent: Job, id: String) : CoroutineScope {
        override val coroutineContext = SupervisorJob(parent) + Dispatchers.IO + CoroutineName("Session:$id")
        val active = mutableSetOf<String>()
    }

    private val sessions = mutableMapOf<String, SessionScope>()

    fun acquire(conversationId: String, runId: String): RunScope {
        require(conversationId.isNotBlank() && runId.isNotBlank())
        val session = synchronized(sessions) {
            sessions.getOrPut(conversationId) { SessionScope(owner.coroutineContext.job, conversationId) }
                .also { check(it.active.add(runId)) { "Duplicate active run" } }
        }
        return RunScope(session.coroutineContext, runId) {
            val drained = synchronized(sessions) {
                session.active.remove(runId)
                session.active.isEmpty() && sessions.remove(conversationId, session)
            }
            if (drained) session.cancel()
        }
    }

    fun cancelSession(conversationId: String) {
        synchronized(sessions) { sessions.remove(conversationId) }?.cancel()
    }

    class RunScope internal constructor(parent: CoroutineContext, id: String, release: () -> Unit) :
        CoroutineScope, AutoCloseable {
        private val owner = SupervisorJob(parent.job)
        override val coroutineContext = parent + owner + CoroutineName("Run:$id")
        init { owner.invokeOnCompletion { release() } }
        override fun close() { owner.complete() }
    }
}
