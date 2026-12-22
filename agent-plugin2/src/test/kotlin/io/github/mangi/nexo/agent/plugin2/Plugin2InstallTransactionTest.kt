package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import android.net.Uri
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2InstallTransactionTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val id = "fixture.upgrade"

    private fun source(version: String, body: String, dir: File = temp.newFolder()): File = dir.also {
        File(dir, "plugin.json").writeText(JSONObject().put("manifestVersion", 1).put("id", id)
            .put("name", "Fixture").put("version", version)
            .put("contributes", JSONObject().put("configPage", "index.html")).toString())
        File(dir, "index.html").writeText(body)
    }

    @Test fun lateCompletionsCannotChangeHealthAfterSameVersionReinstall() = runBlocking {
        val store = testPluginStore(app)
        val dir = source("1.0.0", "old")
        val old = store.recordPrivilegedApproval(store.installFromDirectory(dir), true)
        source("1.0.0", "new", dir)
        val current = store.recordPrivilegedApproval(store.reload(id), true)
        assertNotEquals(old.installDir, current.installDir)
        store.recordFailure(current, "one")
        assertThrows(Plugin2InvocationDenied::class.java) { store.recordSuccess(old) }
        repeat(3) {
            assertThrows(Plugin2InvocationDenied::class.java) { store.recordFailure(old, "stale") }
        }
        assertEquals(1, store.findRecord(id)?.consecutiveFailures)
        assertTrue(store.findRecord(id)!!.enabled)
        store.recordSuccess(current)
        assertEquals(0, store.findRecord(id)?.consecutiveFailures)
    }

    @Test fun secondDevelopmentDirectoryCannotReplaceExistingSource() = runBlocking {
        val store = testPluginStore(app)
        val originalDir = source("1.0.0", "old")
        val original = store.installFromDirectory(originalDir)
        val competing = source("2.0.0", "new")

        val failure = runCatching { store.installFromDirectory(competing) }.exceptionOrNull()
            as io.github.mangi.nexo.agent.tool.ToolPreconditionException
        assertEquals("PLUGIN2_DEV_SOURCE_CONFLICT", failure.code)
        assertOldInstall(store, original)
        assertEquals(originalDir.canonicalPath, store.findRecord(id)?.sourcePath)

        source("2.0.0", "same source", originalDir)
        val upgraded = store.reload(id)
        assertEquals("2.0.0", upgraded.version)
        assertEquals(originalDir.canonicalPath, upgraded.sourcePath)
        assertEquals("same source", upgraded.resolveInstallFile("index.html").readText())
    }

    // Validation walks the source first. Change filesystem behavior when copying starts.
    private fun duringCopy(dir: File, action: () -> Unit): File = object : File(dir.path) {
        var walks = 0
        override fun listFiles(): Array<File>? {
            if (++walks == 2) action()
            return super.listFiles()
        }
    }

    private fun assertOldInstall(store: Plugin2Store, original: Plugin2Record) {
        for (reader in listOf(store, testPluginStore(app))) {
            val record = reader.listRecords().single()
            assertEquals(original.installDir, record.installDir)
            assertEquals(original.version, record.version)
            assertEquals("old", record.resolveInstallFile("index.html").readText())
        }
    }

    @Test fun privilegeExpansionRevocationAndLegacyFlagsDoNotGrantExecution() = runBlocking {
        val store = testPluginStore(app)
        val dir = source("1.0.0", "page")
        val file = File(dir, "plugin.json")
        val original = store.installFromDirectory(dir)
        assertFalse(original.approved)
        val registry = File(store.rootDir, "registry.json")
        registry.writeText(JSONObject(registry.readText()).apply {
            getJSONArray("plugins").getJSONObject(0).put("approved", true)
        }.toString())
        assertFalse(testPluginStore(app).listRecords().single().approved)
        assertTrue(store.recordPrivilegedApproval(original, granted = true).approved)
        assertTrue(testPluginStore(app).listOperational().single().approved)

        file.writeText(JSONObject(file.readText()).put("version", "2.0.0").toString())
        assertTrue(store.reload(id).approved)
        file.writeText(JSONObject(file.readText()).put("version", "3.0.0").put("login",
            JSONObject().put("allowedOrigins", org.json.JSONArray().put("https://accounts.example.test"))).toString())
        val expanded = store.reload(id)
        assertFalse(expanded.approved)
        assertTrue(store.listOperational().isEmpty())
        assertTrue(runCatching { store.recordPrivilegedApproval(original, granted = true) }.isFailure)
        store.recordPrivilegedApproval(expanded, granted = true)
        store.recordPrivilegedApproval(expanded, granted = false)
        assertFalse(store.rollback(id).approved)
        store.uninstall(id)
        assertFalse(store.installFromDirectory(dir).approved)
    }

    @Test fun settingsTakeoverKeepsRegistryPriorityAndRefreshesOnEligibilityChanges() = runBlocking {
        val store = testPluginStore(app)
        fun sourceFor(pluginId: String) = temp.newFolder().also { dir ->
            File(dir, "plugin.json").writeText("""
                {"manifestVersion":1,"id":"$pluginId","name":"Settings fixture","version":"1.0.0",
                 "contributes":{"screens":[{"id":"settings", "target":"settings",
                  "title":"Fixture", "file":"settings.json"},
                  {"id":"chat", "target":"chat", "title":"Chat", "file":"settings.json"}]}}
            """.trimIndent())
            File(dir, "settings.json").writeText("""{"v":1,"root":{"type":"column","children":[]}}""")
        }
        fun selected(): String? {
            val snapshot = Plugin2Store.cachedSettingsTakeover(app)!!
            val chat = snapshot.activeScreen(Plugin2ScreenTargets.CHAT)
            assertEquals(store.activeScreen(Plugin2ScreenTargets.CHAT)?.plugin?.id, chat?.plugin?.id)
            assertEquals(snapshot.entry?.plugin?.id, chat?.plugin?.id)
            return snapshot.entry?.plugin?.id
        }

        assertNull(Plugin2Store.awaitSettingsTakeover(app).entry)
        val first = store.installFromDirectory(sourceFor("fixture.settings_first"))
        val second = store.installFromDirectory(sourceFor("fixture.settings_second"))
        assertNull(selected())

        store.recordPrivilegedApproval(first, granted = true)
        assertEquals(first.id, selected())
        store.recordPrivilegedApproval(second, granted = true)
        assertEquals(store.activeScreen(Plugin2ScreenTargets.SETTINGS)?.plugin?.id, selected())
        assertEquals(second.id, selected())

        store.setSafeMode(true)
        assertNull(selected())
        store.recordPrivilegedApproval(second, granted = false)
        store.setSafeMode(false)
        assertEquals(first.id, selected())

        store.setEnabled(first.id, false)
        assertNull(selected())
        store.setEnabled(first.id, true)
        assertEquals(first.id, selected())
        store.uninstall(first.id)
        assertNull(selected())
    }

    @Test fun copyFailureDuringSameVersionReplacementPreservesActiveFilesAndRegistry() = runBlocking {
        val store = testPluginStore(app)
        val dir = source("1.0.0", "old")
        val original = store.installFromDirectory(dir)
        val failing = duringCopy(source("1.0.0", "candidate", dir)) { throw IOException("synthetic copy failure") }
        val failure = runCatching { store.installFromDirectory(failing) }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertOldInstall(store, original)
        assertEquals(listOf(File(original.installDir).name), File(original.installDir).parentFile!!.list()!!.toList())
    }

    @Test fun changedCandidateMustPassValidationBeforeRegistration() = runBlocking {
        val store = testPluginStore(app)
        val dir = source("1.0.0", "old")
        val original = store.installFromDirectory(dir)
        val next = source("2.0.0", "new", dir)
        val changing = duringCopy(next) { assertTrue(File(next, "index.html").delete()) }
        assertTrue(runCatching { store.installFromDirectory(changing) }.exceptionOrNull() is IllegalArgumentException)
        assertOldInstall(store, original)
    }

    @Test fun validButDifferentManifestCannotReplaceReviewedCandidate() = runBlocking {
        val store = testPluginStore(app)
        val dir = source("1.0.0", "old")
        val original = store.installFromDirectory(dir)
        val next = source("1.0.0", "new", dir)
        val changing = duringCopy(next) {
            val file = File(next, "plugin.json")
            file.writeText(JSONObject(file.readText()).put("name", "Changed after review").toString())
        }
        assertTrue(runCatching { store.installFromDirectory(changing) }.exceptionOrNull() is IllegalArgumentException)
        assertOldInstall(store, original)
    }

    @Test fun unrelatedFilesDoNotEvictRollbackVersions() = runBlocking {
        val store = testPluginStore(app)
        val dir = source("1.0.0", "old")
        store.installFromDirectory(dir)
        val snapshots = File(store.rootDir, "snapshots/$id").apply { mkdirs() }
        val unrelated = File(snapshots, "unrelated.txt").apply {
            writeText("keep")
            assertTrue(setLastModified(1000L))
        }
        repeat(5) { index -> store.installFromDirectory(source("${index + 2}.0.0", "update", dir)) }
        assertEquals(5, store.listSnapshots(id).size)
        assertTrue(unrelated.isFile)
        assertEquals("keep", unrelated.readText())
    }

    @Test fun snapshotWriteFailureLeavesRegistryUnchanged() = runBlocking {
        val store = testPluginStore(app)
        val dir = source("1.0.0", "old")
        val original = store.installFromDirectory(dir)
        val registry = File(store.rootDir, "registry.json")
        val before = registry.readBytes()
        val blocked = File(store.rootDir, "snapshots/$id/1.0.0.zip")
        assertTrue(blocked.mkdirs())
        File(blocked, "fixture").writeText("non-empty directory")
        assertTrue(runCatching { store.installFromDirectory(source("2.0.0", "new", dir)) }.exceptionOrNull() is IOException)
        assertArrayEquals(before, registry.readBytes())
        assertOldInstall(store, original)
    }

    @Test fun zipUpgradePublishesCheckedCopyAndRetainsRollbackSnapshot() = runBlocking {
        val store = testPluginStore(app)
        store.installFromDirectory(source("1.0.0", "old"))
        val observer = testPluginStore(app)
        assertEquals("1.0.0", observer.listRecords().single().version)
        val dir = source("2.0.0", "new")
        val zip = temp.newFile("upgrade.zip")
        ZipOutputStream(zip.outputStream()).use { stream ->
            for (file in dir.listFiles()!!) {
                stream.putNextEntry(ZipEntry("fixture/${file.name}"))
                stream.write(file.readBytes())
                stream.closeEntry()
            }
        }
        val upgraded = store.installFromZipUri(Uri.fromFile(zip))
        assertEquals("2.0.0", observer.listRecords().single().version)
        assertEquals("new", upgraded.resolveInstallFile("index.html").readText())
        assertEquals(listOf("1.0.0"), store.listSnapshots(id))
        val restored = store.rollback(id, "1.0.0")
        assertEquals("old", restored.resolveInstallFile("index.html").readText())
        assertEquals("1.0.0", testPluginStore(app).listRecords().single().version)
    }

    @Test fun defaultRollbackUsesTheLastArchivedVersionAndKeepsDevReloadWorking() = runBlocking {
        val store = testPluginStore(app)
        val latestSource = source("1.9.0", "first")
        store.installFromDirectory(latestSource)
        store.installFromDirectory(source("1.10.0", "previous", latestSource))
        store.installFromDirectory(source("2.0.0", "latest", latestSource))
        val snapshots = File(store.rootDir, "snapshots/$id")
        assertTrue(File(snapshots, "1.9.0.zip").setLastModified(1_000L))
        assertTrue(File(snapshots, "1.10.0.zip").setLastModified(2_000L))
        val restored = store.rollback(id)
        assertEquals("1.10.0", restored.version)
        assertEquals("previous", restored.resolveInstallFile("index.html").readText())
        assertEquals(latestSource.canonicalPath, restored.sourcePath)
        File(latestSource, "index.html").writeText("edited after rollback")
        val reloaded = testPluginStore(app).reload(id)
        assertEquals("2.0.0", reloaded.version)
        assertEquals("edited after rollback", reloaded.resolveInstallFile("index.html").readText())
    }

    @Test fun mislabeledSnapshotCannotReplaceInstalledPlugin() = runBlocking {
        val store = testPluginStore(app)
        val sourceDir = source("1.0.0", "old")
        store.installFromDirectory(sourceDir)
        val current = store.installFromDirectory(source("2.0.0", "new", sourceDir))
        val dir = File(store.rootDir, "snapshots/$id")
        File(dir, "1.0.0.zip").copyTo(File(dir, "1.5.0.zip"))
        assertTrue(runCatching { store.rollback(id, "1.5.0") }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(current, testPluginStore(app).findRecord(id))
    }

    @Test fun restoredToolUsesSnapshotCodeAndInvalidatesBothEarlierBindings() = runBlocking {
        val store = testPluginStore(app)
        val dev = Plugin2Scaffold.create(temp.newFolder(), id, "Fixture")
        val entry = File(dev, "dist/main.js")
        val firstBody = entry.readText()
        store.recordPrivilegedApproval(store.installFromDirectory(dev), granted = true)
        val v1 = store.activeTools().single()
        val manifest = File(dev, "plugin.json")
        manifest.writeText(JSONObject(manifest.readText()).put("version", "2.0.0").toString())
        entry.writeText(firstBody + "\n// version two")
        store.reload(id)
        val v2 = store.activeTools().single()
        assertFalse(Plugin2ToolCatalog.isCurrent(v1, store))
        assertTrue(Plugin2ToolCatalog.isCurrent(v2, store))
        store.rollback(id)
        val observer = testPluginStore(app)
        val restored = observer.activeTools().single()
        assertFalse(Plugin2ToolCatalog.isCurrent(v1, observer))
        assertFalse(Plugin2ToolCatalog.isCurrent(v2, observer))
        assertTrue(Plugin2ToolCatalog.isCurrent(restored, observer))
        assertEquals(v1.qualifiedName, restored.qualifiedName)
        assertEquals(v1.tool.handler, restored.tool.handler)
        val runtime = requireNotNull(restored.plugin.manifest.runtime)
        assertEquals(firstBody, restored.plugin.resolveInstallFile(runtime.entry).readText())
    }
}
