package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeResultPagingTest {
    @get:Rule val temp = TemporaryFolder()

    private fun header(id: String, owner: String, created: Long = 1L) = AgentRuntimeWire.CompletedRun(
        AgentRuntimeWire.EntryHandoff(id, "agent_ui", owner),
        AgentRuntimeWire.RunResult(id, true, "", contextSnapshotRef = id), created,
    )

    @Test fun oversizedHeaderAndExactOwnerProofFitBothWays() {
        val owner = "甲🌲\n".repeat(80_000) + "末尾"
        val headers = listOf(header("a", owner), header("b", "other"))
        val data = AgentRuntimeWire.completedRunsToBundle(headers, temp.root)
        assertTrue(AgentRuntimeWire.measureBundleBytes(data) < 256 * 1024)
        assertTrue(RuntimeResultPaging.hasHeaders(data))
        val restored = AgentRuntimeWire.completedRunsFromBundle(data)
        assertEquals(headers, restored)
        val proof = RuntimeResultPaging.ownerQuery(restored.first(), temp.root)
        assertTrue(AgentRuntimeWire.measureBundleBytes(proof) < 256 * 1024)
        assertTrue(RuntimeResultPaging.hasOwnerDescriptor(proof))
        assertEquals(owner, RuntimeResultPaging.readOwner(proof, descriptor = true))
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun legacyShortPageAdvancesAndOversizedFirstOwnerCannotBeTruncated() {
        val headers = List(8) { header("run-$it", "x".repeat(40_000)) }
        val short = AgentRuntimeWire.completedRunsFromBundle(AgentRuntimeWire.completedRunsToBundle(headers))
        assertTrue(short.size in 1 until headers.size)
        assertEquals(headers.take(short.size), short)
        assertTrue(RuntimeResultPaging.follows(short.last(), headers[short.size]))
        assertThrows(AgentRuntimeWire.PayloadTooLargeException::class.java) {
            AgentRuntimeWire.completedRunsToBundle(listOf(header("huge", "z".repeat(300_000))))
        }
        val legacy = RuntimeResultPaging.ownerQuery(header("a", "owner"), null)
        assertFalse(RuntimeResultPaging.hasOwnerDescriptor(legacy))
        assertEquals("owner", RuntimeResultPaging.readOwner(legacy, descriptor = false))
    }

    @Test fun missingOrAmbiguousOwnershipAndMalformedResponsesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { RuntimeResultPaging.readOwner(Bundle(), false) }
        assertThrows(IllegalArgumentException::class.java) { AgentRuntimeWire.completedRunsFromBundle(Bundle()) }
        val owner = RuntimeResultPaging.ownerQuery(header("a", "q".repeat(300_000)), temp.root)
        try {
            assertThrows(IllegalArgumentException::class.java) { RuntimeResultPaging.readOwner(owner, false) }
            owner.putString("context_owner", "wrong")
            assertThrows(IllegalArgumentException::class.java) { RuntimeResultPaging.readOwner(owner, true) }
        } finally {
            AgentWireText.close(owner)
        }
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun staleCursorAndCrossRunReferenceCannotAdvance() {
        val row = header("b", "owner")
        assertFalse(RuntimeResultPaging.follows(row, row))
        assertFalse(RuntimeResultPaging.follows(row, header("a", "owner")))
        assertFalse(RuntimeResultPaging.follows(row, header("c", "owner", 0L)))
        assertFalse(RuntimeResultPaging.follows(null, row.copy(result = row.result.copy(contextSnapshotRef = "other"))))
        assertTrue(RuntimeResultPaging.follows(row, header("a", "owner", 2L)))
    }

    @Test fun sameTimeCursorFollowsSqliteUtf8Order() {
        val bmp = header("\uE000", "owner")
        val supplementary = header("\uD800\uDC00", "owner")
        assertTrue(RuntimeResultPaging.follows(bmp, supplementary))
        assertFalse(RuntimeResultPaging.follows(supplementary, bmp))
    }

    @Test fun cancellationBeforeDispatchClosesTheOriginalTextDescriptor() {
        val data = Bundle()
        AgentWireText.put(data, "prompt", "input".repeat(8_000), temp.root)
        assertTrue(AgentWireText.hasDescriptor(data, "prompt"))
        val msg = Message.obtain(null, AgentRuntimeWire.MSG_START_RUN).also { it.data = data }
        val receiver = Messenger(Handler(Looper.getMainLooper()))
        assertThrows(CancellationException::class.java) {
            AgentWireText.send(receiver, msg) { throw CancellationException("cancel") }
        }
        assertFalse(AgentWireText.hasDescriptor(data, "prompt"))
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun measuringDescriptorEnvelopeDoesNotTransferItsOwnership() {
        val page = RuntimeResultPaging.ownerQuery(header("run", "x".repeat(300_000)), temp.root)
        try {
            assertTrue(RuntimeResultPaging.hasOwnerDescriptor(page))
            repeat(2) {
                assertTrue(AgentWireText.measureEnvelopeBytes(page, "context_owner") in 256..(256 * 1024))
            }
            assertTrue(RuntimeResultPaging.hasOwnerDescriptor(page))
        } finally {
            AgentWireText.close(page)
        }
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun timedOutMailboxClosesLatePages() {
        val mailbox = AgentResultMailbox()
        mailbox.close()
        val late = AgentRuntimeWire.completedRunsToBundle(listOf(header("late", "x".repeat(300_000))), temp.root)
        mailbox.set(late)
        assertFalse(RuntimeResultPaging.hasHeaders(late))
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }
}
