package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ModelConfig

import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import android.app.Application
import io.github.mangi.nexo.agent.model.*
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RunModelBudgetCoordinatorTest {
    @Test fun ownerApprovalPausesOnlyItsFamilyAndChildSharesTheCommittedIncrease() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val api = NexoRunApplicationApi(store, RuntimeRunRegistry<RuntimeServiceRun>()) {}
            api.configureModelPrices { price() }
            fun startRoot(id: String, controller: AgentRunController): NexoExecutionRecorder {
                lateinit var root: NexoExecutionRecorder
                val wire = AgentRuntimeWire.RunRequest(id, "test", config, emptyList())
                val admission = api.admit(wire, resolveContext = {
                    NexoRunContext(interactiveBudget = RunBudget(hardRounds = 2))
                }) { recorder ->
                    root = recorder
                    recorder.bindController(controller)
                    RuntimeServiceRun(wire, AgentRuntimeSession(id, controller))
                }
                assertTrue(admission is RuntimeRunRegistry.Admission.Accepted)
                root.start()
                return root
            }
            val parent = AgentRunController()
            val child = AgentRunController()
            val independent = AgentRunController()
            val first = startRoot("approval-family", parent)
            val other = startRoot("independent-family", independent)
            val member = api.openChild(first.request.runId, "child", "child", RunBudget(hardRounds = 2), child)
            member.start()
            fun spend(owner: AgentRunController) {
                val port = checkNotNull(owner.modelBudget)
                val ticket = port.reserve(request, false)
                port.settle(ticket, AgentTokenUsage(inputTokens = 1, outputTokens = 1,
                    billingBasis = AgentBillingTokens.OPENAI), true)
            }
            repeat(2) { spend(parent) }
            val workers = java.util.concurrent.Executors.newFixedThreadPool(3)
            try {
                val renewal = workers.submit { spend(parent) }
                val pending = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                val started = java.util.concurrent.CountDownLatch(1)
                val sibling = workers.submit { started.countDown(); spend(child) }
                assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS))
                assertThrows(java.util.concurrent.TimeoutException::class.java) {
                    sibling.get(150, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
                workers.submit { spend(independent) }.get(2, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(1L, store.modelBudgetTotals(other.request.runId).requests)
                assertEquals(2L, store.modelBudgetTotals(first.request.runId).requests)
                assertFalse(renewal.isDone)
                NexoAppControlConfirmation.approve(pending.id)
                renewal.get(3, java.util.concurrent.TimeUnit.SECONDS)
                sibling.get(3, java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(4L, store.modelBudgetTotals(first.request.runId).requests)
                assertEquals(1, store.modelBudgetRequests(member.request.runId).size)
                assertEquals(2, store.find(member.request.runId)!!.request.budget.hardRounds)
                assertEquals(1, store.timeline(first.request.runId).count { it.event.type == RunEventType.BUDGET_INCREASED })
            } finally {
                parent.cancel()
                child.cancel()
                independent.cancel()
                workers.shutdownNow()
                workers.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)
            }
            member.finish(AgentRuntimeWire.RunResult("child", true, "done"), false)
            first.finish(AgentRuntimeWire.RunResult("approval-family", true, "done"), false)
            other.finish(AgentRuntimeWire.RunResult("independent-family", true, "done"), false)
        }
    }

    @Test fun interruptionDuringPendingSettlementDoesNotAbortUnrelatedFamilyMembers() {
        NexoExecutionStore(context).use { store ->
            val run = start(store, RunBudget(hardRounds = 4, costLimitMicros = 1_000))
            val first = AgentRunController()
            val second = AgentRunController()
            val interruptible = object : io.github.zhh_lgtm.nexo.application.api.ModelBudgetStore by store {
                override fun reserveModelRequest(
                    request: io.github.zhh_lgtm.nexo.application.api.ModelBudgetRequest,
                    now: Long,
                ): io.github.zhh_lgtm.nexo.application.api.ModelBudgetRecord {
                    return try {
                        store.reserveModelRequest(request, now)
                    } catch (pending: io.github.zhh_lgtm.nexo.application.api.ModelBudgetDenied) {
                        if (pending.code == "MODEL_COST_PENDING") Thread.currentThread().interrupt()
                        throw pending
                    }
                }
            }
            val coordinator = RunModelBudgetCoordinator(interruptible, { price() }) { _, failure ->
                first.abort(failure)
                second.abort(failure)
            }
            coordinator.bind(first, run)
            coordinator.bind(second, run)
            val ticket = first.modelBudget!!.reserve(request, false)
            val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val waiting = worker.submit<Pair<Throwable?, Boolean>> {
                    val failure = runCatching { second.modelBudget!!.reserve(request, false) }.exceptionOrNull()
                    failure to Thread.currentThread().isInterrupted
                }
                val (failure, interrupted) = waiting.get(2, java.util.concurrent.TimeUnit.SECONDS)
                assertTrue(failure is AgentRunCancelledException)
                assertTrue(interrupted)
                assertFalse(first.isCancelled)
                assertEquals(1L, store.modelBudgetTotals(run).requests)
                first.modelBudget!!.settle(ticket, AgentTokenUsage(inputTokens = 1, outputTokens = 1,
                    billingBasis = AgentBillingTokens.OPENAI), true)
            } finally {
                worker.shutdownNow()
            }
        }
    }

    @Test fun exhaustedModelRequestAllowanceCanBeExtendedTwiceWithoutResettingUsageOrRunIdentity() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val run = RunRequest(RunId("renewable-model-run"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"),
                budget = RunBudget(hardRounds = 1))
            val controller = AgentRunController()
            val recorder = NexoExecutionRecorder(store, run)
            recorder.bindController(controller); recorder.start()
            RunModelBudgetCoordinator(store, { price() }) { _, failure -> controller.abort(failure) }.bind(controller, run.runId)
            val client = BudgetedAgentProvider.wrap(provider(listOf(ProviderEvent.RequestStarted,
                ProviderEvent.Usage(AgentTokenUsage(inputTokens = 1, outputTokens = 1, billingBasis = AgentBillingTokens.OPENAI)))))
            client.complete(request, controller) {}
            repeat(2) {
                val limit = store.find(run.runId)!!.request.budget.hardRounds!!
                while (store.modelBudgetTotals(run.runId).requests < limit) client.complete(request, controller) {}
                val before = store.modelBudgetTotals(run.runId)
                val pendingRequest = async(Dispatchers.Default) { client.complete(request, controller) {} }
                try {
                    val confirmation = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                    assertTrue(confirmation.capabilityId.startsWith("run_budget:extend:"))
                    assertEquals(before.requests, store.modelBudgetTotals(run.runId).requests)
                    NexoAppControlConfirmation.approve(confirmation.id)
                    withTimeout(3_000) { pendingRequest.await() }
                    assertEquals(before.requests + 1, store.modelBudgetTotals(run.runId).requests)
                    assertEquals((before.requests + 1) * 3, store.modelBudgetTotals(run.runId).knownCostMicros)
                    assertEquals(run.runId, store.find(run.runId)!!.request.runId)
                } finally { pendingRequest.cancelAndJoin() }
            }
            assertEquals(2, store.timeline(run.runId).count { it.event.type == RunEventType.BUDGET_INCREASED })
            recorder.finish(AgentRuntimeWire.RunResult("renewable-model-run", true, "done"), false)
        }
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val config = ModelConfig(providerId = "fixture", baseUrl = "https://fixture.invalid", apiKey = "PRIVATE_KEY",
        model = "fixture-model", systemPrompt = "fixture", contextWindow = 128, autoCompactionEnabled = false)
    private val request get() = ProviderRequest(config, JSONArray().put(JSONObject().put("role", "user").put("content", "PRIVATE_PROMPT")), JSONArray())
    private fun start(store: NexoExecutionStore, budget: RunBudget): RunId {
        val run = RunRequest(RunId("priced-run"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"), budget = budget)
        NexoExecutionRecorder(store, run).start()
        return run.runId
    }
    private fun price(currency: String = "USD") = AgentTokenPrice.create(currency, "1", "2", "0.1", "0.2", now = 0)
    private fun provider(events: List<ProviderEvent>, id: String = "fixture") = object : AgentProviderClient {
        override val id = id
        override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS, true, true, false, false, false, false)
        override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
            events.forEach(onEvent)
            return ProviderResponse(JSONObject().put("role", "assistant").put("content", "fixture reply").put("finish_reason", "stop"))
        }
    }

    @Test fun streamedUsageIsMergedAndChargedOnceUsingTheFrozenModelPrice() {
        NexoExecutionStore(context).use { store ->
            val run = start(store, RunBudget(hardRounds = 3, costLimitMicros = 1_000))
            val controller = AgentRunController(); val frozen = price()
            var resolutions = 0
            RunModelBudgetCoordinator(store, { resolutions++; frozen }) { _, failure -> controller.abort(failure) }.bind(controller, run)
            val client = BudgetedAgentProvider.wrap(provider(listOf(ProviderEvent.RequestStarted,
                ProviderEvent.Usage(AgentTokenUsage(inputTokens = 100, billingBasis = AgentBillingTokens.OPENAI)),
                ProviderEvent.Usage(AgentTokenUsage(outputTokens = 10, billingBasis = AgentBillingTokens.OPENAI)))))
            client.complete(request, controller) {}
            assertEquals(120L, store.modelBudgetTotals(run).knownCostMicros)
            val record = store.modelBudgetRequests(run).single()
            assertEquals(frozen.revision, record.request.priceRevision)
            assertEquals(100L, record.settlement?.inputTokens)
            assertEquals(10L, record.settlement?.outputTokens)
            assertEquals(1, resolutions)
            assertFalse(store.modelBudgetRequests(run).toString().contains("PRIVATE_"))
        }
    }

    @Test fun compatibilityRetriesConsumeSeparateSlotsBeforeTheirTransportCanProceed() {
        NexoExecutionStore(context).use { store ->
            val run = start(store, RunBudget(hardRounds = 2))
            val controller = AgentRunController()
            RunModelBudgetCoordinator(store, { null }) { _, failure -> controller.abort(failure) }.bind(controller, run)
            val client = BudgetedAgentProvider.wrap(provider(List(3) { ProviderEvent.RequestStarted }))
            val failure = assertThrows(AgentModelFailure::class.java) { client.complete(request, controller) {} }
            assertEquals("RUN_TOTAL_MODEL_REQUESTS_EXCEEDED", failure.code)
            assertEquals(2L, store.modelBudgetTotals(run).requests)
            assertEquals(0L, store.modelBudgetTotals(run).openRequests)
            assertEquals(2L, store.modelBudgetTotals(run).unknownCharges)
        }
    }

    @Test fun missingUsagePreventsTheNextPricedRequestAndEmbeddedModelsRemainZeroCost() {
        NexoExecutionStore(context).use { store ->
            val run = start(store, RunBudget(hardRounds = 4, costLimitMicros = 1_000))
            val controller = AgentRunController()
            RunModelBudgetCoordinator(store, { price() }) { _, failure -> controller.abort(failure) }.bind(controller, run)
            val local = BudgetedAgentProvider.wrap(provider(listOf(ProviderEvent.RequestStarted), "llama_cpp_gguf_builtin"))
            local.complete(request, controller) {}
            assertEquals(0L, store.modelBudgetTotals(run).knownCostMicros)
            assertEquals(0L, store.modelBudgetTotals(run).unknownCharges)
            val remote = BudgetedAgentProvider.wrap(provider(listOf(ProviderEvent.RequestStarted)))
            remote.complete(request, controller) {}
            val denied = assertThrows(AgentModelFailure::class.java) { remote.complete(request, controller) {} }
            assertEquals("MODEL_COST_UNVERIFIED", denied.code)
            assertEquals(2L, store.modelBudgetTotals(run).requests)
        }
    }

    @Test fun pricedParallelRequestsWaitForSettlementAndCancellationReleasesTheirWait() = runBlocking {
        NexoExecutionStore(context).use { store ->
            val run = start(store, RunBudget(hardRounds = 4, costLimitMicros = 1_000))
            val first = AgentRunController(); val second = AgentRunController()
            val coordinator = RunModelBudgetCoordinator(store, { price() }) { _, failure -> first.abort(failure); second.abort(failure) }
            coordinator.bind(first, run); coordinator.bind(second, run)
            val ticket = first.modelBudget!!.reserve(request, false)
            val waiting = async(Dispatchers.Default) { runCatching { second.modelBudget!!.reserve(request, false) } }
            try {
                delay(80)
                assertFalse(waiting.isCompleted)
                second.cancel()
                assertTrue(withTimeout(2_000) { waiting.await() }.isFailure)
                assertEquals(1L, store.modelBudgetTotals(run).requests)
                first.modelBudget!!.settle(ticket, AgentTokenUsage(inputTokens = 1, outputTokens = 1, billingBasis = AgentBillingTokens.OPENAI), true)
                assertEquals(3L, store.modelBudgetTotals(run).knownCostMicros)
            } finally { second.cancel(); waiting.cancelAndJoin() }
        }
    }

    @Test fun missingPriceStopsBeforeEnteringTheProvider() {
        NexoExecutionStore(context).use { store ->
            val run = start(store, RunBudget(hardRounds = 4, costLimitMicros = 100))
            val controller = AgentRunController()
            RunModelBudgetCoordinator(store, { null }) { _, failure -> controller.abort(failure) }.bind(controller, run)
            var entered = false
            val delegate = object : AgentProviderClient by provider(emptyList()) {
                override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                    entered = true; error("must not send")
                }
            }
            val error = assertThrows(AgentModelFailure::class.java) { BudgetedAgentProvider.wrap(delegate).complete(request, controller) {} }
            assertEquals("MODEL_COST_PRICE_REQUIRED", error.code)
            assertFalse(entered)
            assertEquals(0L, store.modelBudgetTotals(run).requests)
        }
    }

    @Test fun compactionAndFallbackUseTheSameRequestBudgetAndPrices() {
        NexoExecutionStore(context).use { store ->
            val run = start(store, RunBudget(hardRounds = 2, costLimitMicros = 100_000))
            val controller = AgentRunController()
            RunModelBudgetCoordinator(store, { price() }) { _, failure -> controller.abort(failure) }.bind(controller, run)
            val delegate = provider(listOf(ProviderEvent.RequestStarted,
                ProviderEvent.Usage(AgentTokenUsage(inputTokens = 1, outputTokens = 1, billingBasis = AgentBillingTokens.OPENAI))))
            val summary = kotlinx.coroutines.runBlocking {
                AgentContextSummarizer(config.copy(contextWindow = 4_096), delegate, controller, false).summarize(
                    listOf(ConversationMessage("user", "fixture history")))
            }
            assertEquals("fixture reply", summary)
            val wrapped = BudgetedAgentProvider.wrap(delegate)
            wrapped.complete(request.copy(config = config.copy(model = "backup-model"), purpose = ProviderRequestPurpose.FALLBACK), controller) {}
            val records = store.modelBudgetRequests(run)
            assertEquals(listOf("COMPACTION", "FALLBACK"), records.map { it.request.purpose })
            assertEquals("backup-model", records.last().request.modelId)
            assertEquals(6L, store.modelBudgetTotals(run).knownCostMicros)
            assertEquals("RUN_TOTAL_MODEL_REQUESTS_EXCEEDED", assertThrows(AgentModelFailure::class.java) {
                wrapped.complete(request, controller) {}
            }.code)
        }
    }

    @Test fun roundingNeverUnderstatesFractionalMicroCostsAndPricesRemainFrozenAcrossRequests() {
        NexoExecutionStore(context).use { store ->
            val run = start(store, RunBudget(hardRounds = 3))
            val controller = AgentRunController()
            var nextPrice = AgentTokenPrice.create("USD", "0.1", "0.1", "0.1", "0.1", now = 0)
            var resolved = 0
            RunModelBudgetCoordinator(store, { resolved++; nextPrice }) { _, failure -> controller.abort(failure) }.bind(controller, run)
            val client = BudgetedAgentProvider.wrap(provider(listOf(ProviderEvent.RequestStarted,
                ProviderEvent.Usage(AgentTokenUsage(inputTokens = 1, outputTokens = 0, billingBasis = AgentBillingTokens.OPENAI)))))
            client.complete(request, controller) {}
            nextPrice = price()
            client.complete(request, controller) {}
            assertEquals(1, resolved)
            assertEquals(2L, store.modelBudgetTotals(run).knownCostMicros)
            assertTrue(store.modelBudgetRequests(run).all { it.request.inputRate == "0.1" })
        }
    }

    @Test fun insufficientReservationAndMissingWindowNeverEnterTheProvider() {
        for ((window, code) in listOf(128 to "RUN_COST_RESERVATION_EXCEEDED", null to "MODEL_COST_RESERVATION_REQUIRED")) {
            NexoExecutionStore(context).use { store ->
                val run = RunRequest(RunId("bounded-$code"), RunSource.CHAT, RunMode.CHAT, HostId("native-android"),
                    budget = RunBudget(hardRounds = 4, costLimitMicros = 100))
                NexoExecutionRecorder(store, run).start()
                val controller = AgentRunController()
                RunModelBudgetCoordinator(store, { price() }) { _, failure -> controller.abort(failure) }.bind(controller, run.runId)
                var entered = false
                val delegate = object : AgentProviderClient by provider(emptyList()) {
                    override fun complete(request: ProviderRequest, runController: AgentRunController, onEvent: (ProviderEvent) -> Unit): ProviderResponse {
                        entered = true; error("must not send")
                    }
                }
                val failure = assertThrows(AgentModelFailure::class.java) {
                    BudgetedAgentProvider.wrap(delegate).complete(request.copy(config = config.copy(contextWindow = window)), controller) {}
                }
                assertEquals(code, failure.code)
                assertFalse(entered)
                assertEquals(0L, store.modelBudgetTotals(run.runId).requests)
            }
        }
    }

    @Test fun providerOverrunPreservesReportedCostBeforeStoppingTheFamily() {
        NexoExecutionStore(context).use { store ->
            val run = start(store, RunBudget(hardRounds = 4, costLimitMicros = 1_000))
            val controller = AgentRunController()
            RunModelBudgetCoordinator(store, { price() }) { _, failure -> controller.abort(failure) }.bind(controller, run)
            val client = BudgetedAgentProvider.wrap(provider(listOf(ProviderEvent.RequestStarted,
                ProviderEvent.Usage(AgentTokenUsage(inputTokens = 2_000, outputTokens = 1, billingBasis = AgentBillingTokens.OPENAI)))))
            val failure = assertThrows(AgentModelFailure::class.java) { client.complete(request, controller) {} }
            assertEquals("MODEL_COST_RESERVATION_OVERRUN", failure.code)
            assertEquals(2_002L, store.modelBudgetTotals(run).knownCostMicros)
            assertEquals(0L, store.modelBudgetTotals(run).reservedCostMicros)
            assertEquals(0L, store.modelBudgetTotals(run).openRequests)
            assertTrue(controller.isCancelled)
        }
    }

    @Test fun boundedRealHttpRetryKeepsItsOutputLimitAndSettlesRejectedParametersAtZero() {
        val bodies = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())
        val workers = java.util.concurrent.Executors.newSingleThreadExecutor()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = workers
        server.createContext("/chat/completions") { exchange ->
            bodies += JSONObject(exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) })
            val rejected = bodies.size == 1
            val body = if (rejected) """{"error":{"type":"invalid_request_error","message":"stream_options is not supported"}}"""
                else """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}],"usage":{"prompt_tokens":10,"completion_tokens":2}}"""
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (rejected) 400 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            NexoExecutionStore(context).use { store ->
                val run = start(store, RunBudget(hardRounds = 4, costLimitMicros = 1_000))
                val controller = AgentRunController()
                RunModelBudgetCoordinator(store, { price() }) { _, failure -> controller.abort(failure) }.bind(controller, run)
                val result = BudgetedAgentProvider.wrap(OpenAiChatCompletionsProvider).complete(
                    request.copy(config = config.copy(baseUrl = "http://127.0.0.1:${server.address.port}")), controller) {}
                assertEquals("ok", result.assistantMessage.getString("content"))
                assertEquals(2, bodies.size)
                assertTrue(bodies.all { it.getLong("max_tokens") == 128L })
                assertEquals(listOf(0L, 14L), store.modelBudgetRequests(run).map { it.settlement?.costMicros })
                assertEquals(14L, store.modelBudgetTotals(run).knownCostMicros)
                assertEquals(0L, store.modelBudgetTotals(run).openRequests)
            }
        } finally { server.stop(0); workers.shutdownNow() }
    }
}
