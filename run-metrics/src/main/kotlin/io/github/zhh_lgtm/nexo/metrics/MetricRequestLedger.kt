package io.github.zhh_lgtm.nexo.metrics

/** Records bounded facts for each provider HTTP request made during one run scope. */
class MetricRequestLedger(
    private val scopeId: String,
    private val wallClock: () -> Long,
    private val elapsed: () -> Long,
) {
    private data class OpenRequest(
        var request: AgentMetricRequest,
    )

    private val requests = mutableListOf<OpenRequest>()
    private val nextAttemptByRound = mutableMapOf<Int, Int>()
    private var nextOrder = 0L

    fun start(
        round: Int,
        providerId: String,
        modelId: String,
        name: String,
        price: AgentTokenPrice?,
        priceCaptured: Boolean,
    ): Boolean {
        if (requests.size >= MAX_REQUESTS_PER_SCOPE) return false
        val previous = requests.lastOrNull { it.request.round == round }
        if (previous?.request?.status == AgentMetricStatus.RUNNING) {
            val failed = (previous.request.httpCode ?: 0) >= 400
            close(previous, if (failed) AgentMetricStatus.FAILED else AgentMetricStatus.INTERRUPTED,
                if (failed) "request_failed" else "request_interrupted")
        }
        val attempt = nextAttemptByRound.remove(round) ?: ((previous?.request?.attempt ?: 0) + 1)
        val now = elapsed()
        requests += OpenRequest(AgentMetricRequest(
            requestId = "${scopeId.ifBlank { "root" }}:$nextOrder",
            scopeId = scopeId,
            order = nextOrder++,
            providerId = providerId.take(128),
            modelId = modelId.take(128),
            name = name.ifBlank { modelId }.filterNot(Char::isISOControl).take(128),
            round = round.takeIf { it > 0 },
            attempt = attempt,
            startedAt = wallClock().coerceAtLeast(0L),
            startedElapsedMs = now,
            completedAt = null,
            completedElapsedMs = null,
            status = AgentMetricStatus.RUNNING,
            httpCode = null,
            failureCode = "",
            responseMs = null,
            firstTextMs = null,
            totalMs = null,
            usage = AgentRequestUsage(),
            price = price,
            priceCaptured = priceCaptured,
        ))
        return true
    }

    fun responseStarted(round: Int, httpCode: Int, upstreamRouteLabel: String?, gatewayProviderId: String): Boolean =
        update(round) { open ->
            val now = elapsed()
            val name = open.request.name
            val enrichedName = if (
                open.request.providerId == gatewayProviderId && upstreamRouteLabel != null && !name.contains(upstreamRouteLabel)
            ) {
                "$name · $upstreamRouteLabel".filterNot(Char::isISOControl).take(128)
            } else {
                name
            }
            open.request = open.request.copy(
                name = enrichedName,
                httpCode = httpCode.takeIf { it in 100..599 },
                responseMs = (now - open.request.startedElapsedMs).coerceAtLeast(0L),
            )
        }

    fun firstText(round: Int): Boolean = update(round) { open ->
        if (open.request.firstTextMs == null) {
            open.request = open.request.copy(
                firstTextMs = (elapsed() - open.request.startedElapsedMs).coerceAtLeast(0L),
            )
        }
    }

    fun usage(round: Int, usage: AgentRequestUsage, localRuntime: LocalRuntimeMetrics?): Boolean =
        update(round) { open ->
            open.request = open.request.copy(usage = usage, localRuntime = localRuntime)
        }

    fun assistantReceived(round: Int): Boolean = finishRequest(round, AgentMetricStatus.SUCCEEDED, "")

    fun retryScheduled(round: Int, attempt: Int, reasonCode: String): Boolean {
        val failed = finishRequest(round, AgentMetricStatus.FAILED, reasonCode)
        nextAttemptByRound[round + 1] = attempt.coerceAtLeast(0) + 1
        return failed
    }

    fun runFailed(): Boolean = finishLatest(AgentMetricStatus.FAILED, "run_failed")

    fun finish(ok: Boolean, cancelled: Boolean, interrupted: Boolean = false): Boolean {
        val status = when {
            cancelled -> AgentMetricStatus.CANCELLED
            interrupted || ok -> AgentMetricStatus.INTERRUPTED
            else -> AgentMetricStatus.FAILED
        }
        val failureCode = "run_${if (cancelled) "cancelled" else if (interrupted || ok) "interrupted" else "failed"}"
        val openRequests = requests.filter { it.request.status == AgentMetricStatus.RUNNING }
        openRequests.forEach { close(it, status, failureCode) }
        return openRequests.isNotEmpty()
    }

    fun snapshot(): List<AgentMetricRequest> = requests.map { it.request }

    private fun update(round: Int, block: (OpenRequest) -> Unit): Boolean {
        val open = requests.asReversed().firstOrNull {
            it.request.round == round && it.request.status == AgentMetricStatus.RUNNING
        } ?: return false
        val before = open.request
        block(open)
        return open.request != before
    }

    private fun finishRequest(round: Int, status: String, failureCode: String): Boolean {
        val open = requests.asReversed().firstOrNull { it.request.round == round } ?: return false
        if (open.request.status != AgentMetricStatus.RUNNING) return false
        close(open, status, failureCode)
        return true
    }

    private fun finishLatest(status: String, failureCode: String): Boolean {
        val open = requests.asReversed().firstOrNull { it.request.status == AgentMetricStatus.RUNNING } ?: return false
        close(open, status, failureCode)
        return true
    }

    private fun close(open: OpenRequest, status: String, failureCode: String) {
        val now = elapsed()
        open.request = open.request.copy(
            completedAt = wallClock().coerceAtLeast(open.request.startedAt),
            completedElapsedMs = now,
            totalMs = (now - open.request.startedElapsedMs).coerceAtLeast(0L),
            status = status,
            failureCode = safeCode(failureCode),
        )
    }

    private fun safeCode(value: String): String = value.takeIf { it.matches(SAFE_CODE) }.orEmpty()

    companion object {
        const val MAX_REQUESTS_PER_SCOPE = 512
        private val SAFE_CODE = Regex("[A-Za-z0-9_.:-]{1,96}")
    }
}
