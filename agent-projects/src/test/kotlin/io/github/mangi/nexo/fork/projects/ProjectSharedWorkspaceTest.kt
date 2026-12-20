package io.github.mangi.nexo.fork.projects

import android.content.Context
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import java.io.File
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ProjectSharedWorkspaceTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun newProjectKeepsOneSharedIdentity() {
        val project = UUID.randomUUID().toString()
        assertEquals("project:shared", ProjectWorkspaceRepository.sharedRunId(context, project))
        assertEquals("project:shared", ProjectWorkspaceRepository.sharedRunId(context, project))
    }

    @Test fun oneLegacyCopyRemainsAtItsOriginalPath() {
        val project = UUID.randomUUID().toString()
        createCopy(project, "conversation:old")
        assertEquals("conversation:old", ProjectWorkspaceRepository.sharedRunId(context, project))
        createCopy(project, "conversation:other")
        assertEquals("conversation:old", ProjectWorkspaceRepository.sharedRunId(context, project))
    }

    @Test fun multipleLegacyCopiesRequireExplicitSelection() {
        val project = UUID.randomUUID().toString()
        createCopy(project, "conversation:first")
        createCopy(project, "conversation:second")
        assertTrue(ProjectWorkspaceRepository.needsLegacyCopySelection(context, project))
        assertThrows(IllegalStateException::class.java) {
            ProjectWorkspaceRepository.sharedRunId(context, project)
        }
        ProjectWorkspaceRepository.selectLegacyCopy(context, project, "conversation:second")
        assertFalse(ProjectWorkspaceRepository.needsLegacyCopySelection(context, project))
        assertEquals("conversation:second", ProjectWorkspaceRepository.sharedRunId(context, project))
        assertEquals(2, ProjectWorkspaceRepository.copies(context, project).size)
    }

    @Test fun privateProjectHasNoPublishTargetAndKeepsGuidance() {
        val id = UUID.randomUUID().toString()
        val project = ProjectEntity(id, "Demo", "app", "local:$id", "Demo", "APP_WORKSPACE", 1, 1)
        fun open() = ProjectWorkspace.open(context, project, ProjectWorkspaceRepository.sharedRunId(context, id))
        val first = open()
        first.projectFile("AGENTS.md").writeText("Keep scope")
        first.projectFile("src").mkdir()
        val second = open()
        assertTrue(second.rootGuidance().contains("Keep scope"))
        assertEquals("src", second.entries("").first().first)
        assertThrows(IllegalArgumentException::class.java) { second.projectFile("../outside") }
        assertThrows(IllegalArgumentException::class.java) { second.projectFile(".git/config") }
        assertThrows(IllegalStateException::class.java) { second.publish(listOf("AGENTS.md"), "", "id") }
    }

    @Test fun repositoryIdentityAndStatusAreStable() {
        val draft = ProjectDevelopment.github("https://github.com/Org/Repo.git/")
        assertEquals("https://github.com/org/repo", draft.rootIdentityKey)
        listOf("https://foo@github.com/org/repo", "http://github.com/org/repo",
            "https://github.com/../repo", "https://github.com/org/repo?x").forEach { url ->
            assertThrows(IllegalArgumentException::class.java) { ProjectDevelopment.github(url) }
        }
        assertEquals("main · ±2 文件", ProjectDevelopment.statusLabel("## main...origin/main\n M a\n?? b\n"))
    }

    private fun createCopy(project: String, run: String) {
        val workspace = WorkspaceLayout.workspace(context.filesDir).canonicalFile
        val root = File(ProjectWorkspace.projectDirectory(workspace, project), ProjectWorkspace.hash(run))
        check(File(root, "files").mkdirs())
        File(root, "binding.json").writeText(JSONObject().put("project_id", project).put("run_id", run).toString())
    }
}
