package io.github.mangi.nexo.agent.skill

import java.io.File
import java.nio.file.Files
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublicGitHubSkillSourceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `inspection pins ref to commit tree and filters candidates by prefix`() {
        val requests = mutableListOf<Request>()
        val client = fakeClient { request ->
            requests += request
            when {
                request.url.encodedPath.endsWith("/commits/main") -> jsonResponse(
                    request,
                    commitJson(),
                )
                request.url.encodedPath.contains("/git/trees/$TREE_SHA") -> jsonResponse(
                    request,
                    JSONObject()
                        .put("truncated", false)
                        .put(
                            "tree",
                            JSONArray()
                                .put(treeEntry("SKILL.md"))
                                .put(treeEntry("skills/alpha/SKILL.md"))
                                .put(treeEntry("skills/beta/SKILL.md"))
                                .put(treeEntry("other/ignored/SKILL.md")),
                        ),
                )
                else -> error("unexpected URL ${request.url}")
            }
        }
        val source = PublicGitHubSkillSource(temporaryFolder.root, client)

        val inspection = source.inspect(
            GitHubSkillRepository("example", "skills", ref = "main", path = "skills"),
        )

        assertEquals(listOf("skills/alpha", "skills/beta"), inspection.candidates.map { it.path })
        assertEquals(COMMIT_SHA, inspection.commitSha)
        assertTrue(requests[1].url.queryParameter("recursive") == "1")
        assertTrue(requests[1].url.encodedPath.endsWith("/git/trees/$TREE_SHA"))
        requests.forEach { request -> assertNull(request.header("Authorization")) }
        source.close()
    }

    @Test
    fun `inspection rejects a different commit before reading its tree`() {
        val calls = mutableListOf<Request>()
        val client = fakeClient { request -> calls += request; jsonResponse(request, commitJson()) }
        PublicGitHubSkillSource(temporaryFolder.root, client).use { source ->
            val error = assertThrows(GitHubSkillSourceException::class.java) {
                source.inspect(GitHubSkillRepository("example", "plugins", "a".repeat(40)), includePluginManifests = true)
            }
            assertEquals("GITHUB_COMMIT_MISMATCH", error.code)
            assertEquals(1, calls.size)
        }
    }

    @Test
    fun `plugin candidates respect scope and regular file modes`() {
        fun entry(dir: String, mode: String) = treeEntry("$dir/plugin.json").put("mode", mode).put("sha", COMMIT_SHA)
        val entries = JSONArray().put(entry("samples/first", "100644")).put(entry("samples/second", "100755"))
            .put(entry("samples/link", "120000")).put(entry("samples2/other", "100644"))
        val client = fakeClient { request ->
            if (request.url.encodedPath.contains("/git/trees/")) jsonResponse(request, JSONObject().put("tree", entries))
            else jsonResponse(request, commitJson())
        }
        PublicGitHubSkillSource(temporaryFolder.root, client).use { source ->
            val repo = GitHubSkillRepository("example", "plugins", "main", "samples")
            assertTrue(source.inspect(repo).pluginManifests.isEmpty())
            val inspection = source.inspect(repo, includePluginManifests = true)
            assertEquals(listOf("samples/first", "samples/second"), inspection.pluginManifests.map { it.directory })
            assertTrue(inspection.candidates.isEmpty())
        }
    }

    @Test
    fun `download uses fixed commit codeload host and deletes temporary archive`() {
        val requests = mutableListOf<Request>()
        val client = fakeClient { request ->
            requests += request
            when (request.url.host) {
                "api.github.com" -> jsonResponse(request, commitJson())
                "codeload.github.com" -> response(
                    request = request,
                    body = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
                        .toResponseBody("application/zip".toMediaType()),
                )
                else -> error("unexpected host ${request.url.host}")
            }
        }
        val cacheDirectory = File(temporaryFolder.root, "skill-github").also { it.mkdirs() }
        val unrelated = File(cacheDirectory, "other-source.zip").apply {
            writeBytes(byteArrayOf(1))
            setLastModified(System.currentTimeMillis() - 25L * 60 * 60 * 1_000)
        }
        val staleArchive = File(cacheDirectory, "nexo-skill-github-stale.zip").also {
            it.writeBytes(byteArrayOf(1))
            it.setLastModified(System.currentTimeMillis() - 25L * 60 * 60 * 1_000)
        }
        val source = PublicGitHubSkillSource(temporaryFolder.root, client)
        lateinit var archiveFile: File

        source.downloadArchive(GitHubSkillRepository("example", "skills", ref = "main"))
            .use { archive ->
                archiveFile = archive.file
                assertTrue(archiveFile.isFile)
                assertEquals(COMMIT_SHA, archive.commitSha)
            }

        assertFalse(archiveFile.exists())
        assertFalse(staleArchive.exists())
        assertTrue(unrelated.exists())
        val download = requests.single { it.url.host == "codeload.github.com" }
        assertEquals("/$OWNER/$REPOSITORY/zip/$COMMIT_SHA", download.url.encodedPath)
        source.close()
    }

    @Test
    fun `redirects are rejected instead of following an untrusted host`() {
        val client = fakeClient { request ->
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(302)
                .message("Found")
                .header("Location", "https://example.com/archive.zip")
                .body(ByteArray(0).toResponseBody())
                .build()
        }
        val source = PublicGitHubSkillSource(temporaryFolder.root, client)

        val failure = assertThrows(GitHubSkillSourceException::class.java) {
            source.inspect(GitHubSkillRepository(OWNER, REPOSITORY, ref = "main"))
        }

        assertEquals("GITHUB_REDIRECT_REJECTED", failure.code)
        source.close()
    }

    @Test
    fun `download rejects a different commit for an already pinned sha`() {
        val source = PublicGitHubSkillSource(
            temporaryFolder.root,
            fakeClient { request -> jsonResponse(request, commitJson()) },
        )
        val pinned = "3".repeat(40)

        val failure = assertThrows(GitHubSkillSourceException::class.java) {
            source.downloadArchive(
                GitHubSkillRepository(OWNER, REPOSITORY, ref = pinned),
            )
        }

        assertEquals("GITHUB_COMMIT_MISMATCH", failure.code)
        source.close()
    }

    @Test
    fun `download cache rejects directory symlink`() {
        val external = temporaryFolder.newFolder("external-cache")
        val cacheDirectory = File(temporaryFolder.root, "skill-github")
        try {
            Files.createSymbolicLink(cacheDirectory.toPath(), external.toPath())
        } catch (error: Exception) {
            assumeNoException(error)
        }
        val source = PublicGitHubSkillSource(
            temporaryFolder.root,
            fakeClient { request -> jsonResponse(request, commitJson()) },
        )

        val failure = assertThrows(GitHubSkillSourceException::class.java) {
            source.downloadArchive(GitHubSkillRepository(OWNER, REPOSITORY, ref = "main"))
        }

        assertEquals("CACHE_UNAVAILABLE", failure.code)
        assertTrue(external.listFiles().orEmpty().isEmpty())
        source.close()
    }

    @Test
    fun `rate limited inspection pins codeload archive and scopes skills`() {
        val requests = mutableListOf<Request>()
        val client = fakeClient { request ->
            requests += request
            if (request.url.host == "api.github.com") {
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(403)
                    .message("Forbidden").body(ByteArray(0).toResponseBody()).build()
            } else {
                response(request, archive(COMMIT_SHA).toResponseBody("application/zip".toMediaType()))
            }
        }
        PublicGitHubSkillSource(temporaryFolder.root, client).use { source ->
            val repository = GitHubSkillRepository(OWNER, REPOSITORY, "main", "skills")
            val inspection = source.inspect(repository, includePluginManifests = true)
            assertEquals(COMMIT_SHA, inspection.commitSha)
            assertEquals(listOf("skills/alpha"), inspection.candidates.map { it.path })
            assertTrue(inspection.pluginManifests.isEmpty())
            assertTrue(inspection.pluginManifestsTruncated)
            source.downloadArchive(repository.copy(ref = inspection.commitSha)).use { archive ->
                assertEquals(COMMIT_SHA, archive.commitSha)
            }
        }
        assertTrue(requests.any { it.url.encodedPath.endsWith("/zip/$COMMIT_SHA") })
    }

    @Test
    fun `rate limited fallback rejects missing and mismatched archive commit`() {
        for (comment in listOf("", "2".repeat(40))) {
            val client = fakeClient { request ->
                if (request.url.host == "api.github.com") {
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(429)
                        .message("Limited").body(ByteArray(0).toResponseBody()).build()
                } else response(request, archive(comment).toResponseBody())
            }
            PublicGitHubSkillSource(temporaryFolder.root, client).use { source ->
                val failure = assertThrows(GitHubSkillSourceException::class.java) {
                    source.downloadArchive(GitHubSkillRepository(OWNER, REPOSITORY, COMMIT_SHA))
                }
                assertEquals(if (comment.isEmpty()) "INVALID_GITHUB_RESPONSE" else "GITHUB_COMMIT_MISMATCH", failure.code)
            }
        }
    }

    private fun archive(comment: String): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(output).use { zip ->
            zip.setComment(comment)
            for (path in listOf("skills-$COMMIT_SHA/skills/alpha/SKILL.md", "skills-$COMMIT_SHA/skills/plugin.json")) {
                zip.putNextEntry(java.util.zip.ZipEntry(path))
                zip.write("test".toByteArray())
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun fakeClient(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain -> handler(chain.request()) }
            .build()

    private fun commitJson(): JSONObject = JSONObject()
        .put("sha", COMMIT_SHA)
        .put(
            "commit",
            JSONObject().put("tree", JSONObject().put("sha", TREE_SHA)),
        )

    private fun treeEntry(path: String): JSONObject = JSONObject()
        .put("type", "blob")
        .put("path", path)

    private fun jsonResponse(request: Request, body: JSONObject): Response = response(
        request,
        body.toString().toResponseBody("application/json".toMediaType()),
    )

    private fun response(request: Request, body: okhttp3.ResponseBody): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body)
            .build()

    private companion object {
        const val OWNER = "example"
        const val REPOSITORY = "skills"
        const val COMMIT_SHA = "1111111111111111111111111111111111111111"
        const val TREE_SHA = "2222222222222222222222222222222222222222"
    }
}
