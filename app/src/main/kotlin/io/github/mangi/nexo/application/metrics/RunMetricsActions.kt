package io.github.mangi.nexo.application.metrics

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import io.github.zhh_lgtm.nexo.metrics.MetricBudgetSpend
import kotlinx.coroutines.flow.Flow
import io.github.zhh_lgtm.nexo.metrics.MetricsBudget
import io.github.mangi.nexo.agent.runtime.AgentMetricsBudgetStore
import java.time.LocalDate
import io.github.zhh_lgtm.nexo.metrics.MetricExchange
import io.github.mangi.nexo.agent.runtime.AgentCnyExchangeStore
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import kotlinx.coroutines.flow.map
import io.github.mangi.nexo.agent.runtime.RoomRunMetricsQueries
import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.agent.runtime.AgentMetricsExport
import io.github.mangi.nexo.agent.runtime.AgentRunMetricsStore
import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.mangi.nexo.agent.runtime.LocalModelMetricSample
import io.github.mangi.nexo.agent.runtime.LocalModelMetricSummary
import io.github.mangi.nexo.agent.runtime.LocalModelMetricsStore
import io.github.mangi.nexo.agent.model.LocalModelRuntimeStateHost
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSnapshot
import io.github.zhh_lgtm.nexo.metrics.RunMetricsPrices
import io.github.zhh_lgtm.nexo.metrics.RunMetricsIngest
import io.github.zhh_lgtm.nexo.metrics.RunMetricsQueries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn

/** Android composition boundary for run metrics. Room and SAF are provided by the data module. */
internal object RunMetricsActions {
    fun queries(context: Context): RunMetricsQueries = room(context.applicationContext)

    private fun room(app: Context) = RoomRunMetricsQueries(
        dao = { NexoMetricsDatabase.get(app).dao() },
        withHistory = {
            val database = NexoMetricsDatabase.get(app)
            AgentRunMetricsStore.migrateLegacy(app, database)
            database.dao()
        },
        initialize = { AgentRunMetricsStore.init(app) },
    )

    fun conversationExistsFlow(context: Context, conversationId: String): Flow<Boolean> =
        io.github.mangi.nexo.data.db.NexoDatabase.get(context.applicationContext).conversationDao()
            .conversationExistsFlow(conversationId)
            .catch { emit(false) }
            .flowOn(Dispatchers.IO)

    fun meetingExistsFlow(context: Context, id: String) =
        MeetingRepository.room(context.applicationContext, id).map { it != null }
            .catch { emit(false) }
            .flowOn(Dispatchers.IO)

    fun exchange(context: Context): MetricExchange = AgentCnyExchangeStore(context.applicationContext)

    fun ingest(context: Context): RunMetricsIngest {
        val application = context.applicationContext
        return RunMetricsIngest { AgentRunMetricsStore.enqueue(application, it) }
    }

    suspend fun clear(context: Context) = AgentRunMetricsStore.clear(context.applicationContext)

    suspend fun export(context: Context, destination: Uri, recordIds: List<String>) =
        AgentMetricsExport.export(context.applicationContext, destination, recordIds)

    fun runtimePhases(context: Context, start: Long, end: Long) =
        room(context.applicationContext).runtimePhases(start, end)

    fun budget(context: Context): MetricsBudget = AgentMetricsBudgetStore(context.applicationContext)

    fun budgetSpend(context: Context, today: LocalDate): Flow<MetricBudgetSpend> {
        val exchange = exchange(context)
        return room(context.applicationContext).budgetSpend(today) { exchange.current(it)?.multiplier?.toDouble() }
    }

    fun hardwareHistory(context: Context, ids: Set<String>, provider: String?, model: String?) =
        LocalModelMetricsStore.hardwareHistory(context.applicationContext, ids, provider, model)

    fun localModelSamplesForRuns(context: Context, runIds: List<String>): Flow<List<LocalModelMetricSample>> =
        LocalModelMetricsStore.samplesForRuns(context.applicationContext, runIds)

    fun localModelSummary(context: Context, modelId: String? = null): Flow<LocalModelMetricSummary?> =
        LocalModelMetricsStore.summary(context.applicationContext, modelId = modelId)

    fun liveLocalRuntime(): kotlinx.coroutines.flow.StateFlow<LocalModelRuntimeSnapshot> =
        LocalModelRuntimeStateHost.runtime

    fun prices(context: Context): RunMetricsPrices = AgentTokenPriceStore(context.applicationContext)
}
