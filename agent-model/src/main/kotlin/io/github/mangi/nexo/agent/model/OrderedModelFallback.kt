package io.github.mangi.nexo.agent.model

import java.util.concurrent.CancellationException

enum class ModelFailureKind { NETWORK, AUTHENTICATION, RATE_LIMIT, SERVER, INVALID_REQUEST, UNKNOWN }

/** Owns ordered failover within a single run before any response or tool result has been committed. */
object OrderedModelFallback {
    class Progress {
        var canRestart: Boolean = true
            private set
        var lastRound: Int = 0
            private set

        fun roundStarted(round: Int) { lastRound = maxOf(lastRound, round) }
        fun observeContent(chars: Int) { if (chars > 0) commitProgress() }
        fun commitProgress() { canRestart = false }
    }

    data class Attempt(val previousRound: Int, val index: Int, val count: Int, val failureKind: ModelFailureKind)

    inline fun <Config, Requirements, Response, Failure : Exception> run(
        primary: Config,
        trackedFailureType: Class<Failure>,
        progress: Progress,
        eligibleRun: () -> Boolean,
        hasTranscript: (Failure) -> Boolean,
        routeRequirements: () -> Requirements,
        loadCandidates: (Requirements) -> List<Config>,
        onLookupFailure: (Exception) -> Unit,
        onFallback: (Attempt) -> Unit,
        constrainAlternate: (Config) -> Config,
        allowMidTaskContinuation: Boolean = false,
        complete: (Config, orderedFallback: Boolean) -> Response,
    ): Response {
        val initialFailure = try {
            return complete(primary, false)
        } catch (failure: Exception) {
            val tracked = trackedFailureType.takeIf { it.isInstance(failure) }?.cast(failure) ?: throw failure
            val canFailover = eligibleRun() && canTryNext(tracked.cause) &&
                (allowMidTaskContinuation || (progress.canRestart && !hasTranscript(tracked)))
            if (!canFailover) throw tracked
            tracked
        }
        // Preparing requirements and reading the stored configuration have distinct failure handling.
        val requirements = routeRequirements()
        val alternates = try {
            loadCandidates(requirements)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            onLookupFailure(failure)
            throw initialFailure
        }
        var lastFailure = initialFailure
        for ((index, alternate) in alternates.withIndex()) {
            val canFailover = eligibleRun() && canTryNext(lastFailure.cause) &&
                (allowMidTaskContinuation || (progress.canRestart && !hasTranscript(lastFailure)))
            if (!canFailover) throw lastFailure
            onFallback(Attempt(progress.lastRound, index + 1, alternates.size, classify(lastFailure.cause)))
            val config = constrainAlternate(alternate)
            try {
                return complete(config, true)
            } catch (failure: Exception) {
                lastFailure = trackedFailureType.takeIf { it.isInstance(failure) }?.cast(failure) ?: throw failure
            }
        }
        throw lastFailure
    }

    /** A provider rejecting authentication is safe to skip in an explicitly configured order. */
    fun canTryNext(cause: Throwable?): Boolean = when (classify(cause)) {
        ModelFailureKind.NETWORK, ModelFailureKind.RATE_LIMIT, ModelFailureKind.SERVER -> true
        ModelFailureKind.AUTHENTICATION -> (cause as? AgentModelFailure)?.code in setOf("HTTP_401", "PROVIDER_AUTH_FAILED")
        ModelFailureKind.INVALID_REQUEST, ModelFailureKind.UNKNOWN -> false
    }

    /** Retry exhaustion wraps the classified failure; quota/permission and unknown errors stay permanent. */
    fun classify(cause: Throwable?): ModelFailureKind {
        var failure = cause as? AgentModelFailure ?: return ModelFailureKind.UNKNOWN
        repeat(8) {
            val original = failure.cause as? AgentModelFailure
            if (original != null && original.code == failure.code) failure = original
        }
        if (failure.code in setOf("PROVIDER_AUTH_FAILED", "HTTP_401", "HTTP_403")) return ModelFailureKind.AUTHENTICATION
        if (!failure.retryable) return ModelFailureKind.INVALID_REQUEST
        return when (failure.code) {
            "MODEL_CONNECTION_FAILED", "MODEL_TIMEOUT", "STREAM_INCOMPLETE", "HTTP_408" -> ModelFailureKind.NETWORK
            "HTTP_429" -> ModelFailureKind.RATE_LIMIT
            "HTTP_500", "HTTP_502", "HTTP_503", "HTTP_504", "HTTP_524", "HTTP_529", "PROVIDER_STREAM_ERROR" -> ModelFailureKind.SERVER
            else -> ModelFailureKind.UNKNOWN
        }
    }
}
