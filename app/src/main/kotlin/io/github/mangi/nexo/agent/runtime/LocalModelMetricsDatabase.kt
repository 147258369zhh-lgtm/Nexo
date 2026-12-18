package io.github.mangi.nexo.agent.runtime

import android.content.Context
import androidx.annotation.VisibleForTesting
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoMetricsDatabase

internal class LocalModelMetricsDatabase private constructor(
    private val backing: NexoMetricsDatabase,
) {
    fun dao(): LocalModelMetricsDao = backing.localModelMetricsDao()

    fun runInTransaction(body: () -> Unit) = backing.runInTransaction(Runnable { body() })

    val openHelper get() = backing.openHelper

    companion object {
        const val NAME: String = DatabaseRegistry.METRICS_DB_NAME

        fun get(context: Context): LocalModelMetricsDatabase =
            LocalModelMetricsDatabase(NexoMetricsDatabase.get(context))

        @VisibleForTesting
        internal fun closeForTests() = NexoMetricsDatabase.closeForTests()
    }
}
