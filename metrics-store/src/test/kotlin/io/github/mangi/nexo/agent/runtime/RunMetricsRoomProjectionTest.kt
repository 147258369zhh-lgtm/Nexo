package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.AgentRequestUsage
import io.github.zhh_lgtm.nexo.metrics.AgentRunMetrics
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import io.github.zhh_lgtm.nexo.metrics.MetricChild
import io.github.zhh_lgtm.nexo.metrics.MetricModel
import io.github.zhh_lgtm.nexo.metrics.MetricPhase
import io.github.zhh_lgtm.nexo.metrics.MetricRequest
import io.github.zhh_lgtm.nexo.metrics.MetricRun
import io.github.zhh_lgtm.nexo.metrics.MetricTrace
import org.junit.Assert.assertEquals
import org.junit.Test

class RunMetricsRoomProjectionTest {
    @Test
    fun detailProjectionMapsNestedRecordsAndSortsPhasesById() {
        val usage = AgentRunMetrics(rounds = 2, inputTokens = 20, outputTokens = 8)
        val run = runRecord(usage)
        val price = AgentTokenPrice("rate-v1", "USD", "1", "2", "0.5", null, 100)
        val trace = AgentMetricTraceEntity("record", 4, 35, "request", 2, "provider", true)
        val model = AgentMetricModelEntity("record", 0, "provider", "model", "Model", usage, price, true)
        val child = AgentMetricChildEntity(
            recordId = "record",
            scopeId = "child-scope",
            parentScopeId = "root",
            index = 1,
            kind = "tool",
            parentRound = 2,
            toolCallId = "call-1",
            startedAt = 120,
            completedAt = 180,
            durationMs = 60,
            status = "succeeded",
            revision = 3,
            providerId = "provider",
            modelId = "model",
            name = "Model",
            metrics = usage,
            price = price,
            priceCaptured = true,
        )
        val requestUsage = AgentRequestUsage(inputTokens = 20, billableOutputTokens = 8)
        val request = AgentMetricRequestEntity(
            recordId = "record",
            requestId = "request-1",
            scopeId = "root",
            requestOrder = 7,
            providerId = "provider",
            modelId = "model",
            name = "chat",
            round = 2,
            attempt = 1,
            startedAt = 130,
            startedElapsedMs = 30,
            completedAt = 170,
            completedElapsedMs = 70,
            status = "succeeded",
            httpCode = 200,
            failureCode = "",
            responseMs = 40,
            firstTextMs = 15,
            totalMs = 40,
            usage = requestUsage,
            price = price,
            priceCaptured = true,
        )
        val detail = AgentMetricDetail(
            run = run,
            trace = listOf(trace),
            models = listOf(model),
            children = listOf(child),
            requests = listOf(request),
            phases = listOf(
                RuntimePhaseSample(id = 9, phase = "late", completedAt = 190, elapsedMs = 9, outcome = "SUCCESS"),
                RuntimePhaseSample(id = 2, phase = "early", completedAt = 110, elapsedMs = 2, outcome = "SUCCESS"),
            ),
        )

        val projected = detail.toMetricsView()

        assertEquals(
            MetricRun(
                recordId = "record",
                runId = "run",
                ownerSession = "owner",
                source = "chat",
                operation = "send",
                conversationId = "conversation",
                roomId = "room",
                taskId = "task",
                projectId = "project",
                startedAt = 100,
                updatedAt = 140,
                completedAt = 150,
                durationMs = 50,
                status = "succeeded",
                revision = 4,
                omittedTraceSteps = 1,
                metrics = usage,
                providerId = "provider",
                modelId = "model",
                modelName = "Model",
            ),
            projected.run,
        )
        assertEquals(listOf(MetricTrace("record", 4, 35, "request", 2, "provider", true)), projected.trace)
        assertEquals(listOf(MetricModel("record", 0, "provider", "model", "Model", usage, price, true)), projected.models)
        assertEquals(
            listOf(MetricChild("record", "child-scope", "root", 1, "tool", 2, "call-1", 120, 180,
                60, "succeeded", 3, "provider", "model", "Model", usage, price, true)),
            projected.children,
        )
        assertEquals(
            listOf(MetricRequest("record", "request-1", "root", 7, "provider", "model", "chat", 2, 1,
                130, 30, 170, 70, "succeeded", 200, "", 40, 15, 40, requestUsage, price, true)),
            projected.requests,
        )
        assertEquals(
            listOf(MetricPhase("early", 110, 2, "SUCCESS"), MetricPhase("late", 190, 9, "SUCCESS")),
            projected.phases,
        )
    }

    @Test
    fun overviewProjectionMapsRunModelsAndChildren() {
        val usage = AgentRunMetrics(rounds = 1, inputTokens = 5)
        val price = AgentTokenPrice("rate-v2", "EUR", "0.2", "0.4", null, null, 200)
        val run = runRecord(usage)
        val model = AgentMetricModelEntity("record", 1, "provider-2", "model-2", "Second", usage, price, false)
        val child = AgentMetricChildEntity(
            recordId = "record", scopeId = "child", parentScopeId = "root", index = 0, kind = "subagent",
            parentRound = null, toolCallId = "", startedAt = 101, completedAt = null, durationMs = 0,
            status = "running", revision = 1, providerId = "provider-2", modelId = "model-2", name = "Second",
            metrics = usage, price = null, priceCaptured = false,
        )

        val projected = AgentMetricOverview(run, listOf(model), listOf(child)).toMetricsView()

        assertEquals(run.toMetricsView(), projected.run)
        assertEquals(listOf(MetricModel("record", 1, "provider-2", "model-2", "Second", usage, price, false)), projected.models)
        assertEquals(
            listOf(MetricChild("record", "child", "root", 0, "subagent", null, "", 101, null, 0,
                "running", 1, "provider-2", "model-2", "Second", usage, null, false)),
            projected.children,
        )
    }

    private fun runRecord(metrics: AgentRunMetrics) = AgentRunMetricsRecord(
        recordId = "record",
        runId = "run",
        ownerSession = "owner",
        source = "chat",
        operation = "send",
        conversationId = "conversation",
        roomId = "room",
        taskId = "task",
        projectId = "project",
        startedAt = 100,
        updatedAt = 140,
        completedAt = 150,
        durationMs = 50,
        status = "succeeded",
        revision = 4,
        omittedTraceSteps = 1,
        metrics = metrics,
        providerId = "provider",
        modelId = "model",
        modelName = "Model",
    )
}
