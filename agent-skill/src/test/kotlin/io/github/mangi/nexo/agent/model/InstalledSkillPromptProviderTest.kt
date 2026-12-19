package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.skill.SkillDeclaration
import io.github.mangi.nexo.agent.skill.SkillIndexEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstalledSkillPromptProviderTest {
    @Test
    fun emptyContextEmitsNeitherMessage() {
        val provider: PromptSkillProvider = InstalledSkillPromptProvider(SkillContext.EMPTY)
        assertFalse(provider.hasInstalledSkills)
        assertNull(provider.compactTaskMessage("ledger"))
        assertNull(provider.systemMessage("ledger"))
    }

    @Test
    fun explicitSelectionKeepsOrderAndHidesOtherMatches() {
        val provider = InstalledSkillPromptProvider(
            SkillContext(listOf(entry("ledger"), entry("alpha"), entry("beta")), listOf("beta", "alpha")),
        )
        assertTrue(provider.hasInstalledSkills)
        val compact = requireNotNull(provider.compactTaskMessage("ledger"))
        assertEquals(
            "用户本轮选择的 Skill，适用时先调用 skills_read 读取正文。\nskillId=beta beta 摘要\nskillId=alpha alpha 摘要",
            compact.getString("content"),
        )
        assertEquals("skills_read", compact.getString(LocalTextToolProtocol.LOCAL_HINT_TOOL))
        val full = requireNotNull(provider.systemMessage("ledger"))
        val body = full.getString("content")
        assertTrue(body.contains("不得改用未选择的 Skill"))
        assertTrue(body.indexOf("id=beta") in 0 until body.indexOf("id=alpha"))
        assertFalse(body.contains("ledger"))
        assertTrue(body.contains("tools=read_file 仅是上限，Runtime 会与本次运行父策略取交集。"))
        assertFalse(full.has(LocalTextToolProtocol.LOCAL_HINT_TOOL))
    }

    @Test
    fun clearMatchRequiresReadToolAndKeepsCompactReadArguments() {
        val provider = InstalledSkillPromptProvider(SkillContext(listOf(entry("ledger"))))
        val full = requireNotNull(provider.systemMessage("ledger"))
        assertEquals("system", full.getString("role"))
        assertEquals("skills_read", full.getJSONArray("_nexo_prompt_required_tools").getString(0))
        assertEquals(
            "本轮匹配到已启用的 Skill：ledger（id=ledger）。\n摘要 详情\n" +
                "先调用 skills_read 读取正文，再按用户本轮要求执行适用步骤。已读过正文就继续办事；其他流程可用 skills_list 查找。\n" +
                "读取参数：{\"skillId\":\"ledger\"}",
            full.getString("content"),
        )
    }

    @Test
    fun tiesRequireInputAndOnlyPriorityWinnerGetsCompactHint() {
        fun provider(priority: Int) = InstalledSkillPromptProvider(
            SkillContext(
                listOf(entry("alpha", priority, listOf("beta")), entry("beta")),
                listOf("alpha", "beta"),
            ),
        )
        val tied = provider(0)
        assertNull(tied.compactTaskMessage(""))
        val unresolved = requireNotNull(tied.systemMessage("")).getString("content")
        assertTrue(unresolved.contains("必须先调用 request_user_input 请用户选择，本次不自动执行任何一方流程。"))
        assertTrue(unresolved.contains("获得或读取 Skill 不会扩大工具权限。"))

        val ranked = provider(8)
        val compact = requireNotNull(ranked.compactTaskMessage("")).getString("content")
        assertTrue(compact.contains("skillId=alpha"))
        assertFalse(compact.contains("skillId=beta"))
        val resolved = requireNotNull(ranked.systemMessage("")).getString("content")
        assertTrue(resolved.contains("alpha 与 beta 冲突（8/0），选择 alpha"))
        assertFalse(resolved.contains("request_user_input"))
    }

    private fun entry(id: String, priority: Int = 0, conflicts: List<String> = emptyList()) = SkillIndexEntry(
        id = id,
        name = id,
        description = "摘要\n详情",
        declaration = SkillDeclaration(priority = priority, conflictsWith = conflicts, allowedTools = listOf("read_file")),
        rootPath = "/skills/$id",
        skillFilePath = "/skills/$id/SKILL.md",
        hasScripts = false,
        hasReferences = false,
        hasAssets = false,
        hasEvals = false,
    )
}
