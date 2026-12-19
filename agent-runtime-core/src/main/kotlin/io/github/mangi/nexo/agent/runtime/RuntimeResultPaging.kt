package io.github.mangi.nexo.agent.runtime

import android.os.Bundle
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Optional in-app transport for exact recovery headers and ownership proofs that exceed Binder limits. */
object RuntimeResultPaging {
    const val ACCEPT_HEADERS = "supports_result_header_fd"
    private const val HEADERS = "result_headers"
    private const val OWNER = "context_owner"
    private val json = Json { ignoreUnknownKeys = true }

    internal fun encodeHeaders(rows: List<AgentRuntimeWire.CompletedRun>, directory: File): Bundle {
        require(rows.size in 1..AgentRuntimeWire.RESULT_PAGE_SIZE)
        require(rows.all { it.result.runId.isNotBlank() && it.result.contextSnapshotRef == it.result.runId })
        return textBundle(Bundle(), HEADERS, json.encodeToString(rows), directory)
    }

    internal fun hasHeaders(bundle: Bundle): Boolean =
        bundle.containsKey(HEADERS) || AgentWireText.hasDescriptor(bundle, HEADERS)

    internal fun decodeHeaders(bundle: Bundle): List<AgentRuntimeWire.CompletedRun> {
        val raw = readText(bundle, HEADERS)
        val rows = json.decodeFromString<List<AgentRuntimeWire.CompletedRun>>(raw)
        require(rows.size in 1..AgentRuntimeWire.RESULT_PAGE_SIZE)
        require(rows.all { it.result.runId.isNotBlank() && it.result.contextSnapshotRef == it.result.runId })
        return rows
    }

    fun ownerQuery(item: AgentRuntimeWire.CompletedRun, directory: File?): Bundle {
        require(item.result.runId.isNotBlank())
        // Keep the inline request for legacy services whenever it fits in one parcel.
        val query = AgentRuntimeWire.ackBundle(item.result.runId)
        query.putString(OWNER, item.handoff.payload)
        if (AgentRuntimeWire.measureBundleBytes(query) <= AgentRuntimeWire.MAX_COMPLETED_RUNS_PARCEL_BYTES) return query
        query.remove(OWNER)
        return textBundle(query, OWNER, item.handoff.payload, directory)
    }

    fun hasOwnerDescriptor(bundle: Bundle): Boolean = AgentWireText.hasDescriptor(bundle, OWNER)

    fun readOwner(bundle: Bundle, descriptor: Boolean): String {
        require(hasOwnerDescriptor(bundle) == descriptor)
        return readText(bundle, OWNER)
    }

    private fun textBundle(bundle: Bundle, key: String, value: String, directory: File?): Bundle {
        try {
            AgentWireText.put(bundle, key, value, directory)
            val bytes = AgentWireText.measureEnvelopeBytes(bundle, key)
            if (bytes > AgentRuntimeWire.MAX_COMPLETED_RUNS_PARCEL_BYTES) throw AgentRuntimeWire.PayloadTooLargeException(bytes)
            return bundle
        } catch (failure: Throwable) {
            AgentWireText.close(bundle)
            throw failure
        }
    }

    private fun readText(bundle: Bundle, key: String): String {
        require(bundle.containsKey(key) != AgentWireText.hasDescriptor(bundle, key))
        return requireNotNull(AgentWireText.read(bundle, key))
    }

    fun follows(previous: AgentRuntimeWire.CompletedRun?, next: AgentRuntimeWire.CompletedRun): Boolean {
        val id = next.result.runId
        if (id.isBlank() || (next.result.contextSnapshotRef.isNotBlank() && next.result.contextSnapshotRef != id)) return false
        return previous == null || next.createdAt > previous.createdAt ||
            (next.createdAt == previous.createdAt && afterBinaryId(id, previous.result.runId))
    }

    // Match the DAO's SQLite BINARY collation, including supplementary characters.
    private fun afterBinaryId(id: String, previous: String): Boolean {
        val right = previous.toByteArray(Charsets.UTF_8)
        val left = id.toByteArray(Charsets.UTF_8)
        for (i in 0 until minOf(right.size, left.size)) {
            val delta = (left[i].toInt() and 255) - (right[i].toInt() and 255)
            if (delta != 0) return delta > 0
        }
        return left.size > right.size
    }
}
