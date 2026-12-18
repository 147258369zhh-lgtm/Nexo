package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.mangi.nexo.agent.model.AgentLoop
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.AgentProviderClient
import io.github.mangi.nexo.agent.model.AgentRunBudgetGuard
import io.github.mangi.nexo.agent.model.AgentTraceFormatter
import io.github.mangi.nexo.agent.model.BudgetedAgentProvider
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.kernel.api.intersect
import io.github.zhh_lgtm.nexo.run.RunSettlement
import org.json.JSONArray
import org.json.JSONObject

/** Coroutine-native auxiliary model-task executor extracted from [AgentRuntimeRunExecutor], zero `runBlocking`. */
internal class ModelTaskRunExecutor(
    private val modelTaskProvider: (ModelConfig) -> AgentProviderClient,
    private val acceptEvent: (AgentRuntimeSession, AgentEvent) -> Unit,
    private val persistArtifacts: suspend (AgentRuntimeWire.RunRequest, AgentRuntimeWire.RunResult, List<AgentEvent>) -> Unit,
) {
    suspend fun execute(
        session: AgentRuntimeSession,
        request: AgentRuntimeWire.RunRequest,
    ): AgentRuntimeRunExecutor.Outcome {
        val controller = session.controller
        var response: io.github.mangi.nexo.agent.model.AgentModelResponse.Text? = null
        val result = try {
            val kind = RuntimeModelTasks.kind(request)
            require(request.history.isEmpty()) { "MODEL_TASK_HISTORY_NOT_ALLOWED" }
            require(request.images.isEmpty() || kind == RuntimeModelTaskKind.NOTEPAD && request.config.supportsImageInput && request.images.size <= 4) {
                "MODEL_TASK_IMAGES_NOT_ALLOWED"
            }
            require(request.prompt.length in 1..64_000 && request.config.systemPrompt.length in 1..16_000) {
                "MODEL_TASK_INPUT_INVALID"
            }
            controller.throwIfCancelled()
            session.beginExecution()
            session.prepareInput(request)
            val config = RuntimeModelTasks.restrictedConfig(request.config, request.config.systemPrompt)
            val budget = (session.executionRequest?.budget ?: NexoRunMapper.fromLegacy(request).request.budget)
                .intersect(RunBudget(hardDurationMs = kind.timeoutMs))
            val guard = AgentRunBudgetGuard(budget)
            val messages = JSONArray()
                .put(JSONObject().put("role", "system").put("content", config.systemPrompt))
                .put(
                    if (request.images.isEmpty()) JSONObject().put("role", "user").put("content", request.prompt)
                    else AgentConversationCodec.userMessage(request.prompt, request.images),
                )
            val transcript = JSONArray()
            fun event(value: AgentEvent) { acceptEvent(session, value) }
            session.telemetry?.modelAttempt(config)
            event(AgentEvent.RunStarted(0, 0, 0, false))
            val loop = AgentLoop(
                config = config, messages = messages, tools = JSONArray(),
                provider = BudgetedAgentProvider.wrap(modelTaskProvider(config)),
                toolExecutor = AgentToolProtocol.ToolExecutor { error("MODEL_TASK_TOOLS_FORBIDDEN") },
                runController = controller, traceFormatter = AgentTraceFormatter(), onEvent = ::event,
                sessionId = request.effectiveModelSessionId, transcript = transcript, systemCount = 1,
                operationId = request.runId, onContextSnapshot = session::updateContext,
                onTranscript = session::updateTranscript, purpose = kind.purpose,
                metricsScope = session.telemetry?.scope, budgetGuard = guard,
            )
            val completed = guard.watch(controller).use {
                loop.run().also { guard.checkDuration(); controller.throwIfCancelled() }
            }
            response = io.github.mangi.nexo.agent.model.AgentModelResponse.Text(
                completed.content,
                contextSnapshot = loop.contextSnapshot(),
                reasoningContent = completed.reasoningContent,
                transcript = AgentConversationCodec.transcript(transcript, 0, completed.sensitiveToolCallIds),
            )
            AgentRuntimeWire.RunResult(
                request.runId, true, completed.content, reasoningContent = completed.reasoningContent,
                transcript = response.transcript, contextSnapshot = response.contextSnapshot, operation = request.operation,
            )
        } catch (failure: Exception) {
            val cancelled = controller.isUserCancelled || failure is AgentRunCancelledException
            val error = if (cancelled) "已停止" else failure.message ?: "MODEL_TASK_FAILED"
            if (!cancelled) runCatching { acceptEvent(session, AgentEvent.RunFailed(error)) }
            AgentRuntimeWire.RunResult(
                request.runId, false, "", error, transcript = session.transcript,
                failureCode = (controller.abortFailure as? AgentModelFailure)?.code ?: (failure as? AgentModelFailure)?.code,
                contextSnapshot = session.contextSnapshot, operation = request.operation,
            )
        }
        val settlement = RunSettlement.settleSuspend(
            surface = RunSettlement.Surface.AUXILIARY,
            result = result, response = response,
            isTerminal = { session.isTerminal }, terminalResult = { session.terminalResult },
            succeeded = AgentRuntimeWire.RunResult::ok, snapshotRequest = { request },
            complete = { attempted, persist -> session.completeSuspend(attempted, persist) },
            persist = { completed, published -> persistArtifacts(completed, published, emptyList()) },
            onPersistFailure = { AndroidAgentLogger.error("Model task result persistence failed: type=${it.safeLogType()}") },
        )
        return AgentRuntimeRunExecutor.Outcome(settlement.result, null, settlement.completedRequest, settlement.response, settlement.shouldUpdateHost)
    }
}
