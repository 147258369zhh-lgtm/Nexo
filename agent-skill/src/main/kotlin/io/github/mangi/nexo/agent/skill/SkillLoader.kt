package io.github.mangi.nexo.agent.skill

import java.io.File
import java.nio.file.Files

class SkillLoader(private val skillsRoot: File) {
    private val canonicalSkillsRoot = skillsRoot.canonicalFile
    private val resourceReader = SkillResourceReader(skillsRoot)

    fun load(entry: SkillIndexEntry, triggerReason: String): ResolvedSkillContext? =
        SkillMutationLock.withLock(skillsRoot) {
            loadAfterRecovery(entry, triggerReason)
        }

    private fun loadAfterRecovery(
        entry: SkillIndexEntry,
        triggerReason: String,
    ): ResolvedSkillContext? {
        if (!entry.installed) return null
        val requestedRoot = File(entry.rootPath)
        if (Files.isSymbolicLink(requestedRoot.toPath())) return null
        val skillDir = runCatching { requestedRoot.canonicalFile }.getOrNull() ?: return null
        val rootPath = canonicalSkillsRoot.toPath()
        val skillPath = skillDir.toPath()
        if (!skillPath.startsWith(rootPath) || skillPath == rootPath) return null
        val skillFile = File(skillDir, "SKILL.md")
        if (Files.isSymbolicLink(skillFile.toPath())) return null
        val parsed = SkillParser.parseSkillFile(skillFile) ?: return null
        val loadedReferences = when (val resources = resourceReader.listResources(entry, "references")) {
            is SkillResourceListResult.Success -> resources.resources.map { it.relativePath }
            is SkillResourceListResult.Failure -> emptyList()
        }
        return ResolvedSkillContext(
            skillId = entry.id,
            frontmatter = parsed.frontmatter,
            metadata = entry.metadata,
            bodyMarkdown = parsed.body,
            loadedReferences = loadedReferences,
            scriptsDir = File(skillDir, "scripts").takeIf { it.isDirectory }?.absolutePath,
            assetsDir = File(skillDir, "assets").takeIf { it.isDirectory }?.absolutePath,
            triggerReason = triggerReason,
        )
    }
}

// =====================================================================================
// SkillCompatibilityChecker — 兼容性检查
// =====================================================================================

object SkillCompatibilityChecker {
    fun evaluate(entry: SkillIndexEntry): SkillCompatibilityResult {
        if (entry.declaration.compatibilityProblems.isNotEmpty()) {
            return SkillCompatibilityResult(
                available = false,
                reason = entry.declaration.compatibilityProblems.joinToString("；"),
            )
        }
        val raw = buildString {
            append(entry.compatibility.orEmpty())
            if (entry.metadata.isNotEmpty()) {
                append(' ')
                append(entry.metadata.values.joinToString(" "))
            }
            append(' ')
            append(entry.description)
        }.lowercase()
        return when {
            raw.contains("apple-") || raw.contains("homekit") || raw.contains("healthkit") ->
                SkillCompatibilityResult(available = false, reason = "不支持 Apple 专属运行时")
            raw.contains("ios") && !raw.contains("android") ->
                SkillCompatibilityResult(available = false, reason = "该 Skill 标注为 iOS 专属")
            else -> SkillCompatibilityResult(available = true)
        }
    }
}
