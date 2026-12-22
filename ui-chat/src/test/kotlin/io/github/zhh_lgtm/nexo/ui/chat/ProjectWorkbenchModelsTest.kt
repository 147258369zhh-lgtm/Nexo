package io.github.zhh_lgtm.nexo.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectWorkbenchModelsTest {
    @Test fun initIsAvailableOnlyForExplicitNonRepositoryStatus() {
        assertEquals(ProjectGitState.NOT_REPOSITORY, projectGitState("fatal: not a git repository (or any of the parent directories): .git"))
        assertEquals(ProjectGitState.UBUNTU_NOT_READY, projectGitState("UBUNTU_ENVIRONMENT_NOT_READY"))
        assertEquals(ProjectGitState.LOADING, projectGitState("正在检查 Git 状态…"))
        assertEquals(ProjectGitState.ERROR, projectGitState("fatal: unable to access remote"))
        assertEquals(ProjectGitState.REPOSITORY, projectGitState("## main"))
        assertEquals(ProjectGitState.REPOSITORY, projectGitState("## main\n?? fatal: not a git repository.txt"))
    }
    @Test fun matchesOnlyNamesAndShowsSizes() {
        val a = ProjectFileRow("a/b.txt", false, 2048)
        val b = ProjectFileRow("a/b/c", true)
        assertEquals(listOf(a), filterProjectFiles(listOf(a,b), "B."))
        assertEquals("2.0 KB", a.sizeLabel())
        assertEquals("文件夹", b.sizeLabel())
    }

    @Test fun originAliasesAreNotSwitchTargets() {
        assertEquals(listOf("main" to true, "feature/a" to false), projectBranches(
            "* main\n  remotes/origin/HEAD -> origin/main\n  remotes/origin/main\n  remotes/origin/feature/a"))
    }

    @Test fun groupsHunksIncludingHeaderLikeChangesAndUntrackedFiles() {
        val rows = projectChanges("## main\n M one two\nD  gone\n?? added",
            "diff --git a/one two b/one two\n--- a/one two\n+++ b/one two\t\n@@ -1 +1 @@\n-old\n+++ change\n" +
                "diff --git a/gone b/gone\ndeleted file mode 100644\n--- a/gone\n+++ /dev/null\n@@ -1 +0 @@\n-gone")
        assertEquals(listOf("M","D","A"), rows.map { it.kind })
        assertEquals(listOf(1,0,0), rows.map { it.added })
        assertEquals(listOf(1,1,0), rows.map { it.removed })
    }
}
