package io.github.mangi.nexo.agent.skill

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.work.Data
import androidx.work.DefaultWorkerFactory
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker.Result
import androidx.work.ProgressUpdater
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.google.common.util.concurrent.ListenableFuture
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.robolectric.Shadows.shadowOf

internal class SkillWorkerTestDriver(private val app: Context) : AutoCloseable {
    private val workId = UUID.randomUUID()
    private var connection: ServiceConnection? = null

    override fun close() {
        connection?.onBindingDied(checkNotNull(AgentRuntimeWire.serviceIntent(io.github.mangi.nexo.BuildConfig.APPLICATION_ID).component))
        shadowOf(Looper.getMainLooper()).idle()
    }

    fun runtimeHost(
        dispatch: Executor = Executor { it.run() },
        cancel: () -> Unit = {},
        reply: (AgentRuntimeWire.RunRequest) -> AgentRuntimeWire.RunResult,
    ): Context {
        val service = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(message: Message) {
                when (message.what) {
                    AgentRuntimeWire.MSG_START_RUN -> {
                        val request = AgentRuntimeWire.runRequestFromBundle(message.data)
                        val client = message.replyTo
                        dispatch.execute {
                            val result = reply(request)
                            client.send(Message.obtain(null, AgentRuntimeWire.MSG_RESULT).apply {
                                data = AgentRuntimeWire.toBundle(result)
                            })
                        }
                    }
                    AgentRuntimeWire.MSG_CANCEL -> cancel()
                    AgentRuntimeWire.MSG_ACK_RESULT -> Unit
                    else -> error("Unexpected runtime message: ${message.what}")
                }
            }
        })
        return object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
                if (intent.component != AgentRuntimeWire.serviceIntent(io.github.mangi.nexo.BuildConfig.APPLICATION_ID).component) return super.bindService(intent, conn, flags)
                connection = conn
                conn.onServiceConnected(checkNotNull(intent.component), service.binder)
                return true
            }
            override fun unbindService(conn: ServiceConnection) {
                if (conn === connection) connection = null else super.unbindService(conn)
            }
        }
    }

    private fun completedVoidFuture(): ListenableFuture<Void> = object : ListenableFuture<Void> {
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
        override fun isCancelled(): Boolean = false
        override fun isDone(): Boolean = true
        override fun get(): Void? = null
        override fun get(timeout: Long, unit: TimeUnit): Void? = null
        override fun addListener(listener: Runnable, executor: Executor) = executor.execute(listener)
    }

    suspend fun runWorker(host: Context, attempt: Int = 0, timeoutMs: Long = 30_000L): Result = withTimeout(timeoutMs) {
        val executor = Executor { it.run() }
        val taskExecutor = WorkManagerTaskExecutor(executor)
        val factory: WorkerFactory = DefaultWorkerFactory
        val progressUpdater = ProgressUpdater { _, _, _ -> completedVoidFuture() }
        val foregroundUpdater = ForegroundUpdater { _, _, _ -> completedVoidFuture() }
        val ctor = WorkerParameters::class.java.declaredConstructors.first().apply { isAccessible = true }
        var intIndex = 0
        val args = ctor.parameterTypes.map { type ->
            when (type) {
                UUID::class.java -> workId
                Data::class.java -> Data.EMPTY
                Collection::class.java -> emptyList<String>()
                WorkerParameters.RuntimeExtras::class.java -> WorkerParameters.RuntimeExtras()
                Int::class.javaPrimitiveType, Int::class.java -> if (intIndex++ == 0) attempt else 0
                Executor::class.java -> executor
                CoroutineContext::class.java -> Dispatchers.Default
                TaskExecutor::class.java -> taskExecutor
                WorkerFactory::class.java -> factory
                ProgressUpdater::class.java -> progressUpdater
                ForegroundUpdater::class.java -> foregroundUpdater
                else -> error("Unexpected WorkerParameters constructor param: $type")
            }
        }.toTypedArray()
        val params = ctor.newInstance(*args) as WorkerParameters
        val pass = async(Dispatchers.Default) { SkillEvolutionWorker(host, params).doWork() }
        // Both service binding and the production client's result handler run on the main looper.
        while (!pass.isCompleted) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(2)
        }
        pass.await()
    }
}
