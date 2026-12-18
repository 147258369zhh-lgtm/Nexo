package io.github.mangi.nexo.agent.skill

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSkillModuleTest {
    @Test
    fun skillParserAndDependencySpecParseFrontmatterCleanly() {
        val dir = Files.createTempDirectory("skill-parse").toFile()
        val md = dir.resolve("SKILL.md")
        md.writeText(
            """
            ---
            name: demo-skill
            description: Demo skill for unit tests
            skill-dependencies: skill:helper-core@>=1.0.0
            ---
            # Demo Instructions
            Run carefully.
            """.trimIndent(),
            Charsets.UTF_8,
        )
        val parsed = SkillParser.parseSkillFile(md)
        assertNotNull(parsed)
        assertEquals("demo-skill", parsed!!.frontmatter["name"])
        assertTrue(parsed.body.contains("Run carefully."))
        val deps = SkillDependencyParser.parseDeclarations(parsed.frontmatter, emptyMap())
        assertEquals(1, deps.size)
        assertEquals("helper-core", deps.single().id)
    }
}
