package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.os.Bundle
import android.os.Message
import android.os.Messenger
import android.os.Looper
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeClientReceiversTest {
    @get:Rule val temp = TemporaryFolder()

    private fun query(data: Bundle): AgentRuntimeClient.ActiveRunsQuery {
        var answer: AgentRuntimeClient.ActiveRunsQuery? = null
        val handler = RuntimeActiveRunsHandler { answer = it }
        handler.handleMessage(Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS_RESPONSE).also { it.data = data })
        return requireNotNull(answer)
    }

    @Test fun malformedReportsDoNotClaimTheRuntimeIsIdle() {
        fun rows(vararg ids: String) = Bundle().apply {
            putParcelableArrayList("active_runs", ArrayList(ids.map(AgentRuntimeWire::ackBundle)))
        }
        for (data in listOf(Bundle(), rows(""), rows("one", ""), rows("one", "one"))) {
            assertSame(AgentRuntimeClient.ActiveRunsQuery.Unavailable, query(data))
        }
        assertEquals(emptySet<String>(), (query(rows()) as AgentRuntimeClient.ActiveRunsQuery.Known).runIds)
        assertEquals(setOf("legacy"), (query(rows("legacy")) as AgentRuntimeClient.ActiveRunsQuery.Known).runIds)
    }

    @Test fun oversizedSnapshotsAreNotMistakenForACompleteList() {
        val snapshots = List(8) { AgentRuntimeWire.ActiveRunSnapshot("run-$it", "large".repeat(10_000)) }
        val reply = AgentRuntimeWire.activeRunsToBundle(snapshots)
        assertTrue(AgentRuntimeWire.measureBundleBytes(reply) <= 240 * 1024)
        assertTrue(AgentRuntimeWire.activeRunsFromBundle(reply).size < snapshots.size)
        assertSame(AgentRuntimeClient.ActiveRunsQuery.Unavailable, query(reply))
        val firstTooLarge = AgentRuntimeWire.activeRunsToBundle(listOf(
            AgentRuntimeWire.ActiveRunSnapshot("one", "large".repeat(60_000)),
        ))
        assertTrue(AgentRuntimeWire.measureBundleBytes(firstTooLarge) <= 240 * 1024)
        assertSame(AgentRuntimeClient.ActiveRunsQuery.Unavailable, query(firstTooLarge))
    }

    private fun result() = AgentRuntimeWire.toBundle(
        AgentRuntimeWire.RunResult("run", true, "payload".repeat(10_000)), temp.root,
    ).also { assertTrue(AgentWireText.hasDescriptor(it, "complete_result_json")) }

    @Test fun duplicateAndRejectedAttachResultsReleaseTheirDescriptors() {
        var accepted = 0
        fun receiver() = RuntimeAttachHandler("run", null, {}, {}, { bundle ->
            accepted++
            AgentWireText.close(bundle)
        })
        fun deliver(handler: RuntimeAttachHandler) {
            val data = result()
            handler.handleMessage(Message.obtain(null, AgentRuntimeWire.MSG_RESULT).also { it.data = data })
            assertFalse(AgentWireText.hasDescriptor(data, "complete_result_json"))
        }
        val first = receiver()
        deliver(first)
        deliver(first)
        val rejected = receiver()
        rejected.handleMessage(Message.obtain(null, AgentRuntimeWire.MSG_ATTACH_RUN_RESPONSE).apply {
            data = AgentRuntimeWire.attachRunResponseBundle("run", false)
        })
        deliver(rejected)
        assertEquals(1, accepted)
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun deliveryTransfersLargeResultExactlyOnceAndPreservesItsIdentity() {
        val out = mutableListOf<AgentRuntimeWire.RunResult>()
        val handler = RuntimeAttachHandler("run", null, {}, {}, { bundle ->
            out.add(AgentRuntimeWire.runResultFromBundle(bundle))
        })
        val sender = RuntimeIpcDelivery(RuntimeEnvironment.getApplication())
        val expected = AgentRuntimeWire.RunResult("run", true, "payload".repeat(10_000))
        try {
            sender.sendResultNow(Messenger(handler), expected)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(expected), out)
        } finally {
            sender.shutdown()
        }
    }

    @Test fun staleAttachResponseCannotCloseTheRequestedRun() {
        val attached = mutableListOf<Boolean>()
        val handler = RuntimeAttachHandler("run", null, {}, { attached.add(it) }, {})
        for (id in listOf("other", "run")) {
            handler.handleMessage(Message.obtain(null, AgentRuntimeWire.MSG_ATTACH_RUN_RESPONSE).apply {
                data = AgentRuntimeWire.attachRunResponseBundle(id, id == "run")
            })
        }
        assertEquals(listOf(true), attached)
    }

    @Test fun onlyExplicitEmptyActiveRunIdIsIdle() {
        fun single(data: Bundle): AgentRuntimeClient.ActiveRunQuery {
            var answer: AgentRuntimeClient.ActiveRunQuery? = null
            val handler = RuntimeActiveRunHandler { answer = it }
            handler.handleMessage(Message.obtain(null, AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN_RESPONSE).also {
                it.data = data
            })
            return requireNotNull(answer)
        }
        assertEquals(AgentRuntimeClient.ActiveRunQuery.Known(null), single(AgentRuntimeWire.ackBundle("")))
        assertEquals(AgentRuntimeClient.ActiveRunQuery.Known("run"), single(AgentRuntimeWire.ackBundle("run")))
        for (malformed in listOf(
            Bundle(), Bundle().apply { putInt("run_id", 1) }, Bundle().apply { putString("run_id", null) },
            AgentRuntimeWire.ackBundle("   "),
        )) assertSame(AgentRuntimeClient.ActiveRunQuery.Unavailable, single(malformed))
    }

    @Test fun controlAndActiveRepliesReleaseUnexpectedDescriptorsEvenWhenIgnored() {
        var accepted = 0
        val handlers = listOf(
            RuntimeActiveRunHandler { accepted++ } to AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN_RESPONSE,
            RuntimeControlHandler(AgentRuntimeWire.MSG_RUN_CONTROL_RESPONSE) { accepted++ } to
                AgentRuntimeWire.MSG_RUN_CONTROL_RESPONSE,
        )
        for ((handler, expected) in handlers) {
            for (code in listOf(-1, expected)) {
                val data = result()
                handler.handleMessage(Message.obtain(null, code).also { it.data = data })
                assertFalse(AgentWireText.hasDescriptor(data, "complete_result_json"))
            }
        }
        assertEquals(2, accepted)
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun unrepresentableFirstRunIdStillReturnsBoundedTruncationMarker() {
        val reply = AgentRuntimeWire.activeRunsToBundle(listOf(
            AgentRuntimeWire.ActiveRunSnapshot("huge".repeat(100_000), ""),
        ))
        assertTrue(AgentRuntimeWire.measureBundleBytes(reply) <= 240 * 1024)
        assertTrue(reply.getBoolean("active_runs_truncated"))
        assertTrue(requireNotNull(reply.getParcelableArrayList("active_runs", Bundle::class.java)).isEmpty())
        assertSame(AgentRuntimeClient.ActiveRunsQuery.Unavailable, query(reply))
    }
}
