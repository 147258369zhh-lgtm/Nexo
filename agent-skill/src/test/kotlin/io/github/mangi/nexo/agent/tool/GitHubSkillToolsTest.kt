package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.skill.PublicGitHubSkillSource
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GitHubSkillToolsTest {
    @get:Rule val cache = TemporaryFolder()

    @Test
    fun closedSourcePropagatesRunCancellationInsteadOfReturningAnOrdinaryFailure() {
        val source = PublicGitHubSkillSource(cache.root, OkHttpClient())
        val handler = GitHubSkillTools(
            null, source, null, null, mutableSetOf(), AtomicBoolean(), { true },
        ) { _, _, _, _ -> error("must not inspect a cancelled source") }
        handler.close()
        assertThrows(AgentRunCancelledException::class.java) { handler.skillsListCurated() }
    }
}
