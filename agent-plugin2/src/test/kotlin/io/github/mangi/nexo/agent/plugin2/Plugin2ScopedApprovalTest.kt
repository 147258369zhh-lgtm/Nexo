package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2ScopedApprovalTest {
    @get:Rule val temp = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val id = "fixture.microphone"
    private val approvals get() = File(app.noBackupFilesDir, Plugin2Store.APPROVALS_DIRECTORY)

    private fun setManifest(dir: File, version: String, vararg permissions: String) {
        File(dir, "index.html").writeText("<html><body>Microphone fixture</body></html>")
        val root = JSONObject().put("manifestVersion", 1).put("id", id).put("version", version)
            .put("name", "Microphone fixture").put("appType", "mini_app").put("contributes", JSONObject())
            .put("miniApp", JSONObject().put("entry", "index.html").put("permissions", JSONArray(permissions.toList())))
        File(dir, "plugin.json").writeText(if (version == "1.0.0") root.toString() else root.toString(4))
    }

    @Test fun reloadReusesTheSameReceiptAndAddedSensitiveCapabilityRequiresApproval() = runBlocking {
        val store = testPluginStore(app)
        val dev = temp.newFolder()
        setManifest(dev, "1.0.0", "microphone", "files.import")
        val installed = store.installFromDirectory(dev)
        assertFalse(installed.approved)
        store.recordPrivilegedApproval(installed, true)
        val key = approvals.listFiles()!!.single()
        setManifest(dev, "1.0.1", "files.import", "storage", "microphone")
        val next = store.reload(id)
        assertNotEquals(installed.installDir, next.installDir)
        assertEquals(key, approvals.listFiles()!!.single())
        assertTrue(Plugin2Store.inventorySnapshot(app).records.single().isOperational(false))
        setManifest(dev, "1.0.2", "files.import", "microphone", "camera")
        val expanded = store.reload(id)
        assertFalse(expanded.approved)
        assertFalse(key.exists())
        assertFalse(testPluginStore(app).findRecord(id)!!.approved)
        store.recordPrivilegedApproval(expanded, true)
        store.uninstall(id)
        assertFalse(store.installFromDirectory(dev).approved)
    }

    @Test fun validLegacyReceiptSurvivesUpgradeAndCanBeRevoked() = runBlocking {
        val store = testPluginStore(app)
        val dev = temp.newFolder()
        setManifest(dev, "1.0.0", "microphone")
        val old = store.installFromDirectory(dev)
        val original = old.resolveInstallFile("plugin.json").readText()
        val digest = MessageDigest.getInstance("SHA-256").digest("$id\u0000${old.installDir}\u0000$original".toByteArray())
        approvals.mkdirs()
        val legacy = File(approvals, digest.toHexString())
        assertTrue(legacy.createNewFile())
        assertTrue(Plugin2Store.inventorySnapshot(app).records.single().approved)
        setManifest(dev, "1.1.0", "microphone")
        val upgraded = store.reload(id)
        assertTrue(upgraded.approved)
        assertFalse(legacy.exists())
        assertTrue(approvals.listFiles()!!.single().name.startsWith("v2-"))
        store.recordPrivilegedApproval(upgraded, false)
        assertFalse(testPluginStore(app).reload(id).approved)
    }
}
