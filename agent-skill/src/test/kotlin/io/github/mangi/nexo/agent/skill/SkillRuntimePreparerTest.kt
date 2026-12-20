package io.github.mangi.nexo.agent.skill

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SkillRuntimePreparerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun copiesVersionedScriptsAndBinaryAssetsIntoTheExistingWorkspaceWithoutExecution() {
        val fixture = fixture()
        val result = fixture.preparer.prepare(fixture.entry, fixture.workspace, "/workspace")
        val target = File(result.androidPath)
        assertEquals("/workspace/.nexo-skills/sample/${result.contentSha256}", result.linuxPath)
        assertEquals("2.0", result.version)
        assertEquals(4, result.files)
        assertTrue(File(target, "assets/template.bin").readBytes().contentEquals(byteArrayOf(0, 1, -1)))
        assertTrue(File(target, "scripts/run.sh").readText().contains("touch MUST_NOT_RUN"))
        assertFalse(File(fixture.workspace, "MUST_NOT_RUN").exists())
        assertEquals(result, fixture.preparer.prepare(fixture.entry, fixture.workspace, "/workspace"))
        assertEquals("/nexo-inputs/.nexo-skills/sample/${result.contentSha256}",
            fixture.preparer.prepare(fixture.entry, fixture.workspace, "/nexo-inputs").linuxPath)
    }

    @Test fun changingAResourceProducesANewDigestAndTamperedCopiesAreNeverOverwritten() {
        val fixture = fixture()
        val original = fixture.preparer.prepare(fixture.entry, fixture.workspace, "/workspace")
        File(original.androidPath, "references/guide.md").writeText("tampered")
        assertThrows(IllegalArgumentException::class.java) { fixture.preparer.prepare(fixture.entry, fixture.workspace, "/workspace") }
        assertEquals("tampered", File(original.androidPath, "references/guide.md").readText())
        File(fixture.entry.rootPath, "references/guide.md").writeText("new revision")
        val updated = fixture.preparer.prepare(fixture.entry, fixture.workspace, "/workspace")
        assertNotEquals(original.contentSha256, updated.contentSha256)
        assertEquals("new revision", File(updated.androidPath, "references/guide.md").readText())
    }

    @Test fun limitsAndDisabledOrForeignSkillsFailBeforeCreatingRuntimeFiles() {
        val fixture = fixture()
        assertThrows(IllegalArgumentException::class.java) { fixture.preparer.prepare(fixture.entry.copy(enabled = false), fixture.workspace, "/workspace") }
        assertThrows(IllegalArgumentException::class.java) {
            SkillRuntimePreparer(fixture.skillsRoot, maxFileBytes = 8).prepare(fixture.entry, fixture.workspace, "/workspace")
        }
        assertThrows(IllegalArgumentException::class.java) { fixture.preparer.prepare(fixture.entry.copy(id = "../escape"), fixture.workspace, "/workspace") }
        assertFalse(File(fixture.workspace, ".nexo-skills").exists())
    }

    @Test fun sourceAndDestinationSymlinksCannotReadOrWriteOutsideTheirRoots() {
        val fixture = fixture()
        val outside = temporary.newFolder("outside")
        File(outside, "secret").writeText("untouched")
        val sourceLink = File(fixture.entry.rootPath, "references/link")
        try { Files.createSymbolicLink(sourceLink.toPath(), outside.toPath()) }
        catch (error: Exception) { assumeNoException("OS does not allow symlinks", error) }
        assertThrows(IllegalArgumentException::class.java) { fixture.preparer.prepare(fixture.entry, fixture.workspace, "/workspace") }
        Files.delete(sourceLink.toPath())
        Files.createSymbolicLink(File(fixture.workspace, ".nexo-skills").toPath(), outside.toPath())
        assertThrows(IllegalArgumentException::class.java) { fixture.preparer.prepare(fixture.entry, fixture.workspace, "/workspace") }
        assertEquals(listOf("secret"), outside.listFiles().orEmpty().map { it.name })
        assertEquals("untouched", File(outside, "secret").readText())
    }

    @Test fun defaultLimitsPermitLargeInstalledResourcesAndPreserveDigestFormat() {
        val fixture = fixture()
        val large = File(fixture.entry.rootPath, "assets/large.bin")
        large.outputStream().buffered().use { output ->
            val block = ByteArray(1024 * 1024) { (it % 251).toByte() }
            repeat(33) { output.write(block) }
        }
        val result = fixture.preparer.prepare(fixture.entry, fixture.workspace, "/workspace")
        assertEquals(large.length(), File(result.androidPath, "assets/large.bin").length())
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        File(fixture.entry.rootPath).walkTopDown().filter { it.isFile }.toList()
            .sortedBy { it.relativeTo(File(fixture.entry.rootPath)).invariantSeparatorsPath }.forEach { file ->
                val relative = file.relativeTo(File(fixture.entry.rootPath)).invariantSeparatorsPath
                digest.update(relative.toByteArray(Charsets.UTF_8))
                digest.update(0.toByte())
                digest.update(file.length().toString().toByteArray(Charsets.UTF_8))
                digest.update(0.toByte())
                file.inputStream().use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
            }
        assertEquals(digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }, result.contentSha256)
        assertEquals(result, fixture.preparer.prepare(fixture.entry, fixture.workspace, "/workspace"))
    }

    @Test fun totalLimitRejectsResourcesWithoutLeavingStagingFiles() {
        val fixture = fixture()
        File(fixture.entry.rootPath, "assets/extra.bin").writeBytes(ByteArray(1024))
        val preparer = SkillRuntimePreparer(fixture.skillsRoot, maxFileBytes = 2048, maxTotalBytes = 1024)
        assertThrows(IllegalArgumentException::class.java) { preparer.prepare(fixture.entry, fixture.workspace, "/workspace") }
        assertTrue(fixture.workspace.walkTopDown().none { it.name.startsWith(".prepare-") })
    }

    private fun fixture(): Fixture {
        val base = temporary.newFolder()
        val root = File(base, "skills").apply { mkdir() }
        val skill = File(root, "sample").apply { mkdir() }
        File(skill, "SKILL.md").writeText("---\nname: sample\ndescription: Sample portable Skill\nversion: '2.0'\n---\nRead references/guide.md")
        File(skill, "scripts").mkdir()
        File(skill, "scripts/run.sh").writeText("#!/bin/sh\ntouch MUST_NOT_RUN\n")
        File(skill, "references").mkdir()
        File(skill, "references/guide.md").writeText("guide")
        File(skill, "assets").mkdir()
        File(skill, "assets/template.bin").writeBytes(byteArrayOf(0, 1, -1))
        val workspace = File(base, "workspace").apply { mkdir() }
        return Fixture(root, workspace, SkillRuntimePreparer(root), SkillIndexEntry(
            id = "sample", name = "sample", description = "Sample portable Skill", rootPath = skill.absolutePath,
            skillFilePath = File(skill, "SKILL.md").absolutePath,
            hasScripts = true, hasReferences = true, hasAssets = true, hasEvals = false,
        ))
    }

    private data class Fixture(val skillsRoot: File, val workspace: File, val preparer: SkillRuntimePreparer, val entry: SkillIndexEntry)
}
