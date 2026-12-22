package io.github.mangi.nexo.data.repository

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.agent.capability.NexoToolEffectClassifier
import io.github.zhh_lgtm.nexo.run.AgentRunExecutionIds
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoRunDatabase
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import java.io.Closeable

/** Resolve the current Room helper on each access so process checks also apply after restore. */
class NexoExecutionStore(context: Context) : ExecutionLedger(
    NexoToolEffectClassifier::classify,
    AgentRunExecutionIds::item,
), Closeable {
    private val appContext: Context = context.applicationContext ?: context

    public override val writableDatabase: SupportSQLiteDatabase
        get() = NexoRunDatabase.get(appContext).openHelper.writableDatabase

    public override val readableDatabase: SupportSQLiteDatabase
        get() = NexoRunDatabase.get(appContext).openHelper.readableDatabase

    override fun reconcileAbandonedRuns(now: Long, liveRoots: Set<RunId>) {
        super.reconcileAbandonedRuns(now, liveRoots)
        // The runtime still holds its admission fence. Never acquire the workflow lock inside SQLite.
        InterruptedWorkflowRecovery(appContext, this).reconcile(liveRoots)
    }

    override fun close() = Unit

    companion object {
        const val DATABASE_NAME: String = DatabaseRegistry.RUN_DB_NAME
        const val VERSION: Int = DatabaseRegistry.RUN_DB_VERSION

        @Volatile private var shared: NexoExecutionStore? = null
        fun get(context: Context): NexoExecutionStore {
            val app = context.applicationContext ?: context
            shared?.takeIf { it.appContext === app }?.let { return it }
            return synchronized(this) {
                shared?.takeIf { it.appContext === app } ?: NexoExecutionStore(app).also { shared = it }
            }
        }

        fun closeForTests() {
            synchronized(this) { shared = null }
            NexoRunDatabase.closeForTests()
        }
    }
}
