package io.github.mangi.nexo.agent.skill

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import io.github.mangi.nexo.data.db.NexoDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [36], shadows = [io.github.mangi.nexo.agent.cloud.CloudAtomicFileRenameShadow::class])
class SkillRuntimeTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Before
    fun setUp() {
        resetSkillTestDatabase(RuntimeEnvironment.getApplication())
    }

    @Test
    fun backgroundRegistryUpdatesAreVisibleThroughRoom() {
        val context = RuntimeEnvironment.getApplication()
        val root = temporaryFolder.newFolder("background-registry")
        val manifest = File(root, "background-skill/SKILL.md")
        manifest.parentFile!!.mkdirs()
        manifest.writeText("---\nname: background-skill\ndescription: Background registry test\n---\nBody\n")
        val service = SkillRuntime.createIndexService(context, root)
        val executor = Executors.newSingleThreadExecutor()
        try {
            executor.submit { service.setSkillEnabled("background-skill", false) }.get(30, TimeUnit.SECONDS)
            val stored = runBlocking { NexoDatabase.get(context).skillDao().registryEntries() }
            assertFalse(stored.single { it.skillId == "background-skill" }.enabled)
            assertFalse(service.listSkillsForManagement(forceRefresh = true).single { it.id == "background-skill" }.enabled)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun dependencyReadFailureAfterRegistryRemovalRestoresDeletedSkill() {
        val context = RuntimeEnvironment.getApplication()
        val root = temporaryFolder.newFolder("dependency-rollback")
        val manifest = File(root, "old-skill/SKILL.md")
        manifest.parentFile!!.mkdirs()
        val original = "---\nname: old-skill\ndescription: Keep this skill.\n---\nBody\n"
        manifest.writeText(original)
        val graph = File(context.filesDir, "capability-center/skill-dependencies.json")
        val previous = SkillRegistryEntry(enabled = false)
        val entries = linkedMapOf("old-skill" to previous)
        var beforeDelete: String? = null
        val registry = object : SkillRegistryStore {
            override fun readStrict() = LinkedHashMap(entries)
            override fun write(entries: Map<String, SkillRegistryEntry>) {
                replaceRegistry(entries)
                beforeDelete?.let { graph.writeText(it) }
            }
            private fun replaceRegistry(snapshot: Map<String, SkillRegistryEntry>) {
                entries.clear()
                entries.putAll(snapshot)
            }
            override fun set(skillId: String, entry: SkillRegistryEntry) {
                entries[skillId] = entry
            }
            override fun remove(skillId: String) {
                entries.remove(skillId)
                beforeDelete = graph.readText()
                graph.writeText("broken")
            }
        }
        val index = SkillIndexService(context, root, registry)
        index.recordInstalledSkillDependencies("old-skill", listOf("dependency"))
        assertFalse(index.listSkillsForManagement().single { it.id == "old-skill" }.enabled)
        org.junit.Assert.assertThrows(org.json.JSONException::class.java) {
            index.deleteSkill("old-skill")
        }
        assertEquals(original, manifest.readText())
        assertEquals(previous, entries["old-skill"])
        assertEquals(setOf("dependency"), index.snapshotInstalledSkillDependencies()["old-skill"])
    }

    @Test
    fun registryFailureCannotReenableSkillsOrReplaceTheExistingRegistry() {
        val root = temporaryFolder.newFolder("unavailable-registry")
        val manifest = File(root, "disabled/SKILL.md")
        manifest.parentFile!!.mkdirs()
        val original = "---\nname: disabled\ndescription: disabled test\n---\nBody\n"
        manifest.writeText(original)
        val unavailable = java.io.IOException("registry unavailable")
        val registry = object : SkillRegistryStore {
            override fun readStrict(): LinkedHashMap<String, SkillRegistryEntry> = throw unavailable
            override fun write(entries: Map<String, SkillRegistryEntry>) = error("unexpected replacement")
            override fun set(skillId: String, entry: SkillRegistryEntry) = error("unexpected upsert")
            override fun remove(skillId: String) = error("unexpected deletion")
        }
        val index = SkillIndexService(RuntimeEnvironment.getApplication(), root, registry)
        org.junit.Assert.assertSame(unavailable, runCatching { index.listInstalledSkills() }.exceptionOrNull())
        assertEquals(original, manifest.readText())
        assertEquals(listOf("disabled"), root.listFiles().orEmpty().filter { !it.name.startsWith(".") }.map { it.name })
    }

    @Test
    fun editingPreservesIdMetadataAndResourcesAndRejectsStaleRevision() {
        val root = temporaryFolder.newFolder("edit-skills")
        val dir = File(root, "original-id").also { it.mkdirs() }
        val manifest = File(dir, "SKILL.md")
        manifest.writeText("---\nname: original-id\nnexa-display-name: Imported title\ndescription: Existing description\nmetadata:\n  owner: test\n---\n\nOld body\n")
        val resource = File(dir, "references/example.md").also { it.parentFile!!.mkdirs(); it.writeText("keep") }
        val service = SkillRuntime.createIndexService(RuntimeEnvironment.getApplication(), root)
        val draft = service.readForEdit("original-id")
        assertEquals("Imported title", draft.name)
        service.saveEdit("original-id", "新名称", "New body", draft.revision)
        assertFalse(manifest.readText().lineSequence().any { it.startsWith("nexa-display-name:") })
        val saved = service.listSkillsForManagement(forceRefresh = true).single { it.id == "original-id" }
        assertEquals("新名称", saved.name)
        assertEquals("Existing description", saved.description)
        assertEquals("keep", resource.readText())
        assertEquals("New body", service.readForEdit("original-id").body)
        assertTrue(runCatching { service.saveEdit("original-id", "stale", "stale", draft.revision) }.isFailure)
        assertEquals("新名称", service.readForEdit("original-id").name)
    }

    @Test
    fun conflictingSkillDisplayNameKeysRemainUntouchedAndPreferTheNexoValue() {
        val root = temporaryFolder.newFolder("skill-display-conflict")
        val directory = File(root, "display-conflict").apply { mkdirs() }
        val manifest = File(directory, "SKILL.md")
        val original = "---\nname: display-conflict\nnexa-display-name: Legacy title\nnexo-display-name: Current title\n---\n\nBody\n"
        manifest.writeText(original)
        val service = SkillRuntime.createIndexService(RuntimeEnvironment.getApplication(), root)

        val entry = service.listSkillsForManagement(forceRefresh = true).single { it.id == "display-conflict" }

        assertEquals("Current title", entry.name)
        assertEquals(original, manifest.readText())
    }

    @Test
    fun seedBuiltinSkillsDoesNotOverwriteExistingBuiltinData() {
        val service = SkillRuntime.createIndexService(
            context = RuntimeEnvironment.getApplication(),
            skillsRoot = temporaryFolder.newFolder("skills"),
        )
        service.seedBuiltinSkillsIfNeeded()
        val errorsFile = File(
            temporaryFolder.root,
            "skills/self-improving-agent/data/ERRORS.md",
        )
        errorsFile.parentFile?.mkdirs()
        errorsFile.writeText("preserve existing learning\n")

        service.seedBuiltinSkillsIfNeeded()

        assertEquals("preserve existing learning\n", errorsFile.readText())

        service.listSkillsForManagement()
        val userSkill = File(temporaryFolder.root, "skills/cache-probe/SKILL.md")
        userSkill.parentFile?.mkdirs()
        userSkill.writeText(
            """
            ---
            name: cache-probe
            description: Verify explicit index refresh.
            ---

            # Cache probe
            """.trimIndent()
        )

        assertFalse(service.listSkillsForManagement().any { it.id == "cache-probe" })
        assertTrue(
            service.listSkillsForManagement(forceRefresh = true).any { it.id == "cache-probe" }
        )
    }

    @Test
    fun builtinSkillInstallerManifestAndFileHaveValidMetadata() {
        val workingDirectory = File(requireNotNull(System.getProperty("user.dir")))
        val assetsRoot = listOf(
            File(workingDirectory, "app/src/main/assets"),
            File(workingDirectory, "src/main/assets"),
        ).first { it.isDirectory }
        val manifest = JSONObject(File(assetsRoot, "builtin_skills/manifest.json").readText())
        val skills = manifest.getJSONArray("skills")
        val installer = (0 until skills.length())
            .map { skills.getJSONObject(it) }
            .single { it.getString("id") == "skill-installer" }

        assertTrue(installer.getString("description").isNotBlank())
        val parsed = SkillParser.parseSkillFile(File(assetsRoot, installer.getString("assetPath") + "/SKILL.md"))
        assertEquals("skill-installer", parsed?.frontmatter?.get("name"))
        assertTrue(parsed?.frontmatter?.get("description").orEmpty().isNotBlank())
    }

    @Test
    fun scanAndDeleteNeverFollowSkillDirectorySymlinkOutsideRoot() {
        val skillsRoot = temporaryFolder.newFolder("symlink-skills")
        val externalRoot = temporaryFolder.newFolder("external-skill")
        val externalSkill = File(externalRoot, "SKILL.md")
        externalSkill.writeText(
            "---\nname: external-skill\ndescription: Must remain outside.\n---\n"
        )
        val link = File(skillsRoot, "linked-skill")
        try {
            Files.createSymbolicLink(link.toPath(), externalRoot.toPath())
        } catch (error: Exception) {
            assumeNoException(error)
        }
        val service = SkillRuntime.createIndexService(
            context = RuntimeEnvironment.getApplication(),
            skillsRoot = skillsRoot,
        )

        val indexed = service.listSkillsForManagement(forceRefresh = true)

        assertFalse(indexed.any { it.id == "external-skill" })
        assertFalse(service.deleteSkill("external-skill"))
        assertTrue(externalSkill.isFile)
        assertTrue(externalSkill.readText().contains("Must remain outside"))
    }

    @Test
    fun scanRejectsSymlinkedSkillFileAndNormalDeleteUsesPrivateBackupFlow() {
        val skillsRoot = temporaryFolder.newFolder("delete-skills")
        val externalFile = File(temporaryFolder.newFolder("external-file"), "SKILL.md")
        externalFile.writeText(
            "---\nname: linked-file\ndescription: Must not be indexed.\n---\n"
        )
        val linkedRoot = File(skillsRoot, "linked-file").also { it.mkdirs() }
        try {
            Files.createSymbolicLink(File(linkedRoot, "SKILL.md").toPath(), externalFile.toPath())
        } catch (error: Exception) {
            assumeNoException(error)
        }
        val normalRoot = File(skillsRoot, "normal-user").also { it.mkdirs() }
        File(normalRoot, "SKILL.md").writeText(
            "---\nname: normal-user\ndescription: Delete this user Skill.\n---\n"
        )
        val externalDirectory = temporaryFolder.newFolder("delete-external-directory")
        val externalMarker = File(externalDirectory, "keep.txt").also {
            it.writeText("nested symlink target must survive")
        }
        try {
            Files.createSymbolicLink(
                File(normalRoot, "linked-external").toPath(),
                externalDirectory.toPath(),
            )
        } catch (error: Exception) {
            assumeNoException(error)
        }
        val service = SkillRuntime.createIndexService(
            context = RuntimeEnvironment.getApplication(),
            skillsRoot = skillsRoot,
        )

        val indexed = service.listSkillsForManagement(forceRefresh = true)

        assertFalse(indexed.any { it.id == "linked-file" })
        assertTrue(indexed.any { it.id == "normal-user" })
        assertTrue(service.deleteSkill("normal-user"))
        assertFalse(normalRoot.exists())
        assertTrue(externalFile.exists())
        assertTrue(externalMarker.isFile)
        assertEquals("nested symlink target must survive", externalMarker.readText())
        assertTrue(
            service.listSkillsForManagement(forceRefresh = true).none { it.id == "normal-user" }
        )
    }

    @Test
    fun builtinCleanupUnlinksDirectorySymlinkWithoutDeletingExternalContent() {
        val skillsRoot = temporaryFolder.newFolder("builtin-link-skills")
        val externalRoot = temporaryFolder.newFolder("builtin-link-external")
        val externalMarker = File(externalRoot, "SKILL.md").also {
            it.writeText("external content must survive")
        }
        val targetLink = File(skillsRoot, "self-improving-agent")
        try {
            Files.createSymbolicLink(targetLink.toPath(), externalRoot.toPath())
        } catch (error: Exception) {
            assumeNoException(error)
        }

        assertFalse(isSafeBuiltinSkillInstallation(targetLink))
        val deleted = deleteSkillPathWithoutFollowingLinks(skillsRoot, targetLink)

        assertTrue(deleted)
        assertFalse(Files.exists(targetLink.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(externalMarker.isFile)
        assertEquals("external content must survive", externalMarker.readText())
    }
}
