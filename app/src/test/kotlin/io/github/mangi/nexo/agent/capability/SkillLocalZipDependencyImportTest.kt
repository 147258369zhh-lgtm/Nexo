package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.skill.SkillInstallErrorCode
import io.github.mangi.nexo.agent.skill.SkillInstallResult
import io.github.mangi.nexo.agent.skill.SkillRuntime
import io.github.mangi.nexo.agent.skill.skillInstallerWorkRoot
import io.github.mangi.nexo.data.db.NexoDatabase
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SkillLocalZipDependencyImportTest {
    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        NexoDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        SkillRuntime.resetForTests()
        File(context.filesDir, ".nexo-skill-installer").deleteRecursively()
        File(context.filesDir, "capability-center").deleteRecursively()
        File(context.filesDir, "skills").deleteRecursively()
    }

    @Test
    fun parentJournalExistsBeforeFirstDependencyAndSecondFailureRollsBackFirst() = runBlocking {
        val baseZip = skillZip("base", "---\nname: base\ndescription: Base dependency.\n---\n")
        val failingZip = skillZip("failing", "---\nname: failing\ndescription: Failing dependency.\n---\n")
        val baseDigest = sha256(baseZip)
        val failingDigest = sha256(failingZip)
        val catalog = JSONObject()
            .put("schema", "nexo-skill-catalog/v1")
            .put(
                "skills",
                JSONArray()
                    .put(catalogEntry("base", baseDigest, "https://skills.example/base.zip"))
                    .put(catalogEntry("failing", failingDigest, "https://skills.example/failing.zip")),
            )
        var parentObservedBeforeBase = false
        var parentJournalObservation = ""
        var baseInstallStarted = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            if (path == "/catalog.json") {
                return@addInterceptor response(request, catalog.toString().toByteArray(), "application/json")
            }
            if (path == "/base.zip") return@addInterceptor response(request, baseZip, "application/zip")
            // 首个依赖已开始安装后才模拟第二个依赖安装失败，覆盖真实回滚路径。
            if (path == "/failing.zip" && baseInstallStarted) {
                return@addInterceptor Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(503)
                    .message("Injected failure")
                    .body(ByteArray(0).toResponseBody("application/zip".toMediaType()))
                    .build()
            }
            response(request, failingZip, "application/zip")
        }.build()
        val market = SkillMarketService(context, client) { dependencyId ->
            if (dependencyId == "base") {
                baseInstallStarted = true
                val workRoot = skillInstallerWorkRoot(File(context.filesDir, "skills"))
                parentJournalObservation = workRoot.absolutePath + " -> " + workRoot.listFiles().orEmpty().joinToString { child ->
                    child.name + "(journal=" + File(child, io.github.mangi.nexo.agent.skill.JOURNAL_FILE_NAME).isFile + ")"
                }
                parentObservedBeforeBase = workRoot.listFiles().orEmpty().any { child ->
                    child.name.startsWith("dependency-operation-") &&
                        File(child, io.github.mangi.nexo.agent.skill.JOURNAL_FILE_NAME).isFile
                }
            }
        }
        val index = SkillRuntime.createIndexService(context)

        try {
            market.saveSources(listOf(httpSource()))
            val result = market.installLocalZip(
                openStream = {
                    skillZip(
                        "atomic-root",
                        "---\nname: atomic-root\ndescription: Root.\nskill-dependencies: [base, failing]\n---\n",
                    ).inputStream()
                },
                replaceUserSkill = false,
                expectedReplacementId = null,
                expectedArchiveSha256 = null,
            )

            assertTrue(result.toString(), result is SkillInstallResult.Failure)
            assertTrue(
                "parent journal must exist before first dependency write: " +
                    parentJournalObservation + "; result=" + result,
                parentObservedBeforeBase,
            )
            assertFalse(File(context.filesDir, "skills/base").exists())
            assertFalse(File(context.filesDir, "skills/failing").exists())
            assertFalse(File(context.filesDir, "skills/atomic-root").exists())
            assertTrue(index.dependentsOf("base").isEmpty())
            assertFalse(File(context.filesDir, "skills/base/SKILL.md").exists())
        } finally {
            market.close()
        }
    }

    @After
    fun tearDown() {
        NexoDatabase.closeForTests()
        SkillRuntime.resetForTests()
    }

    @Test
    fun installsVerifiedCatalogDependencyAndFailsClosedWhenSourceIsMissing() = runBlocking {
        val dependencyZip = skillZip("base", "---\nname: base\ndescription: Base dependency.\n---\n")
        val dependencyDigest = sha256(dependencyZip)
        val catalog = JSONObject()
            .put("schema", "nexo-skill-catalog/v1")
            .put(
                "skills",
                JSONArray().put(
                    JSONObject()
                        .put("id", "base")
                        .put("name", "Base")
                        .put("version", "1.0.0")
                        .put("archiveUrl", "https://skills.example/base.zip")
                        .put("archiveSha256", dependencyDigest)
                        .put("dependencies", JSONArray()),
                ),
            )
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (body, type) = if (request.url.encodedPath == "/catalog.json") {
                catalog.toString().toByteArray() to "application/json"
            } else {
                dependencyZip to "application/zip"
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody(type.toMediaType()))
                .build()
        }.build()
        val market = SkillMarketService(context, client)

        try {
            market.saveSources(listOf(httpSource()))
            val imported = market.installLocalZip(
                openStream = { skillZip("root-skill", "---\nname: root-skill\ndescription: Root skill.\nskill-dependencies: base\n---\n").inputStream() },
                replaceUserSkill = false,
                expectedReplacementId = null,
                expectedArchiveSha256 = null,
            )

            assertTrue(imported.toString(), imported is SkillInstallResult.Success)
            assertTrue(File(context.filesDir, "skills/base/SKILL.md").isFile)
            assertTrue(File(context.filesDir, "skills/root-skill/SKILL.md").isFile)
            val provenance = SkillRuntime.createProvenanceStore(context).readAll()
            assertEquals("local_zip", provenance["root-skill"]?.sourceType)
            assertEquals("test-catalog", provenance["base"]?.sourceId)
            assertEquals(setOf("root-skill"), SkillRuntime.createIndexService(context).dependentsOf("base"))

            market.saveSources(emptyList())
            val rejected = market.installLocalZip(
                openStream = {
                    skillZip(
                        "root-without-source",
                        "---\nname: root-without-source\ndescription: Root skill.\nskill-dependencies: missing-source\n---\n",
                    ).inputStream()
                },
                replaceUserSkill = false,
                expectedReplacementId = null,
                expectedArchiveSha256 = null,
            ) as SkillInstallResult.Failure

            assertEquals(SkillInstallErrorCode.DEPENDENCY_SETUP_REQUIRED, rejected.error.code)
            assertTrue(rejected.error.message.contains("没有可用来源"))
            assertFalse(File(context.filesDir, "skills/root-without-source").exists())
        } finally {
            market.close()
        }
    }


    @Test
    fun interruptedChildInstallRollsBackJournalBeforeRethrowing() = runBlocking {
        val zip = skillZip("base", "---\nname: base\ndescription: Base.\n---\n")
        val catalog = JSONObject().put("schema", "nexo-skill-catalog/v1").put(
            "skills", JSONArray().put(catalogEntry("base", sha256(zip), "https://skills.example/base.zip")),
        )
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath == "/catalog.json") {
                response(request, catalog.toString().toByteArray(), "application/json")
            } else {
                response(request, zip, "application/zip")
            }
        }.build()
        SkillMarketService(context, client) { throw kotlinx.coroutines.CancellationException("interrupted") }.use { market ->
            market.saveSources(listOf(httpSource()))
            val root = skillZip("cancel-root", "---\nname: cancel-root\ndescription: Root.\nskill-dependencies: [base]\n---\n")
            val outcome = runCatching { market.installLocalZip({ root.inputStream() }, false, null, null) }
            assertTrue(outcome.toString(), outcome.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            val work = skillInstallerWorkRoot(File(context.filesDir, "skills"))
            assertFalse(work.listFiles().orEmpty().any { it.name.startsWith("dependency-operation-") })
            assertTrue(SkillRuntime.createIndexService(context).dependentsOf("base").isEmpty())
        }
    }

    @Test
    fun nestedDependenciesKeepEveryEdgeAndAnUnrelatedReaderCannotRecoverTheParent() = runBlocking {
        val index = SkillRuntime.createIndexService(context)
        var checkedReader = false
        val base = archive("inner-base")
        val middle = archive("middle", "inner-base")
        newMarket(mapOf("inner-base" to base, "middle" to middle)) { id ->
            if (id == "middle") {
                val err = runCatching { index.listSkillsForManagement(forceRefresh = true) }.exceptionOrNull()
                assertTrue(err is io.github.mangi.nexo.agent.skill.SkillRecoveryRequiredException)
                checkedReader = true
            }
        }.use { market ->
            val result = market.installLocalZip({ archive("outer-root", "middle").inputStream() }, false, null, null)
            assertTrue(result.toString(), result is SkillInstallResult.Success)
            assertTrue(checkedReader)
            assertEquals(setOf("outer-root"), index.dependentsOf("middle"))
            assertEquals(setOf("middle"), index.dependentsOf("inner-base"))
        }
    }

    @Test
    fun badOwnerSnapshotAbortsBeforePublishingJournalOrChangingTheGraph() = runBlocking {
        val index = SkillRuntime.createIndexService(context)
        index.recordInstalledSkillDependencies("old-owner", setOf("old-child"))
        val file = File(context.filesDir, "capability-center/skill-dependencies.json")
        val previous = file.readText()
        val damaged = JSONObject(previous).apply { getJSONObject("owners").put("invalid-owner", 3) }.toString()
        file.writeText(damaged)
        newMarket(mapOf("new-child" to archive("new-child"))).use { market ->
            val result = market.installLocalZip({ archive("new-root", "new-child").inputStream() }, false, null, null)
            assertTrue(result.toString(), result is SkillInstallResult.Failure)
            assertEquals(damaged, file.readText())
            val work = skillInstallerWorkRoot(File(context.filesDir, "skills"))
            assertFalse(work.listFiles().orEmpty().any { it.name.startsWith("dependency-operation-") })
            assertFalse(File(context.filesDir, "skills/new-child").exists())
            file.writeText(previous)
            assertEquals(setOf("old-owner"), index.dependentsOf("old-child"))
        }
    }

    @Test
    fun wrongArchiveIdentityCannotInstallUnderAnotherCatalogEntry() = runBlocking {
        val zip = archive("other-package")
        newMarket(mapOf("expected-package" to zip)).use { market ->
            val result = market.installLocalZip({ archive("check-root", "expected-package").inputStream() }, false, null, null)
            assertTrue(result.toString(), result is SkillInstallResult.Failure)
            assertFalse(File(context.filesDir, "skills/check-root").exists())
            assertFalse(File(context.filesDir, "skills/expected-package").exists())
            assertFalse(File(context.filesDir, "skills/other-package").exists())
        }
    }

    @Test
    fun replacementWithoutNewInstallsPreservesOldEdgesOnFailureAndClearsThemOnSuccess() = runBlocking {
        val index = SkillRuntime.createIndexService(context)
        newMarket(mapOf("existing-child" to archive("existing-child"))).use { market ->
            val root = archive("zip-owner", "existing-child")
            val installed = market.installLocalZip({ root.inputStream() }, false, null, null)
            assertTrue(installed.toString(), installed is SkillInstallResult.Success)
            val clean = archive("zip-owner")
            val rejected = market.installLocalZip({ clean.inputStream() }, true, "zip-owner", sha256(root))
            assertTrue(rejected.toString(), rejected is SkillInstallResult.Failure)
            assertEquals(setOf("zip-owner"), index.dependentsOf("existing-child"))
            val replaced = market.installLocalZip({ clean.inputStream() }, true, "zip-owner", sha256(clean))
            assertTrue(replaced.toString(), replaced is SkillInstallResult.Success)
            assertTrue(index.dependentsOf("existing-child").isEmpty())
        }
    }

    private fun archive(id: String, dependency: String? = null): ByteArray {
        val rule = dependency?.let { "skill-dependencies: [$it]\n" }.orEmpty()
        return skillZip(id, "---\nname: $id\ndescription: Example.\n" + rule + "---\n")
    }

    private fun newMarket(archives: Map<String, ByteArray>, observe: (String?) -> Unit = {}): SkillMarketService {
        val entries = JSONArray()
        archives.forEach { (id, bytes) -> entries.put(catalogEntry(id, sha256(bytes), "https://skills.example/$id.zip")) }
        val catalog = JSONObject().put("schema", "nexo-skill-catalog/v1").put("skills", entries)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            if (path == "/catalog.json") {
                response(request, catalog.toString().toByteArray(), "application/json")
            } else {
                response(request, archives.getValue(path.removePrefix("/").removeSuffix(".zip")), "application/zip")
            }
        }.build()
        return SkillMarketService(context, client, observe).apply { saveSources(listOf(httpSource())) }
    }

    private fun httpSource() = SkillSourceDefinition(
        id = "test-catalog",
        name = "Test catalog",
        type = SkillSourceType.HTTP_CATALOG,
        location = "https://skills.example/catalog.json",
        trust = SkillSourceTrust.CUSTOM,
    )

    private fun catalogEntry(id: String, digest: String, archiveUrl: String) = JSONObject()
        .put("id", id)
        .put("name", id)
        .put("version", "1.0.0")
        .put("archiveUrl", archiveUrl)
        .put("archiveSha256", digest)
        .put("dependencies", JSONArray())

    private fun response(request: okhttp3.Request, bytes: ByteArray, type: String): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(bytes.toResponseBody(type.toMediaType()))
            .build()

    private fun skillZip(id: String, markdown: String): ByteArray = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("SKILL.md"))
            zip.write(markdown.toByteArray())
            zip.closeEntry()
        }
    }.toByteArray()

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
}
