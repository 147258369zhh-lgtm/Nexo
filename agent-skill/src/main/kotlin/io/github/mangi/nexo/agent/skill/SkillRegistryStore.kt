package io.github.mangi.nexo.agent.skill

/** 注册表中的技能状态记录。 */
data class SkillRegistryEntry(
    val enabled: Boolean = true,
    val source: String = USER_SKILL_SOURCE,
    val installState: String = "installed",
)

/** An unavailable registry must throw. An empty snapshot means no previous installations. */
interface SkillRegistryStore {
    fun readStrict(): LinkedHashMap<String, SkillRegistryEntry>
    fun write(entries: Map<String, SkillRegistryEntry>)
    fun set(skillId: String, entry: SkillRegistryEntry)
    fun remove(skillId: String)
}
