package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
class GitHubPluginSampleTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun matchingReceiptVerifiesDeclaredQuickJsTool() {
        val project = project()
        var calls = 0
        val proof = verifyGitHubPluginSample(project.directory, project.manifest, sample()) { script, handler, args ->
            calls++
            assertEquals(File(project.directory, ENTRY).readText(), script)
            assertEquals("tools.echo", handler)
            assertEquals(1, args.length())
            assertEquals("hello", args.getString("text"))
            JSONObject("""{"ok":true,"result":{"version":"1.0.0","text":"hello"}}""")
        }
        assertEquals(1, calls)
        assertEquals("quickjs_sample_passed", proof)
    }

    @Test
    fun successfulReceiptWithDifferentResultIsRejected() {
        val project = project()
        var calls = 0
        assertThrows(IllegalArgumentException::class.java) {
            verifyGitHubPluginSample(project.directory, project.manifest, sample()) { _, _, _ ->
                calls++
                JSONObject("""{"ok":true,"result":{"text":"goodbye","version":"1.0.0"}}""")
            }
        }
        assertEquals(1, calls)
    }

    @Test
    fun missingSampleIsRejectedBeforeInvocation() {
        val project = project()
        assertThrows(IllegalArgumentException::class.java) {
            verifyGitHubPluginSample(project.directory, project.manifest, null) { _, _, _ ->
                throw AssertionError("Invoked QuickJS without a sample")
            }
        }
    }

    @Test
    fun undeclaredToolIsRejectedBeforeInvocation() {
        val project = project()
        val undeclared = sample().put("tool", "privateEcho")
        assertThrows(IllegalArgumentException::class.java) {
            verifyGitHubPluginSample(project.directory, project.manifest, undeclared) { _, _, _ ->
                throw AssertionError("Invoked a handler outside the declared tools")
            }
        }
    }

    @Test
    fun rollbackRestoresTheFirstCommitAndItsInstalledScript() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = testPluginStore(app)
        val first = project()
        val second = project(version = "2.0.0", commit = SECOND_COMMIT)
        store.installGitHubProject(first) {}
        assertInstalled(testPluginStore(app), first)

        store.installGitHubProject(second) {}
        assertInstalled(testPluginStore(app), second)
        assertEquals(listOf("1.0.0"), store.listSnapshots(ID))

        val rolledBack = testPluginStore(app).rollback(ID, "1.0.0")
        assertEquals(first.sourceUrl, rolledBack.sourcePath)
        assertInstalled(testPluginStore(app), first)
    }

    @Test
    fun differentRepositoryCannotReplacePluginWithSameId() {
        val app = RuntimeEnvironment.getApplication()
        val store = testPluginStore(app)
        val first = project()
        val other = project(version = "2.0.0", commit = SECOND_COMMIT, repository = "example/other-plugins")
        val original = runBlocking { store.installGitHubProject(first) {} }.first

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { store.installGitHubProject(other) {} }
        }

        val reopened = testPluginStore(app)
        assertInstalled(reopened, first)
        assertEquals(original.installDir, reopened.findRecord(ID)?.installDir)
        assertTrue(reopened.listSnapshots(ID).isEmpty())
    }

    private fun assertInstalled(store: Plugin2Store, expected: GitHubPluginProject) {
        val actual = requireNotNull(store.findRecord(ID))
        assertEquals("github", actual.sourceKind)
        assertEquals(expected.sourceUrl, actual.sourcePath)
        assertEquals(expected.manifest.version, actual.version)
        assertEquals(File(expected.directory, ENTRY).readText(), actual.resolveInstallFile(ENTRY).readText())
    }

    private fun sample() = JSONObject(
        """{"tool":"echo","arguments":{"text":"hello"},"expected":{"text":"hello","version":"1.0.0"}}""",
    )

    private fun project(
        version: String = "1.0.0",
        commit: String = FIRST_COMMIT,
        repository: String = "example/plugins",
    ): GitHubPluginProject {
        val dir = temp.newFolder()
        File(dir, "plugin.json").writeText(
            """
            {
              "manifestVersion": 1,
              "id": "$ID",
              "name": "Echo",
              "version": "$version",
              "runtime": {"type": "quickjs", "entry": "$ENTRY"},
              "contributes": {
                "tools": [{"id":"echo","title":"Echo","inputSchema":"echo.json","handler":"tools.echo"}]
              }
            }
            """.trimIndent(),
        )
        File(dir, "echo.json").writeText(
            """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}""",
        )
        File(dir, ENTRY).writeText(
            """
            const handlers = {
              'tools.echo': async (args) => ({ text: args.text, version: '$version' }),
              'privateEcho': async (args) => args.text
            };
            """.trimIndent(),
        )
        val report = Plugin2Validator.validateDirectory(dir)
        assertTrue(report.errors.toString(), report.ok)
        return GitHubPluginProject(
            token = dir.name,
            sourceUrl = "https://github.com/$repository/tree/$commit/examples/echo",
            directory = dir,
            manifest = requireNotNull(report.manifest),
            digest = GitHubPluginProject.digest(dir),
        )
    }

    private companion object {
        const val ID = "example.echo"
        const val ENTRY = "main.js"
        const val FIRST_COMMIT = "1111111111111111111111111111111111111111"
        const val SECOND_COMMIT = "2222222222222222222222222222222222222222"
    }
}
