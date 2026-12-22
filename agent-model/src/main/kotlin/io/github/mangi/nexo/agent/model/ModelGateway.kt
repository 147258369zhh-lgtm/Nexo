package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.ModelPool
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import io.github.mangi.nexo.data.provider.PublicModelChannels
import java.util.concurrent.CancellationException

data class ModelSwitch(
    val fromProvider: String, val fromModel: String,
    val toProvider: String, val toModel: String,
    val reason: String, val retryAfterMs: Long,
    val index: Int, val count: Int,
)

/** Process-wide breaker. Keys contain no credentials and never leave this process. */
class ModelCircuit(
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val cooldownMs: Long = 180_000L,
) {
    private val states = PassiveCooldown<Triple<String, String, String>>(cooldownMs)
    fun key(config: ModelConfig) = Triple(config.providerId, config.baseUrl, config.model)
    fun remaining(config: ModelConfig) = states.remaining(key(config), now())
    fun acquire(config: ModelConfig) = states.acquire(key(config), now())
    fun release(config: ModelConfig) = states.release(key(config))
    fun succeeded(config: ModelConfig) = states.succeeded(key(config), now())
    fun failed(config: ModelConfig, failure: AgentModelFailure) = states.failed(key(config), failure, now())
}

/** One logical request. Never restarts a run or replays tools from earlier rounds. */
class ModelGateway(@PublishedApi internal val circuit: ModelCircuit = ModelCircuit()) {
    class Attempt {
        var observedThinking = false
            private set
        var localGatewayError = false
            private set
        private var replayBlocked = false
        private var callbackFailed = false
        fun emit(event: ProviderEvent, forward: (ProviderEvent) -> Unit) {
            if (event == ProviderEvent.RequestStarted) {
                observedThinking = false
                localGatewayError = false
            }
            if (event is ProviderEvent.ResponseHeaders) localGatewayError = event.localGatewayError
            if (event is ProviderEvent.Usage && (event.usage.reasoningTokens ?: 0) > 0 ||
                event is ProviderEvent.BlockDelta && event.kind == AssistantBlockKind.THINKING && event.delta.isNotBlank() ||
                event is ProviderEvent.BlockEnd && event.kind == AssistantBlockKind.THINKING && event.content.isNotBlank()
            ) observedThinking = true
            if (event is ProviderEvent.HostedToolStarted || event is ProviderEvent.HostedToolFinished ||
                event is ProviderEvent.Completed && AssistantStopReason.fromWireValue(event.reason) == AssistantStopReason.CONTENT_FILTER
            ) replayBlocked = true
            try {
                forward(event)
            } catch (failure: Exception) {
                callbackFailed = true
                throw failure
            }
        }

        fun classify(error: Exception): AgentModelFailure {
            if (error is CancellationException || error is RunStopSignal || Thread.currentThread().isInterrupted ||
                replayBlocked || callbackFailed
            ) throw error
            val failure = AgentModelFailure.transport(error) ?: throw error
            if (failure.code !in codes && !failure.isPassiveFailure) throw error
            return failure
        }

        companion object {
            private val codes = setOf(
                "HTTP_403", "HTTP_429", "HTTP_502", "HTTP_503", "HTTP_408", "HTTP_504",
                "MODEL_TIMEOUT", "MODEL_CONNECTION_FAILED", "STREAM_INCOMPLETE", "MODEL_EMPTY_RESPONSE",
                "MODEL_CONFIGURATION_INVALID", "PROVIDER_AUTH_FAILED", "IMAGE_MODEL_IS_NOT_CHAT",
            )
        }
    }

    @PublishedApi internal fun cooling(config: ModelConfig) = circuit.remaining(config)
    @PublishedApi internal fun candidates(primary: ModelConfig, pool: List<ModelConfig>, tools: Boolean) =
        pool.distinctBy(circuit::key).filter {
            circuit.key(it) != circuit.key(primary) && !it.isEmbeddedLocalTextModel() && !PublicModelChannels.isPublic(it.providerId) &&
                (!tools || it.supportsTools) && circuit.remaining(it) == 0L
        }

    fun validate(config: ModelConfig) {
        try {
            config.validate()
        } catch (e: Exception) {
            if (e is CancellationException || e is RunStopSignal || e is AgentModelFailure) throw e
            if (e !is IllegalArgumentException && e !is IllegalStateException) throw e
            throw AgentModelFailure("MODEL_CONFIGURATION_INVALID", false, e.message.orEmpty(), e)
        }
    }

    inline fun execute(
        request: ProviderRequest,
        group: ModelPool,
        onDeviceOnly: Boolean,
        pool: () -> List<ModelConfig>,
        checkStop: () -> Unit,
        selectAccount: (ProviderRequest) -> ProviderRequest?,
        failedAccount: (ProviderRequest, AgentModelFailure) -> Unit,
        onAttempt: (ModelConfig) -> Unit,
        noinline onEvent: (ProviderEvent) -> Unit,
        releaseAccount: () -> Unit = {},
        succeededAccount: (ProviderRequest) -> Unit = {},
        send: (ProviderRequest, (ProviderEvent) -> Unit) -> ProviderResponse,
    ): ProviderResponse {
        val primary = request.config
        if (primary.isEmbeddedLocalTextModel() && (group != ModelPool.CHAT || request.purpose != ProviderRequestPurpose.CHAT)) {
            checkStop()
            throw AgentModelFailure("BACKGROUND_LOCAL_MODEL_DISABLED", false, "后台任务不自动启动本地文字模型。请指定在线模型。")
        }
        val fixed = onDeviceOnly || primary.isEmbeddedLocalTextModel()
        var model = primary
        var alternatives: List<ModelConfig>? = null
        var index = 0
        var last: AgentModelFailure? = null
        var previous = primary
        var started = false
        while (true) {
            checkStop()
            if (fixed || circuit.acquire(model)) {
                try {
                    val candidate = if (index == 0) request else ModelRequestProjection.alternate(request, model)
                    val tried = mutableSetOf<ModelConfig>()
                    while (true) {
                        checkStop()
                        if (tried.isEmpty()) {
                            try {
                                validate(candidate.config)
                            } catch (failure: AgentModelFailure) {
                                checkStop()
                                last = Attempt().classify(failure)
                                if (fixed) throw failure
                                break
                            }
                        }
                        val actual = selectAccount(candidate) ?: break
                        try {
                            if (!tried.add(actual.config)) break
                            checkStop()
                            if (started) {
                                request.onGatewayRetry?.invoke()
                                started = false
                            }
                            if (index > 0 && previous !== model && group == ModelPool.CHAT && request.purpose == ProviderRequestPurpose.CHAT) {
                                request.onModelSwitch?.invoke(ModelSwitch(
                                    previous.providerId, previous.model, model.providerId, model.model,
                                    last?.code ?: "MODEL_COOLING", cooling(previous), index, alternatives.orEmpty().size,
                                ))
                            }
                            previous = model
                            onAttempt(model)
                            val attempt = Attempt()
                            try {
                                val response = send(actual.copy(gatewayManaged = true)) { event ->
                                    if (event == ProviderEvent.RequestStarted) started = true
                                    attempt.emit(event, onEvent)
                                }
                                checkStop()
                                if (ModelRequestProjection.isEmpty(response) &&
                                    !RelayEmptyCompletion.deferToThinkingRecovery(
                                        actual.purpose, response, actual.thinkingRecovery, attempt.observedThinking,
                                    )
                                ) {
                                    throw AgentModelFailure("MODEL_EMPTY_RESPONSE", false, "模型返回了空回复。")
                                }
                                succeededAccount(actual)
                                if (!fixed) circuit.succeeded(model)
                                return response
                            } catch (failure: Exception) {
                                checkStop()
                                last = attempt.classify(failure)
                                if (fixed) throw last
                                if (!actual.config.gatewayAuthentication || !attempt.localGatewayError) {
                                    failedAccount(actual, last)
                                    if (!actual.config.hasPinnedAccount()) circuit.failed(model, last)
                                }
                                if (last.code == "MODEL_CONFIGURATION_INVALID") break
                            }
                        } finally {
                            releaseAccount()
                        }
                    }
                } finally {
                    if (!fixed) circuit.release(model)
                }
            }
            checkStop()
            val options = alternatives ?: candidates(primary, pool(), request.effectiveTools.length() > 0)
                .also { alternatives = it }
            if (index >= options.size) {
                val error = last
                throw AgentModelFailure(
                    error?.code ?: "MODEL_COOLING", false,
                    error?.message ?: "模型正在冷却，暂时没有可用的备用模型。请稍后重试。", error,
                    retryAfterMs = error?.retryAfterMs ?: cooling(primary),
                )
            }
            model = options[index++]
        }
    }
}

@PublishedApi
internal fun ModelConfig.hasPinnedAccount(): Boolean = gatewayAuthentication && (
    '@' in model.substringBefore('/', "") || customHeaders.any {
        (it.name.equals("X-Magpie-Account", true) || it.name.equals("X-Nexo-Account", true)) && it.value.isNotBlank()
    }
)
