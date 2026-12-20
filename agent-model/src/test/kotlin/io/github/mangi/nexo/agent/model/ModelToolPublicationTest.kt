package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ModelToolPublicationTest {
    @Test fun toolLimitCountsUniquePublishableSchemasAcrossCatalogs() {
        val built = JSONArray().also { array -> (0 until 64).forEach { array.put(tool("tool_$it")) } }
        val duplicate = JSONArray().put(tool("tool_0")).put(tool("invalid name"))
        assertEquals(false, ModelToolPublication.exceedsToolLimit(built, duplicate))
        duplicate.put(tool("extra"))
        assertEquals(true, ModelToolPublication.exceedsToolLimit(built, duplicate))
    }

    @Test fun discoveryAddsNewToolsAfterExistingDeclarations() = runBlocking {
        var fresh = JSONArray().put(tool("first")).put(tool("discovery"))
        val publication = ModelToolPublication(
            messages = JSONArray(), initialSystemCount = 0, initialRootAvailable = false,
            initialTools = JSONArray(fresh.toString()), hasDiscoveryCatalog = true,
            rootAvailable = Snapshot::root,
            buildSystemMessages = { JSONArray() },
            candidateTools = { fresh },
            prepare = { _, _, tools -> tools },
            extensionTools = { it },
            revalidatePublished = { it },
        )
        fresh = JSONArray().put(tool("first")).put(tool("new")).put(tool("discovery"))
        assertEquals(listOf("first", "discovery", "new"), publication.forRound(Snapshot(false)).names())
        fresh = JSONArray().put(tool("new")).put(tool("first")).put(tool("discovery"))
        assertEquals(listOf("first", "discovery", "new"), publication.forRound(Snapshot(false)).names())
    }

    @Test fun discoveryPublicationFiltersBeforeAppendingAndRechecksTheWholeResult() {
        val trace = mutableListOf<String>()
        val local = tool("local")
        val result = ModelToolPublication.candidates(
            built = JSONArray().put(local).put(tool("not_activated")),
            additional = JSONArray().put(tool("external")),
            discover = true,
            localSchemas = { trace += "local:${it.names()}"; JSONArray().put(it.getJSONObject(0)) },
            authorizedSchemas = { error("unused for discovery") },
            appendDiscovery = { trace += "discovery:${it.names()}"; it.put(tool("discover")) },
            filter = { trace += "policy:${it.names()}"; it },
            boundaryFilter = { trace += "boundary:${it.names()}"; it.put(tool("invalid name")) },
        )
        assertEquals(listOf("local:[local, not_activated]", "policy:[local]", "discovery:[local]", "boundary:[local, discover]"), trace)
        assertEquals(listOf("local", "discover"), result.names())
    }

    @Test fun ordinaryPublicationAuthorizesAdditionalToolsBeforeBothFilters() {
        val trace = mutableListOf<String>()
        val result = ModelToolPublication.candidates(
            built = JSONArray().put(tool("first")),
            additional = JSONArray().put(tool("second")).put(tool("first").put("marker", "duplicate")),
            discover = false,
            localSchemas = { error("unused without discovery") },
            authorizedSchemas = { trace += "authorized:${it.names()}"; it },
            appendDiscovery = { error("unused without discovery") },
            filter = { trace += "policy:${it.names()}"; it },
            boundaryFilter = { trace += "boundary:${it.names()}"; it },
        )
        assertEquals(listOf("authorized:[first, second, first]", "policy:[first, second, first]", "boundary:[first, second, first]"), trace)
        assertEquals(listOf("first", "second"), result.names())
        assertEquals(false, result.getJSONObject(0).has("marker"))
    }

    @Test fun transientLossKeepsPublishedToolsButLiveBoundaryCanRemoveThem() = runBlocking {
        val trace = mutableListOf<String>()
        var allowed = true
        val publication = ModelToolPublication(
            messages = JSONArray(), initialSystemCount = 0, initialRootAvailable = false,
            initialTools = JSONArray().put(tool("original")), hasDiscoveryCatalog = false,
            rootAvailable = Snapshot::root,
            buildSystemMessages = { error("unchanged root must not rebuild the prefix") },
            candidateTools = { JSONArray().put(tool("added")) },
            prepare = { _, _, _ -> error("unchanged root must not prepare an extension again") },
            extensionTools = { trace += "extension:${it.names()}"; JSONArray(it.toString()).put(tool("post_extension")) },
            revalidatePublished = { value ->
                trace += "boundary:${value.names()}"
                if (allowed) value else JSONArray().put(value.getJSONObject(value.length() - 1))
            },
        )
        assertEquals(listOf("original", "added", "post_extension"), publication.forRound(Snapshot(false)).names())
        allowed = false
        assertEquals(listOf("added", "post_extension"), publication.forRound(Snapshot(false)).names())
        assertEquals(listOf("boundary:[original, added]", "extension:[original, added]", "boundary:[original, added]", "extension:[added]"), trace)
    }

    @Test fun changedRootRebuildsTheSystemPrefixAndPreservesExactHistoryObjects() = runBlocking {
        val oldPrefix = JSONObject().put("role", "system")
        val history = JSONObject().put("role", "tool").put("_fixture_private", "keep")
        val messages = JSONArray().put(oldPrefix).put(history)
        val trace = mutableListOf<String>()
        val publication = ModelToolPublication(
            messages = messages, initialSystemCount = 1, initialRootAvailable = false,
            initialTools = JSONArray().put(tool("old")), hasDiscoveryCatalog = true,
            rootAvailable = Snapshot::root,
            buildSystemMessages = {
                trace += "build:${it.root}"
                JSONArray().put(JSONObject().put("role", "system")).put(JSONObject().put("role", "system"))
            },
            candidateTools = { trace += "candidates:${it.root}"; JSONArray().put(tool("next")) },
            prepare = { live, count, tools ->
                assertSame(messages, live)
                assertSame(history, live.getJSONObject(2))
                trace += "prepare:$count"
                tools
            },
            extensionTools = { trace += "extension"; it },
            revalidatePublished = { error("discovery refresh uses prepared candidates") },
        )
        assertEquals(listOf("next"), publication.forRound(Snapshot(true)).names())
        assertEquals(2, publication.systemCount)
        assertEquals(listOf("build:true", "candidates:true", "prepare:2"), trace)
        publication.forRound(Snapshot(true))
        assertEquals(listOf("build:true", "candidates:true", "prepare:2", "candidates:true", "extension"), trace)
        assertEquals("keep", messages.getJSONObject(2).getString("_fixture_private"))
    }

    @Test fun cancelledPrefixRefreshLeavesPublicationUntouchedAndRetries() = runBlocking {
        val original = JSONObject().put("role", "system")
        val messages = JSONArray().put(original)
        val cancelled = CancellationException("cancel refresh")
        var attempts = 0
        val publication = ModelToolPublication(
            messages = messages, initialSystemCount = 1, initialRootAvailable = false,
            initialTools = JSONArray(), hasDiscoveryCatalog = false,
            rootAvailable = Snapshot::root,
            buildSystemMessages = {
                attempts++
                if (attempts == 1) throw cancelled
                JSONArray().put(JSONObject().put("role", "system").put("content", "fresh"))
            },
            candidateTools = { JSONArray() },
            prepare = { _, _, tools -> tools },
            extensionTools = { it },
            revalidatePublished = { it },
        )
        try {
            publication.forRound(Snapshot(true))
            throw AssertionError("cancellation must propagate")
        } catch (actual: CancellationException) {
            assertSame(cancelled, actual)
        }
        assertSame(original, messages.getJSONObject(0))
        assertEquals(1, publication.systemCount)
        publication.forRound(Snapshot(true))
        assertEquals(2, attempts)
        assertEquals("fresh", messages.getJSONObject(0).getString("content"))
    }

    private data class Snapshot(val root: Boolean)

    private fun tool(name: String) = JSONObject().put("type", "function").put("function", JSONObject()
        .put("name", name).put("parameters", JSONObject().put("type", "object")))

    private fun JSONArray.names() = (0 until length()).map {
        getJSONObject(it).getJSONObject("function").getString("name")
    }
}
