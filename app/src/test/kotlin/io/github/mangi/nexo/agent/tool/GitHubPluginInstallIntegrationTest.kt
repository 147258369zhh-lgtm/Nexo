package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.plugin2.Plugin2Scaffold
import io.github.mangi.nexo.agent.plugin2.Plugin2Store
import io.github.mangi.nexo.agent.skill.PublicGitHubSkillSource
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.db.NexoDatabase
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GitHubPluginInstallIntegrationTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var project: File
    private val requests = mutableListOf<String>()

    @Before
    fun setUp() {
        // Robolectric changes the app data directory between tests in this JVM.
        org.robolectric.util.ReflectionHelpers.setStaticField(
            io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager::class.java, "instance", null)
        NexoDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        project = Plugin2Scaffold.create(temporaryFolder.newFolder(), PLUGIN_ID, "GitHub Style", "style-mod")
    }

    @Test
    fun preparedStyleModInstallsFromPinnedCommitAndRetryReusesInstallDirectory(): Unit = runBlocking {
        val manifest = JSONObject(File(project, "plugin.json").readText())
        val version = manifest.getString("version")
        val radius = manifest.getJSONObject("contributes").getJSONObject("styleTokens")
            .getDouble("chatInputRadius").toFloat()

        localTools().use { tools ->
            val inspection = inspect(tools)
            assertTrue(inspection.toString(), inspection.getBoolean("ok"))
            assertEquals(COMMIT_SHA, inspection.getString("commitSha"))
            val item = inspection.getJSONArray("plugin_manifests").getJSONObject(0)
            assertEquals(PROJECT_PATH, item.getString("path"))
            assertEquals(PLUGIN_ID, item.getString("id"))
            val token = item.opt("prepared_project") as? String
            assertTrue(inspection.toString(), !token.isNullOrBlank())
            assertNull(Plugin2Store(context).findRecord(PLUGIN_ID))

            val args = JSONObject().put("action", "install").put("plugin_id", PLUGIN_ID).put("prepared_project", token)
            val installed = call(tools, "install", "plugin", args)
            assertTrue(installed.toString(), installed.getBoolean("ok"))
            assertEquals(PLUGIN_ID, installed.getString("installed_id"))
            assertFalse(installed.toString(), installed.getBoolean("reused"))

            val store = Plugin2Store(context)
            val record = requireNotNull(store.findRecord(PLUGIN_ID)) { installed.toString() }
            assertEquals("github", record.sourceKind)
            assertEquals("https://github.com/$REPOSITORY/tree/$COMMIT_SHA/$PROJECT_PATH", record.sourcePath)
            assertEquals(version, record.version)
            assertEquals(radius, record.manifest.contributes.styleTokens?.chatInputRadius)
            // A style override is privileged and must remain inactive until an explicit user decision.
            assertFalse(record.approved)
            assertNull(store.activeStyleTokens())
            store.recordPrivilegedApproval(record, granted = true)
            assertEquals(radius, store.activeStyleTokens()?.chatInputRadius)
            assertArrayEquals(File(project, PANEL).readBytes(), File(record.installDir, PANEL).readBytes())

            val installDir = File(record.installDir)
            val parent = requireNotNull(installDir.parentFile)
            val siblings = requireNotNull(parent.list()).toSet()
            val retry = call(tools, "retry", "plugin", args)
            assertTrue(retry.toString(), retry.getBoolean("ok"))
            assertTrue(retry.toString(), retry.getBoolean("reused"))
            assertEquals(record.installDir, Plugin2Store(context).findRecord(PLUGIN_ID)?.installDir)
            assertTrue(installDir.isDirectory)
            assertEquals(siblings, requireNotNull(parent.list()).toSet())
        }
    }

    @Test
    fun archiveMissingReferencedPanelCannotPrepareOrInstall(): Unit = runBlocking {
        localTools(omitFromZip = PANEL).use { assertPreparationRejected(it) }
    }

    @Test
    fun committedPanelWithoutRootCannotPrepareOrInstall(): Unit = runBlocking {
        File(project, PANEL).writeText("""{"v":1,"state":{}}""")
        localTools().use { assertPreparationRejected(it) }
    }

    private suspend fun assertPreparationRejected(tools: AgentLocalTools) {
        val inspection = inspect(tools)
        assertTrue(inspection.toString(), inspection.getBoolean("ok"))
        val items = inspection.getJSONArray("plugin_manifests")
        assertEquals(1, items.length())
        val item = items.getJSONObject(0)
        assertEquals(PLUGIN_ID, item.getString("id"))
        assertEquals("failed", item.getString("preparation"))
        assertEquals("PLUGIN_PROJECT_VALIDATION_FAILED", item.getString("error"))
        assertTrue(item.toString(), item.isNull("prepared_project"))
        assertNull(Plugin2Store(context).findRecord(PLUGIN_ID))
        val args = JSONObject().put("action", "install").put("plugin_id", PLUGIN_ID)
            .put("prepared_project", "00000000-0000-0000-0000-000000000000")
        val install = call(tools, "install-rejected", "plugin", args)
        assertFalse(install.toString(), install.getBoolean("ok"))
        assertNull(Plugin2Store(context).findRecord(PLUGIN_ID))
    }

    private suspend fun inspect(tools: AgentLocalTools): JSONObject {
        val args = JSONObject().put("repository", REPOSITORY).put("ref", COMMIT_SHA)
            .put("path", PROJECT_PATH).put("preparePlugin", true)
        val result = call(tools, "inspect", "skills_inspect_github", args)
        val manifestSha = gitBlobSha(File(project, "plugin.json").readBytes())
        for (url in listOf(TREE_URL, "$API/git/blobs/$manifestSha", ZIP_URL)) {
            assertTrue("Expected $url, requested $requests, tool returned $result", url in requests)
        }
        return result
    }

    private suspend fun call(tools: AgentLocalTools, id: String, name: String, args: JSONObject): JSONObject =
        JSONObject(tools.execute(AgentToolProtocol.ToolCall(id, name, args.toString())).content)

    private fun localTools(omitFromZip: String? = null): AgentLocalTools {
        val files = project.walkTopDown().filter { it.isFile }
            .associate { it.relativeTo(project).invariantSeparatorsPath to it.readBytes() }
        val tree = JSONArray()
        val blobs = mutableMapOf<String, ByteArray>()
        for ((path, bytes) in files) {
            val sha = gitBlobSha(bytes)
            blobs["$API/git/blobs/$sha"] = bytes
            tree.put(
                JSONObject().put("path", "$PROJECT_PATH/$path").put("mode", "100644")
                    .put("type", "blob").put("size", bytes.size).put("sha", sha),
            )
        }
        val archive = repositoryZip(files.filterKeys { it != omitFromZip })
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            requests += url
            val body = when (url) {
                "$API/commits/$COMMIT_SHA" -> JSONObject().put("sha", COMMIT_SHA)
                    .put("commit", JSONObject().put("tree", JSONObject().put("sha", TREE_SHA))).jsonBody()
                TREE_URL -> JSONObject().put("sha", TREE_SHA).put("truncated", false).put("tree", tree).jsonBody()
                in blobs -> {
                    val bytes = blobs.getValue(url)
                    JSONObject().put("sha", gitBlobSha(bytes)).put("size", bytes.size).put("encoding", "base64")
                        .put("content", Base64.getEncoder().encodeToString(bytes)).jsonBody()
                }
                ZIP_URL -> archive.toResponseBody("application/zip".toMediaType())
                else -> throw AssertionError("Unexpected GitHub request: $url")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build()
        }.build()
        return AgentLocalTools(
            context = context,
            logger = AndroidAgentLogger,
            githubSkillSource = PublicGitHubSkillSource(temporaryFolder.newFolder(), client),
        )
    }

    private fun JSONObject.jsonBody() = toString().toResponseBody("application/json".toMediaType())

    private fun gitBlobSha(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1")
        digest.update("blob ${bytes.size}\u0000".toByteArray(Charsets.US_ASCII))
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun repositoryZip(files: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().use { buffer ->
        ZipOutputStream(buffer).use { zip ->
            for ((path, bytes) in files) {
                zip.putNextEntry(ZipEntry("plugins-$COMMIT_SHA/$PROJECT_PATH/$path"))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        buffer.toByteArray()
    }

    private companion object {
        const val REPOSITORY = "example/plugins"
        const val PROJECT_PATH = "examples/style-mod"
        const val PLUGIN_ID = "demo.githubstyle"
        const val PANEL = "ui/panel.json"
        const val COMMIT_SHA = "1111111111111111111111111111111111111111"
        const val TREE_SHA = "2222222222222222222222222222222222222222"
        const val API = "https://api.github.com/repos/$REPOSITORY"
        const val TREE_URL = "$API/git/trees/$TREE_SHA?recursive=1"
        const val ZIP_URL = "https://codeload.github.com/$REPOSITORY/zip/$COMMIT_SHA"
    }
}
