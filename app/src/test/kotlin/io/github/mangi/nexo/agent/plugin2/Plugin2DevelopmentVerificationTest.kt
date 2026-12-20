package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2DevelopmentVerificationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun everyStarterRemainsADraftEvenAfterChangingItsIdentityAndMetadata() {
        for (template in Plugin2Scaffold.TEMPLATES) {
            val dir = starter(template)
            val manifest = File(dir, "plugin.json")
            manifest.writeText(JSONObject(manifest.readText())
                .put("id", "dev.renamed").put("name", "Different name").put("version", "2.0.0")
                .put("description", "Different description").toString())
            File(dir, "README.md").writeText("A new README is not a different handler.")
            assertTrue(template, Plugin2Validator.validateDirectory(dir).ok)
            assertTrue("$template ${Plugin2Scaffold.starterMismatchPaths(dir)}", Plugin2Scaffold.isStarterOnly(dir))
            val failure = assertThrows(IllegalArgumentException::class.java) {
                Plugin2Development.prepareDevelopment(dir, "dev.renamed", null) { _, _, _ ->
                    error("The starter must fail before execution")
                }
            }
            assertTrue(failure.message.orEmpty().startsWith("PLUGIN2_STARTER_ONLY"))
        }
    }

    @Test fun toolScaffoldReportsDraftAndCannotOverwriteOrInstallTheSample() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        org.robolectric.util.ReflectionHelpers.setStaticField(Plugin2RuntimeManager::class.java, "instance", null)
        val request = JSONObject().put("action", "scaffold").put("plugin_id", "dev.unfinished").put("title", "Demo")
        val result = JSONObject(Plugin2AgentTool.execute(app, request))
        assertTrue(result.getBoolean("ok"))
        assertEquals("draft", result.getString("status"))
        assertTrue(result.getBoolean("starter_only"))
        assertFalse(result.getBoolean("operational"))
        val dir = File(result.getString("dev_dir"))
        File(dir, "README.md").writeText("My notes")
        assertTrue(runCatching { Plugin2AgentTool.execute(app, request) }.isFailure)
        assertEquals("My notes", File(dir, "README.md").readText())
        val install = JSONObject().put("action", "install").put("plugin_id", "dev.unfinished").put("path", dir.path)
        val outcome = runCatching { Plugin2AgentTool.execute(app, install) }
        assertTrue(outcome.exceptionOrNull()?.message.orEmpty().startsWith("PLUGIN2_STARTER_ONLY"))
        assertTrue(Plugin2Store(app).listRecords().isEmpty())

        File(dir, ENTRY).writeText(AUTHORED_CODE)
        val installed = JSONObject(Plugin2AgentTool.execute(app, install))
        assertEquals("installed_pending_approval", installed.getString("status"))
        assertEquals("static_validation_only", installed.getString("verification"))
        assertTrue(installed.getBoolean("enabled"))
        assertFalse(installed.getBoolean("approved"))
        assertFalse(installed.getBoolean("operational"))
    }

    @Test fun anEditedHandlerDoesNotGetFunctionalProofFromStaticValidation() {
        val dir = authored()
        assertFalse(Plugin2Scaffold.isStarterOnly(dir))
        val proof = Plugin2Development.prepareDevelopment(dir, ID, null) { _, _, _ ->
            error("No sample was provided")
        }
        assertEquals("static_validation_only", proof.verification)
        assertTrue(proof.digest.contentEquals(GitHubPluginProject.digest(dir)))
    }

    @Test fun sampleChecksExpectedOutputAndRejectsInputThatOnlyReturnsSuccess() {
        val dir = authored()
        val sample = JSONObject("""{"arguments":{"note":" hi "},"expected":{"text":"HI"}}""")
        val manifest = JSONObject(File(dir, "plugin.json").readText())
        val toolId = manifest.getJSONObject("contributes").getJSONArray("tools").getJSONObject(0).getString("id")
        sample.put("tool", toolId)
        assertThrows(IllegalArgumentException::class.java) {
            Plugin2Development.prepareDevelopment(dir, ID, sample) { root, definition, fixture ->
                verifyGitHubPluginSample(root, definition, fixture) { _, _, _ ->
                    JSONObject("""{"ok":true,"result":{"text":"unchanged"}}""")
                }
            }
        }
        val verified = Plugin2Development.prepareDevelopment(dir, ID, sample) { root, definition, fixture ->
            verifyGitHubPluginSample(root, definition, fixture) { code, handler, args ->
                assertEquals("tools.quickAction", handler)
                assertTrue(code.contains("toUpperCase"))
                assertEquals(" hi ", args.getString("note"))
                JSONObject("""{"ok":true,"result":{"text":"HI"}}""")
            }
        }
        assertEquals("quickjs_sample_passed", verified.verification)
    }

    @Test fun stagedFilesChangedAfterProofCannotReplaceInstalledCopy() {
        val dir = authored()
        val store = Plugin2Store(RuntimeEnvironment.getApplication())
        val existing = runBlocking { store.installFromDirectory(dir) }
        val existingCode = File(existing.installDir, ENTRY).readText()
        val proof = Plugin2Development.prepareDevelopment(dir, ID, null) { _, _, _ -> error("unexpected sample") }
        File(dir, ENTRY).appendText("\n// candidate changed after checking")
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { store.installVerifiedDevelopment(dir, proof.digest) {} }
        }
        val current = requireNotNull(store.findRecord(ID))
        assertEquals(existing.installDir, current.installDir)
        assertEquals(existingCode, File(current.installDir, ENTRY).readText())
    }

    @Test fun enabledDoesNotMeanApprovedOrOperational() = runBlocking {
        val store = Plugin2Store(RuntimeEnvironment.getApplication())
        val waiting = store.installFromDirectory(authored())
        val pending = run { JSONObject().withInstallationStatus(waiting, safeMode = false) }
        assertTrue(pending.getBoolean("enabled"))
        assertFalse(pending.getBoolean("approved"))
        assertFalse(pending.getBoolean("operational"))
        assertEquals("installed_pending_approval", pending.getString("status"))

        val approved = waiting.copy(approved = true)
        val safe = run { JSONObject().withInstallationStatus(approved, safeMode = true) }
        assertTrue(safe.getBoolean("approved"))
        assertFalse(safe.getBoolean("operational"))
        assertEquals("installed_safe_mode", safe.getString("status"))
        assertTrue(run { JSONObject().withInstallationStatus(approved, safeMode = false) }
            .getBoolean("operational"))
    }

    private fun starter(template: String = "ui-app"): File =
        Plugin2Scaffold.create(temp.newFolder(), ID, "Example", template)

    private fun authored() = starter().also {
        File(it, ENTRY).writeText(AUTHORED_CODE)
    }

    private companion object {
        const val ID = "dev.uppercase"
        const val ENTRY = "dist/main.js"
        const val AUTHORED_CODE = "const handlers = { 'tools.quickAction': args => ({ text: args.note.trim().toUpperCase() }) };"
    }
}
