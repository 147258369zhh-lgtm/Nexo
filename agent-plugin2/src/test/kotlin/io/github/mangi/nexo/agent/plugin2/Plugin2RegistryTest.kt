package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import android.content.Context
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

internal fun testPluginStore(context: Context): Plugin2Store =
    Plugin2Store(context, { _, _ -> throw AssertionError("Unexpected provider change") })

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2RegistryTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()

    private fun source(id: String, provider: Boolean = false): File = temp.newFolder().also { dir ->
        val contributions = JSONObject().put("configPage", "index.html")
        if (provider) {
            val entry = JSONObject().put("id", "demo").put("name", "Fixture")
                .put("format", "openai").put("baseUrl", "https://example.invalid/v1")
            contributions.put("providers", JSONArray().put(entry))
        }
        val manifest = JSONObject().put("manifestVersion", 1).put("id", id)
            .put("name", "Fixture").put("version", "1.0.0").put("contributes", contributions)
        File(dir, "plugin.json").writeText(manifest.toString())
        File(dir, "index.html").writeText("test")
    }

    @Test fun malformedAndPartialRegistriesAreNeverReplacedByAWrite() = runBlocking {
        val store = testPluginStore(app)
        val first = store.installFromDirectory(source("example.first"))
        val file = File(store.rootDir, "registry.json")
        val partial = JSONObject(file.readText()).apply { getJSONArray("plugins").put(JSONObject()) }
        val next = source("example.next")
        for (broken in listOf("{", "{}", partial.toString())) {
            file.writeText(broken)
            assertTrue(runCatching { store.installFromDirectory(next) }.isFailure)
            assertTrue(runCatching { store.uninstall(first.id) }.isFailure)
            assertEquals(broken, file.readText())
            assertTrue(File(first.installDir).isDirectory)
        }
        assertEquals(first.id, store.listRecords().single().id)
        val broken = JSONObject(file.readText()).apply {
            getJSONArray("plugins").remove(1)
            getJSONArray("plugins").getJSONObject(0).put("enabled", "invalid")
        }
        file.writeText(broken.toString())
        assertTrue(store.listRecords().isEmpty())
        assertTrue(runCatching { store.installFromDirectory(next) }.isFailure)
        assertEquals(broken.toString(), file.readText())
    }

    @Test fun failedHostCleanupRetainsDisabledOwnerAndAllowsRetry() = runBlocking {
        val store = testPluginStore(app)
        val record = store.installFromDirectory(source("甲.demo"))
        val data = File(store.dataDirFor(record.id), "private").apply { writeText("safe") }
        val failure = runCatching { store.uninstall(record.id) { error("unavailable") } }.exceptionOrNull()
        assertEquals("unavailable", failure?.message)
        assertFalse(store.listRecords().single().enabled)
        assertTrue(runCatching { store.installFromDirectory(source("乙.demo")) }.isFailure)
        assertEquals("safe", data.readText())
        store.uninstall(record.id) { check(data.delete()) }
        assertTrue(store.listRecords().isEmpty())
        assertTrue(store.dataDirFor(record.id).isDirectory)
    }

    @Test fun missingUninstallCannotClearAnotherPluginsFilesOrHostState() = runBlocking {
        val store = testPluginStore(app)
        val record = store.installFromDirectory(source("甲.demo"))
        val snapshot = File(store.rootDir, "snapshots/_.demo/keep").apply {
            parentFile!!.mkdirs()
            writeText("safe")
        }
        val data = File(store.dataDirFor(record.id), "private").apply { writeText("safe") }
        val registry = File(store.rootDir, "registry.json")
        val before = registry.readBytes()
        for (other in listOf("乙.demo", "unknown.app", "..", ".")) {
            store.uninstall(other) { fail("Unexpected host cleanup") }
        }
        assertTrue(runCatching { store.installFromDirectory(source("乙.demo")) }.isFailure)
        assertTrue(runCatching { store.dataDirFor("乙.demo") }.isFailure)
        assertArrayEquals(before, registry.readBytes())
        assertEquals("safe", data.readText())
        assertEquals("safe", snapshot.readText())
        assertEquals("test", record.resolveInstallFile("index.html").readText())
    }

    @Test fun conflictingHistoricalDirectoryOwnersAreNotExecutedOrDeleted() = runBlocking {
        val store = testPluginStore(app)
        val original = store.installFromDirectory(source("甲.demo"))
        val duplicate = File(File(original.installDir).parentFile, "legacy").apply { mkdirs() }
        source("乙.demo").copyRecursively(duplicate)
        val registry = File(store.rootDir, "registry.json")
        val root = JSONObject(registry.readText())
        val rows = root.getJSONArray("plugins")
        val row = JSONObject(rows.getJSONObject(0).toString())
            .put("id", "乙.demo").put("installDir", duplicate.absolutePath)
        rows.put(row)
        registry.writeText(root.toString())
        val before = registry.readBytes()
        assertTrue(store.listOperational().isEmpty())
        assertTrue(store.listRecords().isEmpty())
        assertTrue(runCatching { Plugin2Store.inventorySnapshot(app) }.isFailure)
        assertTrue(runCatching { store.uninstall(original.id) { fail("Unexpected host cleanup") } }
            .exceptionOrNull() is IllegalArgumentException)
        assertArrayEquals(before, registry.readBytes())
        assertTrue(File(original.installDir).isDirectory)
        assertTrue(duplicate.isDirectory)
    }

    @Test fun ambiguousLegacyProviderIdsCannotReplaceAnExistingOwner() = runBlocking {
        val writes = mutableListOf<Pair<String, String?>>()
        val store = Plugin2Store(app, { key, value -> writes.add(key to value?.baseUrl) })
        val record = store.installFromDirectory(source("a.b_c", provider = true))
        store.recordPrivilegedApproval(record, true)
        val key = Plugin2Store.providerStorageId(record.id, "demo")
        assertEquals(key, Plugin2Store.providerStorageId("a_b.c", "demo"))
        assertEquals(listOf(key to "https://example.invalid/v1"), writes)
        assertTrue(runCatching { store.installFromDirectory(source("a_b.c", provider = true)) }.isFailure)
        assertEquals(record.id, store.listRecords().single().id)
        assertEquals(1, writes.size)
        store.uninstall(record.id)
        assertEquals(key to null, writes.last())
    }

    @Test fun delayedApprovalCannotOverwriteLaterProviderRemoval() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val writes = mutableListOf<String?>()
        val store = Plugin2Store(app, { _, active ->
            if (active != null) {
                entered.complete(Unit)
                release.await()
            }
            writes.add(active?.baseUrl)
        })
        val record = store.installFromDirectory(source("example.model", provider = true))
        withTimeout(5_000) {
            val approving = async(start = CoroutineStart.UNDISPATCHED) {
                store.recordPrivilegedApproval(record, true)
            }
            entered.await()
            val disabling = async(start = CoroutineStart.UNDISPATCHED) { store.setEnabled(record.id, false) }
            assertFalse(store.listRecords().single().enabled)
            release.complete(Unit)
            approving.await()
            disabling.await()
        }
        assertEquals(listOf("https://example.invalid/v1", null), writes)
    }

    @Test fun providerCancellationPropagatesAfterCommittedRegistryChange() = runBlocking {
        val store = Plugin2Store(app, { _, _ -> throw CancellationException("stopped") })
        val record = store.installFromDirectory(source("example.model", provider = true))
        val revision = store.revisionFlow().value
        val failure = runCatching { store.recordPrivilegedApproval(record, true) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(store.revisionFlow().value > revision)
        assertTrue(store.listRecords().single().approved)
    }
}
