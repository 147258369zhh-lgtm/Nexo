package io.github.mangi.nexo.agent.prompt

abstract class PromptTemplateStore {
    protected abstract fun preferences(): android.content.SharedPreferences?
    protected abstract fun legacyBehavior(): String

    companion object {
        private const val KEY = "agent_prompt_injection_v2"
        const val CORRUPT_BACKUP_KEY = "agent_prompt_injection_v2.corrupt_backup"
        const val MAX_TEMPLATES = 200
        const val MAX_BINDINGS = 1_000
        const val MAX_BLOCKS_PER_TEMPLATE = 100
        const val MAX_BLOCK_CHARS = 200_000
        const val MAX_BLOCK_TITLE_CHARS = 200
        const val MAX_TEMPLATE_NAME_CHARS = 200
        const val MAX_DESCRIPTION_CHARS = 4_000
    }

    private val lock = Any()

    fun load(): PromptInjectionConfig = synchronized(lock) { loadUnlocked() }

    fun templates(): List<PromptTemplate> = load().templates
    fun bindings(): List<PromptScopeBinding> = load().bindings

    fun template(id: String): PromptTemplate? = load().templates.firstOrNull { it.id == id }

    fun binding(target: PromptTarget): PromptScopeBinding? =
        load().bindings.firstOrNull { it.target.key == target.key }

    data class SubmissionBinding(val current: PromptScopeBinding, val previous: PromptScopeBinding?)

    fun bindForSubmission(template: PromptTemplate, conversationId: String): SubmissionBinding? = synchronized(lock) {
        val config = loadUnlocked()
        if (!template.enabled || config.templates.none { it == template }) return@synchronized null
        val target = PromptTarget.conversation(conversationId)
        val previous = config.bindings.firstOrNull { it.target.key == target.key }
        val next = PromptScopeBinding(template.id, target)
        val binding = SubmissionBinding(next, previous)
        if (next == previous) return@synchronized binding
        val bindings = config.bindings.filterNot { it.target.key == target.key } + next
        if (bindings.size > MAX_BINDINGS || !persist(config.copy(bindings = bindings))) null else binding
    }

    fun rollbackSubmission(binding: SubmissionBinding): Boolean = synchronized(lock) {
        val config = loadUnlocked()
        if (binding.previous == binding.current || binding.current !in config.bindings) return@synchronized true
        val previous = binding.previous?.takeIf { old -> config.templates.any { it.id == old.templateId } }
        persist(config.copy(bindings = config.bindings - binding.current + listOfNotNull(previous)))
    }

    /** Snapshot the current default binding once, when an ordinary conversation starts. */
    fun bindNewConversationDefault(conversationId: String): Boolean = synchronized(lock) {
        val current = loadUnlocked()
        val target = PromptTarget.conversation(conversationId)
        if (current.bindings.any { it.target.key == target.key }) return@synchronized true
        val default = current.bindings.firstOrNull { it.target == PromptTarget.NEW_CONVERSATION }
            ?: return@synchronized true
        if (current.bindings.size >= MAX_BINDINGS) return@synchronized false
        persist(current.copy(bindings = current.bindings + default.copy(target = target)))
    }

    fun bindingsFor(templateId: String): List<PromptScopeBinding> =
        load().bindings.filter { it.templateId == templateId }

    fun saveTemplate(template: PromptTemplate): Boolean = synchronized(lock) {
        val normalized = normalize(template)
        if (!PromptConflictAnalyzer.analyzeTemplate(normalized).canSave) return@synchronized false
        val current = loadUnlocked()
        val currentTemplates = current.templates.distinctBy(PromptTemplate::id)
        val existing = currentTemplates.indexOfFirst { it.id == normalized.id }
        val templates = currentTemplates.toMutableList().apply {
            if (existing >= 0) set(existing, normalized) else add(normalized)
        }
        if (templates.size > MAX_TEMPLATES) return@synchronized false
        persist(current.copy(templates = templates))
    }

    fun deleteTemplate(id: String): Boolean = synchronized(lock) {
        val current = loadUnlocked()
        persist(
            current.copy(
                templates = current.templates.filterNot { it.id == id },
                bindings = current.bindings.filterNot { it.templateId == id },
            ),
        )
    }

    /** Replacing the binding for the same exact target enforces one active template per scope. */
    fun bind(templateId: String, target: PromptTarget, inheritance: PromptInheritance = PromptInheritance.APPEND): Boolean = synchronized(lock) {
        val current = loadUnlocked()
        if (current.templates.none { it.id == templateId }) return@synchronized false
        val bindings = (current.bindings.filterNot { it.target.key == target.key } +
            PromptScopeBinding(templateId = templateId, target = target, inheritance = inheritance))
        if (bindings.size > MAX_BINDINGS) return@synchronized false
        persist(current.copy(bindings = bindings))
    }

    fun unbind(target: PromptTarget): Boolean = synchronized(lock) {
        val current = loadUnlocked()
        persist(current.copy(bindings = current.bindings.filterNot { it.target.key == target.key }))
    }

    fun replace(config: PromptInjectionConfig): Boolean = synchronized(lock) {
        val templates = config.templates.distinctBy(PromptTemplate::id).take(MAX_TEMPLATES).map(::normalize)
        val ids = templates.mapTo(hashSetOf(), PromptTemplate::id)
        val normalized = PromptInjectionConfig(
            templates = templates,
            bindings = config.bindings.filter { it.templateId in ids }
                .distinctBy { it.target.key }.take(MAX_BINDINGS),
        )
        if (!PromptConflictAnalyzer.analyzeConfig(normalized).canSave) return@synchronized false
        persist(
            normalized,
        )
    }

    fun exportConfig(): String = load().portable().toJson().toString(2)

    fun importConfig(raw: String): Boolean {
        val config = PromptInjectionConfig.fromJson(raw) ?: return false
        return replace(config.portable())
    }

    fun resolve(
        model: PromptModel,
        scope: PromptRunScope,
        macros: PromptMacroContext = PromptMacroContext(),
        latestUserText: String = "",
        turnCount: Int = 1,
    ): ResolvedPromptInjection =
        PromptInjectionResolver.resolve(load(), model, scope, macros, latestUserText, turnCount)

    private fun loadUnlocked(): PromptInjectionConfig {
        val prefs = preferences() ?: return PromptInjectionConfig()
        val raw = prefs.getString(KEY, null)
        if (raw != null) {
            val parsed = PromptInjectionConfig.fromJson(raw)
            if (parsed != null) return parsed
            val migrated = PromptInjectionConfig.migrateLegacyStoredJson(raw)
            if (migrated != null) {
                // Commit the fully decoded Nexo form atomically. If the write fails, keep using
                // the decoded values in memory and leave the original bytes available for retry.
                prefs.edit().putString(KEY, migrated.toJson().toString()).commit()
                return migrated
            }
            backupUnreadable(prefs, raw)
            return PromptInjectionConfig()
        }

        val legacy = legacyBehavior().trim()
        if (legacy.isBlank()) return PromptInjectionConfig()
        val migrated = PromptTemplate(
            name = "原有行为提示",
            description = "从旧版表达与工作习惯迁移",
            blocks = listOf(
                PromptBlock(
                    title = "表达与工作习惯",
                    content = legacy,
                    order = 10,
                ),
            ),
            source = "legacy-behavior",
        )
        val config = PromptInjectionConfig(
            templates = listOf(migrated),
            bindings = listOf(PromptScopeBinding(migrated.id, PromptTarget.GLOBAL)),
        )
        persist(config)
        return config
    }

    private fun persist(config: PromptInjectionConfig): Boolean {
        val prefs = preferences() ?: return false
        prefs.getString(KEY, null)?.let { raw -> backupUnreadable(prefs, raw) }
        return prefs.edit().putString(KEY, config.toJson().toString()).commit()
    }

    private fun backupUnreadable(prefs: android.content.SharedPreferences, raw: String) {
        if (PromptInjectionConfig.fromJson(raw) != null) return
        prefs.edit().putString(CORRUPT_BACKUP_KEY, raw).commit()
    }

    private fun normalize(template: PromptTemplate): PromptTemplate = template.copy(
        name = template.name.trim().take(MAX_TEMPLATE_NAME_CHARS),
        description = template.description.trim().take(MAX_DESCRIPTION_CHARS),
        blocks = template.blocks.take(MAX_BLOCKS_PER_TEMPLATE).map { block ->
            block.copy(
                title = block.title.trim().take(MAX_BLOCK_TITLE_CHARS),
                content = block.content.trim().take(MAX_BLOCK_CHARS),
                depth = block.depth.coerceIn(0, PromptBlock.MAX_DEPTH),
                dialogueTurns = block.dialogueTurns
                    .map(PromptDialogueTurn::normalized)
                    .filter { it.content.isNotBlank() }
                    .take(PromptDialogueTurn.MAX_TURNS_PER_BLOCK),
                trigger = block.trigger.normalized(),
            )
        },
        module = template.module.normalized(),
        composition = template.composition?.normalized(template.blocks.take(MAX_BLOCKS_PER_TEMPLATE)),
        updatedAt = System.currentTimeMillis(),
    )
}
