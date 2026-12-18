package io.github.mangi.nexo.agent.model.runtime

import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelFormat
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRecord
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntime
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSnapshot
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalTextModelSelectionCoordinatorTest {
    @Test
    fun startRegistersBeforeLoadingAndRetainsExistingAutomaticArgumentBehavior() = runBlocking {
        val events = mutableListOf<String>()
        val coordinator = coordinator(
            registerText = { id -> events += "register:$id" },
            loadText = { record, automatic, beforeLoad ->
                events += "load:${record.id}:$automatic"
                beforeLoad()
                events += "engine:${record.id}"
                LocalModelRuntimeSnapshot(recordId = record.id, state = LocalModelRuntimeState.READY)
            },
        )

        val result = coordinator.start(record("text-a"), automatic = true)

        assertEquals(LocalModelRuntimeState.READY, result.state)
        assertEquals(listOf("register:text-a", "load:text-a:false", "engine:text-a"), events)
    }

    @Test
    fun newerStartCancelsOlderStartBeforeEngineLoad() = runBlocking {
        val oldRegistrationStarted = CompletableDeferred<Unit>()
        val releaseOldRegistration = CompletableDeferred<Unit>()
        val engineStarts = mutableListOf<String>()
        val coordinator = coordinator(
            registerText = { id ->
                if (id == "old") {
                    oldRegistrationStarted.complete(Unit)
                    releaseOldRegistration.await()
                }
            },
            loadText = { record, _, beforeLoad ->
                beforeLoad()
                engineStarts += record.id
                LocalModelRuntimeSnapshot(recordId = record.id, state = LocalModelRuntimeState.READY)
            },
        )

        val oldStart = async { coordinator.start(record("old"), automatic = false) }
        oldRegistrationStarted.await()
        coordinator.start(record("new"), automatic = false)
        releaseOldRegistration.complete(Unit)

        var oldStartWasCancelled = false
        try {
            oldStart.await()
        } catch (_: CancellationException) {
            oldStartWasCancelled = true
        }
        assertTrue(oldStartWasCancelled)
        assertEquals(listOf("new"), engineStarts)
    }

    @Test
    fun selectingAlreadyRegisteredBuiltInReadsRevisionAndSkipsRegistration() = runBlocking {
        val events = mutableListOf<String>()
        val coordinator = coordinator(
            registerText = { id -> events += "register:$id" },
            readSelectionRevision = { events += "read-revision"; 42L },
            selectBuiltInRuntime = { id, revision -> events += "select:$id:$revision" },
        )

        coordinator.setAsPrimary(
            record(
                id = "bound-model",
                runtime = LocalModelRuntime.BUILT_IN_LITERT_LM,
                boundProviderId = "nexo-local-runtime",
                boundModelSelectionId = "bound-model",
            ),
        )

        assertEquals(listOf("read-revision", "select:bound-model:42"), events)
    }

    @Test
    fun selectingUnregisteredModelRegistersBeforePromotingWithCapturedRevision() = runBlocking {
        val events = mutableListOf<String>()
        val coordinator = coordinator(
            registerText = { id -> events += "register:$id" },
            readSelectionRevision = { events += "read-revision"; 17L },
            selectBuiltInRuntime = { id, revision -> events += "select:$id:$revision" },
        )

        coordinator.setAsPrimary(record("pending-model", runtime = LocalModelRuntime.BUILT_IN_PENDING))

        assertEquals(listOf("read-revision", "register:pending-model", "select:pending-model:17"), events)
    }

    private fun coordinator(
        registerText: suspend (String) -> Any? = {},
        loadText: suspend (LocalModelRecord, Boolean, suspend () -> Unit) -> LocalModelRuntimeSnapshot =
            { record, _, beforeLoad ->
                beforeLoad()
                LocalModelRuntimeSnapshot(recordId = record.id, state = LocalModelRuntimeState.READY)
            },
        readSelectionRevision: suspend () -> Long = { 1L },
        selectBuiltInRuntime: suspend (String, Long) -> Any? = { _, _ -> },
    ) = LocalTextModelSelectionCoordinator(
        registerText = registerText,
        loadText = loadText,
        readSelectionRevision = readSelectionRevision,
        selectBuiltInRuntime = selectBuiltInRuntime,
    )

    private fun record(
        id: String,
        runtime: LocalModelRuntime = LocalModelRuntime.EXTERNAL_OPENAI_COMPATIBLE,
        boundProviderId: String? = null,
        boundModelSelectionId: String? = null,
    ) = LocalModelRecord(
        id = id,
        displayName = id,
        fileName = "$id.litertlm",
        format = LocalModelFormat.LITERT_LM,
        sizeBytes = 1L,
        sha256 = "hash-$id",
        runtime = runtime,
        boundProviderId = boundProviderId,
        boundModelSelectionId = boundModelSelectionId,
    )
}
