package io.github.mangi.nexo.agent.skill

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

// One-time migration key for existing user-authored Skill frontmatter.
private const val LEGACY_DISPLAY_NAME_KEY = "nexa-display-name"
internal const val BUILTIN_SOURCE = BUILTIN_SKILL_SOURCE
internal const val USER_SOURCE = USER_SKILL_SOURCE
internal const val INSTALL_STATE_INSTALLED = "installed"
internal const val INSTALL_STATE_REMOVED_BUILTIN = "removed_builtin"

class SkillIndexService(
    private val context: Context,
    private val skillsRoot: File,
    private val registryStore: SkillRegistryStore,
) {
    private val indexLock = Any()
    private val builtinStore = BuiltinSkillAssetStore(context.applicationContext, skillsRoot)
    private val provenanceStore = SkillProvenanceStore(context.applicationContext)
    private val usageStore = SkillUsageStore(context.applicationContext)
    private val versionStore = SkillVersionStore(context.applicationContext)
    private val dependencyStore = SkillDependencyStore(context.applicationContext)

    @Volatile
    private var builtinsSeeded = false

    @Volatile
    private var cachedManagementEntries: List<SkillIndexEntry>? = null

    /**
     * 所有可读写索引的入口都先在同一把跨进程锁内完成待处理文件事务与 Room 快照恢复。
     * 仅能读取文件、不具备 registry 恢复能力的 Loader 会由锁实现保持 fail-closed。
     */
    fun <T> withMutationLock(
        excludedRecoveryDirectories: Set<File> = emptySet(),
        block: () -> T,
    ): T = SkillMutationLock.withLock(
        skillsRoot = skillsRoot,
        recoveryHandler = ::restoreRecoveredRegistry,
        excludedRecoveryDirectories = excludedRecoveryDirectories,
        block = block,
    )

    fun prepareRuntime(entry: SkillIndexEntry, workspace: File, linuxWorkspace: String): SkillRuntimePreparer.Prepared =
        withMutationLock { SkillRuntimePreparer(skillsRoot).prepare(entry, workspace, linuxWorkspace) }

    fun seedBuiltinSkillsIfNeeded() {
        withMutationLock {
            if (builtinsSeeded) return@withMutationLock
            synchronized(indexLock) {
                seedBuiltinSkillsLocked()
            }
        }
    }

    fun listSkillsForManagement(forceRefresh: Boolean = false): List<SkillIndexEntry> =
        withMutationLock {
            synchronized(indexLock) {
                if (forceRefresh) builtinsSeeded = false
                seedBuiltinSkillsLocked()
                if (forceRefresh) cachedManagementEntries = null
                cachedManagementEntries ?: buildManagementEntries().also {
                    cachedManagementEntries = it
                }
            }
        }

    fun listInstalledSkills(): List<SkillIndexEntry> =
        listSkillsForManagement().filter { it.installed && it.enabled }

    data class EditDocument(val name: String, val body: String, val revision: String)

    fun readForEdit(skillId: String): EditDocument = withMutationLock {
        synchronized(indexLock) {
            val entry = listSkillsForManagement(forceRefresh = true).firstOrNull { it.id == skillId && it.installed }
                ?: throw IllegalArgumentException("未找到已安装的 Skill")
            val file = File(managedSkillDirectory(entry) ?: error("Skill 目录不可用"), "SKILL.md")
            require(!Files.isSymbolicLink(file.toPath())) { "Skill 文件不可用" }
            val raw = file.readText()
            val parsed = SkillParser.parseSkillFile(file) ?: error("无法读取 Skill")
            EditDocument(entry.name, parsed.body, editRevision(raw))
        }
    }

    fun saveEdit(skillId: String, name: String, body: String, revision: String) = withMutationLock {
        synchronized(indexLock) {
            val cleanName = name.trim()
            require(cleanName.isNotEmpty() && cleanName.length <= 100 && cleanName.none { it == '\n' || it == '\r' || it.isISOControl() }) { "显示名无效" }
            require(body.toByteArray(Charsets.UTF_8).size <= 512 * 1024) { "正文过长" }
            val entry = listSkillsForManagement().firstOrNull { it.id == skillId && it.installed }
                ?: throw IllegalArgumentException("未找到已安装的 Skill")
            val file = File(managedSkillDirectory(entry) ?: error("Skill 目录不可用"), "SKILL.md")
            require(!Files.isSymbolicLink(file.toPath())) { "Skill 文件不可用" }
            val raw = file.readText()
            require(editRevision(raw) == revision) { "Skill 已被修改，请重新打开后再编辑" }
            val normalized = raw.removePrefix("\uFEFF").replace("\r\n", "\n")
            val marker = if (normalized.startsWith("---\n")) Regex("(?m)^---\\s*$").find(normalized, 4) else null
            require(marker != null) { "Skill 缺少有效的元数据，无法编辑" }
            val header = normalized.substring(4, marker.range.first)
            val existingHeader = header.lineSequence().filterNot { it.startsWith("nexo-display-name:") || it.startsWith("$LEGACY_DISPLAY_NAME_KEY:") }.joinToString("\n").trimEnd()
            val escapedName = cleanName.replace("'", "''")
            val updated = "---\n$existingHeader\nnexo-display-name: '$escapedName'\n---\n\n${body.trim()}\n"
            val atomic = android.util.AtomicFile(file)
            val output = atomic.startWrite()
            try { output.write(updated.toByteArray(Charsets.UTF_8)); atomic.finishWrite(output) }
            catch (failure: Throwable) { atomic.failWrite(output); throw failure }
            invalidateIndexLocked()
        }
    }

    private fun editRevision(raw: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8)).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    fun findInstalledSkill(identifier: String): SkillIndexEntry? {
        val normalized = SkillParser.normalizeSkillLookup(identifier)
        if (normalized.isBlank()) return null
        val entries = listSkillsForManagement().filter { it.installed && it.enabled }
        return entries.firstOrNull { SkillParser.normalizeSkillLookup(it.id) == normalized }
            ?: entries.firstOrNull { SkillParser.normalizeSkillLookup(it.name) == normalized }
            ?: entries.firstOrNull { SkillParser.normalizeSkillLookup(it.skillFilePath) == normalized }
            ?: entries.firstOrNull { SkillParser.normalizeSkillLookup(it.rootPath) == normalized }
    }

    fun setSkillEnabled(skillId: String, enabled: Boolean): SkillIndexEntry {
        return withMutationLock {
            synchronized(indexLock) {
                val entry = listSkillsForManagement().firstOrNull { it.id == skillId && it.installed }
                    ?: throw IllegalArgumentException("未找到已安装 skill：$skillId")
                registryStore.set(
                    entry.id,
                    SkillRegistryEntry(enabled = enabled, source = entry.source, installState = INSTALL_STATE_INSTALLED),
                )
                invalidateIndexLocked()
                entry.copy(enabled = enabled)
            }
        }
    }

    fun enabledAtRevision(id: String, revision: String): Boolean = withMutationLock {
        val entry = findInstalledSkill(id) ?: return@withMutationLock false
        entry.id == id && entry.enabled && entry.source == USER_SOURCE && installedSkillRevision(entry) == revision
    }

    /** Compare and mutate under the same lock as edits, installs, and owner toggles. */
    fun setEnabledForRevision(id: String, revision: String, currentlyEnabled: Boolean, enable: Boolean): Boolean =
        withMutationLock {
            val entry = listSkillsForManagement(forceRefresh = true).firstOrNull { it.id == id && it.installed }
                ?: return@withMutationLock false
            if (entry.enabled != currentlyEnabled || entry.source != USER_SOURCE || revision.isBlank()) return@withMutationLock false
            if (installedSkillRevision(entry) != revision) return@withMutationLock false
            setSkillEnabled(id, enable)
            true
        }

    fun installedSkillRevision(entry: SkillIndexEntry): String? {
        val directory = managedSkillDirectory(entry) ?: return null
        val file = File(directory, "SKILL.md")
        if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() > 512 * 1024) return null
        return skillRevision(file.readBytes())
    }

    fun deleteSkill(skillId: String): Boolean {
        return withMutationLock {
            synchronized(indexLock) {
                val entry = listSkillsForManagement().firstOrNull { it.id == skillId && it.installed }
                    ?: return@synchronized false
                // 共享依赖仍被其他已安装 Skill 使用时拒绝删除，避免卸载一个 Skill 破坏另一个。
                if (dependencyStore.readAllStrict().values.any { entry.id in it }) return@synchronized false
                val targetDir = managedSkillDirectory(entry) ?: return@synchronized false
                val registrySnapshot = captureRegistryRecoverySnapshots(listOf(entry.id)).single()
                val dependencySnapshot = captureInstalledSkillDependencyOwners(listOf(entry.id)).single()
                val operation = runCatching {
                    createSkillRecoveryOperationDirectory(skillsRoot)
                }.getOrElse { return@synchronized false }
                val workRoot = skillInstallerWorkRoot(skillsRoot)
                val backupRoot = File(operation, "backup")
                if (!backupRoot.mkdir()) {
                    deleteSkillPathWithoutFollowingLinks(workRoot, operation)
                    return@synchronized false
                }
                val backupDir = File(backupRoot, entry.id)
                var registryMutationStarted = false
                try {
                    val journal = PendingSkillRecoveryJournal.begin(
                        skillsRoot = skillsRoot,
                        operationDirectory = operation,
                        records = listOf(
                            SkillRecoveryRecord(
                                id = entry.id,
                                originalTargetExisted = true,
                                registrySnapshot = registrySnapshot,
                                dependencySnapshot = dependencySnapshot,
                            )
                        ),
                    )
                    moveSkillDirectoryAtomically(targetDir, backupDir)
                    journal.markBackupCompleted(entry.id)
                    registryMutationStarted = true
                    if (entry.source == BUILTIN_SOURCE) {
                        registryStore.set(
                            entry.id,
                            SkillRegistryEntry(
                                enabled = false,
                                source = BUILTIN_SOURCE,
                                installState = INSTALL_STATE_REMOVED_BUILTIN,
                            ),
                        )
                    } else {
                        registryStore.remove(entry.id)
                    }
                    invalidateIndexLocked()
                    dependencyStore.removeOwner(entry.id)
                    // Both the registry and dependency graph must commit before discarding the backup.
                    journal.clear()
                    if (entry.source != BUILTIN_SOURCE) {
                        runCatching { provenanceStore.remove(entry.id) }
                        runCatching { usageStore.remove(entry.id) }
                        runCatching { versionStore.removeAll(entry.id) }
                    }
                    true
                } catch (error: Exception) {
                    val journalExists = Files.exists(
                        File(operation, JOURNAL_FILE_NAME).toPath(),
                        LinkOption.NOFOLLOW_LINKS,
                    )
                    val rollbackComplete = !journalExists || runCatching {
                        val recovered = recoverPendingSkillOperations(skillsRoot)
                        restoreRecoveredRegistry(recovered)
                        completeRecoveredSkillOperations(skillsRoot, recovered)
                    }.isSuccess
                    if (!rollbackComplete) {
                        throw SkillRecoveryRequiredException(
                            "Skill 删除失败，且文件或 registry 尚未完整恢复",
                            error,
                        )
                    }
                    invalidateIndexLocked()
                    if (registryMutationStarted) throw error
                    false
                } finally {
                    if (!Files.exists(
                            File(operation, JOURNAL_FILE_NAME).toPath(),
                            LinkOption.NOFOLLOW_LINKS,
                        )
                    ) {
                        // 成功删除时备份内可能含历史 symlink，必须只 unlink，不能递归跟随。
                        deleteSkillPathWithoutFollowingLinks(workRoot, operation)
                    }
                }
            }
        }
    }

    fun installBuiltinSkill(skillId: String): SkillIndexEntry {
        return withMutationLock {
            synchronized(indexLock) {
                builtinStore.installBuiltin(skillId, registryStore)
                invalidateIndexLocked()
                findInstalledSkill(skillId)
                    ?: throw IllegalStateException("安装内置 skill 后索引失败：$skillId")
            }
        }
    }

    /** 文件提交成功后，以单次 Room 事务登记用户 Skill，并同步清除索引缓存。 */
    fun registerInstalledUserSkills(skillIds: List<String>) {
        withMutationLock {
            synchronized(indexLock) {
                require(skillIds.none { builtinStore.findBuiltin(it) != null }) {
                    "不能把内置 Skill 登记为用户 Skill"
                }
                val registry = registryStore.readStrict()
                skillIds.distinct().forEach { skillId ->
                    val existing = registry[skillId]
                        ?.takeIf {
                            it.source == USER_SOURCE &&
                                it.installState == INSTALL_STATE_INSTALLED
                        }
                    registry[skillId] = SkillRegistryEntry(
                        // 更新和回滚替换已安装 Skill 时，不能把用户主动停用的状态改回启用。
                        enabled = existing?.enabled ?: true,
                        source = USER_SOURCE,
                        installState = INSTALL_STATE_INSTALLED,
                    )
                }
                registryStore.write(registry)
                invalidateIndexLocked()
            }
        }
    }

    /** Registers one resolved dependency and confirms it to the parent journal before clearing the child journal. */
    internal fun registerDependencyWithParent(
        skillId: String,
        transaction: SkillDependencyTransactionJournal,
    ) {
        withMutationLock {
            synchronized(indexLock) {
                require(builtinStore.findBuiltin(skillId) == null) {
                    "不能把内置 Skill 登记为依赖"
                }
                val registry = registryStore.readStrict()
                val existing = registry[skillId]
                    ?.takeIf { it.source == USER_SOURCE && it.installState == INSTALL_STATE_INSTALLED }
                registry[skillId] = SkillRegistryEntry(
                    enabled = existing?.enabled ?: true,
                    source = USER_SOURCE,
                    installState = INSTALL_STATE_INSTALLED,
                )
                registryStore.write(registry)
                transaction.markDependencyCommitted(skillId)
                invalidateIndexLocked()
            }
        }
    }

    /** 在正式目录发生任何移动前，持久化事务涉及 id 的完整旧 registry 状态。 */
    fun captureRegistryRecoverySnapshots(
        skillIds: List<String>,
    ): List<SkillRegistryRecoverySnapshot> = synchronized(indexLock) {
        val registry = registryStore.readStrict()
        skillIds.distinct().map { skillId ->
            val entry = registry[skillId]
            if (entry == null) {
                SkillRegistryRecoverySnapshot(skillId = skillId, entryExisted = false)
            } else {
                SkillRegistryRecoverySnapshot(
                    skillId = skillId,
                    entryExisted = true,
                    enabled = entry.enabled,
                    source = entry.source,
                    installState = entry.installState,
                )
            }
        }
    }

    internal fun provenanceSnapshots(): Map<String, SkillProvenance> = provenanceStore.readAllStrict()

    /** 文件恢复完成后，以单次 Room 事务还原全部旧快照；失败时调用方保留 journal。 */
    fun restoreRecoveredRegistry(recovered: List<RecoveredSkillOperation>) {
        if (recovered.isEmpty()) return
        synchronized(indexLock) {
            val registry = registryStore.readStrict()
            val newlyCreatedIds = mutableSetOf<String>()
            recovered.flatMap { it.records }.forEach { record ->
                val snapshot = record.registrySnapshot
                if (snapshot.entryExisted) {
                    registry[snapshot.skillId] = SkillRegistryEntry(
                        enabled = snapshot.enabled,
                        source = snapshot.source,
                        installState = snapshot.installState,
                    )
                } else {
                    registry.remove(snapshot.skillId)
                    newlyCreatedIds += snapshot.skillId
                }
            }
            registryStore.write(registry)
            try {
                applyRecoveredDependencyOwners(recovered, dependencyStore::restoreOwners)
                val provenance = recovered.flatMap { it.records }.filter { it.provenanceCaptured }
                provenanceStore.restore(provenance.associate { it.id to it.previousProvenance })
                newlyCreatedIds.forEach { skillId ->
                    if (provenance.none { it.id == skillId }) provenanceStore.remove(skillId)
                    usageStore.remove(skillId)
                    versionStore.removeAll(skillId)
                }
            } catch (failure: Throwable) {
                // Registry was already restored; keep the journal so both recovery steps retry together.
                throw SkillRecoveryRequiredException("Skill 依赖边或来源元数据自动恢复失败", failure)
            }
            invalidateIndexLocked()
        }
    }

    internal fun isBuiltinSkillId(skillId: String): Boolean =
        synchronized(indexLock) { builtinStore.findBuiltin(skillId) != null }

    /** 安装成功后登记依赖所有权；依赖目录本身由各自的安装事务持有。 */
    fun recordInstalledSkillDependencies(ownerId: String, dependencyIds: Collection<String>) {
        dependencyStore.recordOwner(ownerId, dependencyIds)
    }

    fun snapshotInstalledSkillDependencies(): Map<String, Set<String>> =
        dependencyStore.readAll()

    internal fun restoreInstalledSkillDependenciesSnapshot(snapshot: Map<String, Set<String>>) {
        dependencyStore.write(snapshot)
    }

    fun recordInstalledSkillDependencies(ownerDependencies: Map<String, Set<String>>) {
        dependencyStore.recordOwners(ownerDependencies)
    }

    /** Snapshot failures must abort admission before a rollback journal is published. */
    fun captureInstalledSkillDependencyOwners(
        ownerIds: Collection<String>,
    ): List<SkillDependencyRecoverySnapshot> = dependencyStore.captureOwners(ownerIds)

    internal fun restoreInstalledSkillDependencyOwners(
        snapshots: List<SkillDependencyRecoverySnapshot>,
    ) {
        dependencyStore.restoreOwners(snapshots)
    }

    internal fun removeParentRollbackSkillOwners(installedIds: Collection<String>) {
        dependencyStore.removeParentRollback(installedIds)
    }

    /** 当前仍依赖该 Skill 的其他 Skill；用于卸载保护和设置页说明。 */
    fun dependentsOf(skillId: String): Set<String> = dependencyStore.dependentsOf(skillId)

    private fun seedBuiltinSkillsLocked() {
        if (builtinsSeeded) return
        if (!skillsRoot.exists() && !skillsRoot.mkdirs()) {
            error("无法创建 Skills 目录：${skillsRoot.absolutePath}")
        }
        builtinStore.seedMissingBuiltins(registryStore)
        builtinsSeeded = true
        invalidateIndexLocked()
    }

    private fun buildManagementEntries(): List<SkillIndexEntry> {
        val registry = registryStore.readStrict()
        val builtinAssets = builtinStore.listBuiltins().associateBy { it.id }
        val installed = scanInstalledEntries(registry, builtinAssets)
        val installedIds = installed.mapTo(mutableSetOf()) { it.id }
        val removedBuiltins = builtinAssets.values
            .asSequence()
            .filter { it.id !in installedIds && registry[it.id]?.installState == INSTALL_STATE_REMOVED_BUILTIN }
            .map { buildBuiltinPlaceholder(it, registry[it.id]) }
            .toList()
        val provenance = provenanceStore.readAll()
        return (installed + removedBuiltins)
            .map { entry ->
                if (entry.installed) entry.copy(provenance = provenance[entry.id]) else entry
            }
            .sortedWith(
            compareByDescending<SkillIndexEntry> { it.installed }
                .thenBy { sourceRank(it.source) }
                .thenBy { it.name.lowercase() },
            )
    }

    private fun invalidateIndexLocked() {
        cachedManagementEntries = null
    }

    private fun scanInstalledEntries(
        registry: Map<String, SkillRegistryEntry>,
        builtinAssets: Map<String, BuiltinSkillAsset>,
    ): List<SkillIndexEntry> {
        if (!skillsRoot.exists()) return emptyList()
        val canonicalRoot = skillsRoot.canonicalFile.toPath()
        return skillsRoot.walkTopDown()
            .onEnter { dir ->
                dir.name != ".git" &&
                    !Files.isSymbolicLink(dir.toPath()) &&
                    runCatching { dir.canonicalFile.toPath().startsWith(canonicalRoot) }.getOrDefault(false)
            }
            .filter {
                it.isFile && it.name == "SKILL.md" && !Files.isSymbolicLink(it.toPath())
            }
            .mapNotNull { skillFile ->
                buildInstalledEntry(skillFile.parentFile ?: return@mapNotNull null, registry, builtinAssets)
            }
            .distinctBy { it.rootPath }
            .toList()
    }

    private fun buildInstalledEntry(
        skillDir: File,
        registry: Map<String, SkillRegistryEntry>,
        builtinAssets: Map<String, BuiltinSkillAsset>,
    ): SkillIndexEntry? {
        val canonicalRoot = skillsRoot.canonicalFile.toPath()
        val canonicalDir = skillDir.canonicalFile
        val canonicalPath = canonicalDir.toPath()
        if (!canonicalPath.startsWith(canonicalRoot) || canonicalPath == canonicalRoot) return null
        val skillFile = File(canonicalDir, "SKILL.md")
        if (Files.isSymbolicLink(skillFile.toPath())) return null
        val parsed = SkillParser.parseSkillFile(skillFile) ?: return null
        val frontmatter = migrateLegacySkillDisplayName(skillFile, parsed.frontmatter)
        val id = SkillParser.sanitizeSkillId(canonicalDir.name, frontmatter["name"])
        val metadata = frontmatter["metadata"]?.let { SkillParser.parseIndentedBlock(it) } ?: emptyMap()
        val registryState = registry[id]
        val builtinAsset = builtinAssets[id]
        val resolvedDisplayName = resolveHumanSkillDisplayName(
            id = id,
            frontmatter = frontmatter,
            body = parsed.body,
            builtinName = builtinAsset?.name,
        )
        return SkillIndexEntry(
            id = id,
            name = resolvedDisplayName,
            description = frontmatter["description"]?.trim().orEmpty(),
            dependencies = SkillDependencyParser.parse(frontmatter, metadata),
            skillDependencies = SkillDependencyParser.parseDeclarations(frontmatter, metadata),
            compatibility = frontmatter["compatibility"]?.trim(),
            metadata = metadata,
            declaration = SkillDeclarationParser.parse(frontmatter, metadata),
            rootPath = canonicalDir.absolutePath,
            skillFilePath = skillFile.absolutePath,
            hasScripts = File(canonicalDir, "scripts").isDirectory,
            hasReferences = File(canonicalDir, "references").isDirectory,
            hasAssets = File(canonicalDir, "assets").isDirectory,
            hasEvals = File(canonicalDir, "evals").isDirectory,
            enabled = registryState?.enabled ?: true,
            source = registryState?.source?.ifBlank { null }
                ?: if (builtinAsset != null) BUILTIN_SOURCE else USER_SOURCE,
            installed = true,
        )
    }

    private fun buildBuiltinPlaceholder(
        builtin: BuiltinSkillAsset,
        registryState: SkillRegistryEntry?,
    ): SkillIndexEntry {
        val targetDir = File(skillsRoot, builtin.id)
        val skillFile = File(targetDir, "SKILL.md")
        val resolvedName = resolveHumanSkillDisplayName(
            id = builtin.id,
            frontmatter = emptyMap(),
            body = "",
            builtinName = builtin.name,
            fallbackDescription = builtin.description,
        )
        return SkillIndexEntry(
            id = builtin.id,
            name = resolvedName,
            description = builtin.description,
            rootPath = targetDir.absolutePath,
            skillFilePath = skillFile.absolutePath,
            hasScripts = builtin.hasScripts,
            hasReferences = builtin.hasReferences,
            hasAssets = builtin.hasAssets,
            hasEvals = builtin.hasEvals,
            enabled = registryState?.enabled ?: false,
            source = BUILTIN_SOURCE,
            installed = false,
        )
    }

    private fun sourceRank(source: String): Int = when (source) {
        BUILTIN_SOURCE -> 0
        else -> 2
    }

    private fun migrateLegacySkillDisplayName(
        skillFile: File,
        frontmatter: Map<String, String>,
    ): Map<String, String> {
        val legacy = frontmatter[LEGACY_DISPLAY_NAME_KEY]?.trim()?.takeIf(String::isNotEmpty) ?: return frontmatter
        val current = frontmatter["nexo-display-name"]?.trim()?.takeIf(String::isNotEmpty)
        if (current != null) {
            if (current != legacy) {
                io.github.mangi.nexo.core.AndroidAgentLogger.warn("Skill display-name migration conflict; preserved original file")
            }
            return frontmatter - LEGACY_DISPLAY_NAME_KEY
        }
        return try {
            val normalized = skillFile.readText().removePrefix("\uFEFF").replace("\r\n", "\n")
            val marker = if (normalized.startsWith("---\n")) Regex("""(?m)^---\s*$""").find(normalized, 4) else null
            require(marker != null) { "Skill frontmatter is unavailable" }
            val header = normalized.substring(4, marker.range.first)
            val migratedHeader = Regex("""(?m)^([\t ]*)nexa-display-name(?=[\t ]*:)""").replace(header) { match ->
                match.groupValues[1] + "nexo-display-name"
            }
            require(migratedHeader != header) { "Legacy Skill display-name field is malformed" }
            val atomic = android.util.AtomicFile(skillFile)
            val output = atomic.startWrite()
            try {
                output.write(("---\n" + migratedHeader + normalized.substring(marker.range.first)).toByteArray(Charsets.UTF_8))
                atomic.finishWrite(output)
            } catch (failure: Throwable) {
                atomic.failWrite(output)
                throw failure
            }
            (frontmatter - LEGACY_DISPLAY_NAME_KEY) + ("nexo-display-name" to legacy)
        } catch (failure: Exception) {
            io.github.mangi.nexo.core.AndroidAgentLogger.warn("Legacy Skill display-name was not migrated: ${failure.javaClass.simpleName}")
            frontmatter - LEGACY_DISPLAY_NAME_KEY
        }
    }

    private fun resolveHumanSkillDisplayName(
        id: String,
        frontmatter: Map<String, String>,
        body: String,
        builtinName: String?,
        fallbackDescription: String? = null,
    ): String {
        val explicitDisplay = frontmatter["nexo-display-name"]?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitDisplay != null) {
            return explicitDisplay
        }
        val titleField = frontmatter["title"]?.trim()?.takeIf { it.isNotEmpty() }
        if (titleField != null && !isRawSlugOrAutoHash(titleField, id)) {
            return titleField
        }

        BUILTIN_CHINESE_TITLES[id]?.let { return it }

        // 从 Markdown 正文首行一级标题 `# 标题` 提取 AI 生成的可读名称（如 SkillEvolution 写入的 `# 标题`）
        val markdownHeading = body.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("# ") && it.length in 4..64 }
            ?.removePrefix("# ")
            ?.trim()
        if (!markdownHeading.isNullOrBlank() && !isRawSlugOrAutoHash(markdownHeading, id)) {
            return markdownHeading
        }

        val rawFrontmatterName = frontmatter["name"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: builtinName?.trim()?.takeIf { it.isNotEmpty() }
        if (rawFrontmatterName != null && !isRawSlugOrAutoHash(rawFrontmatterName, id)) {
            return rawFrontmatterName
        }

        // 若仅有描述而无可读标题，从描述首句提炼简明语义标题或美化英文词组
        val desc = (frontmatter["description"] ?: fallbackDescription).orEmpty().trim()
        synthesizeTitleFromDescription(id, desc)?.let { return it }

        return humanizeSlugIdentifier(rawFrontmatterName ?: id)
    }

    private fun isRawSlugOrAutoHash(candidate: String, id: String): Boolean {
        val c = candidate.trim()
        if (c.startsWith("auto-", ignoreCase = true) && c.length >= 12) return true
        if (c.equals(id, ignoreCase = true) && ('-' in c || '_' in c)) return true
        // 纯小写加连字符的代号串（如 "my-skill-slug"）
        if (c.matches(Regex("[a-z0-9]+(?:[-_][a-z0-9]+)+"))) return true
        return false
    }

    private fun synthesizeTitleFromDescription(id: String, description: String): String? {
        if (description.isBlank()) return null
        val firstClause = description.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() }
            ?.split(Regex("[。；！!.\n]"))
            ?.firstOrNull()
            ?.trim()
            .orEmpty()
        val hasChinese = firstClause.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        if (hasChinese) {
            val cleaned = firstClause
                .removePrefix("用于")
                .removePrefix("支持")
                .removePrefix("在用户")
                .removePrefix("当用户")
                .trim()
            if (cleaned.length in 3..18) return cleaned
            val shortClause = cleaned.split(Regex("[，,、：:]")).firstOrNull()?.trim().orEmpty()
            if (shortClause.length in 3..18) return shortClause
        }
        return null
    }

    private fun humanizeSlugIdentifier(slug: String): String {
        val clean = slug.removePrefix("auto-").trim('-', '_')
        if (clean.isBlank()) return "智能技能"
        // 若是纯十六进制哈希（如 24 位 sha256 截断），返回自然中文名
        if (clean.matches(Regex("[0-9a-f]{12,64}"))) {
            return "自学习流程技能"
        }
        val words = clean.split('-', '_').filter { it.isNotBlank() }
        if (words.isEmpty()) return slug
        return words.joinToString(" ") { word ->
            when (word.lowercase()) {
                "api" -> "API"
                "mcp" -> "MCP"
                "ui" -> "UI"
                "ai" -> "AI"
                "pdf" -> "PDF"
                "sql" -> "SQL"
                "ssh" -> "SSH"
                "cli" -> "CLI"
                "ocr" -> "OCR"
                "tts" -> "TTS"
                "asr" -> "ASR"
                "github" -> "GitHub"
                "gitlab" -> "GitLab"
                else -> word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
            }
        }
    }

    companion object {
        private val BUILTIN_CHINESE_TITLES = mapOf(
            "self-improving-agent" to "经验自学习与纠错",
            "skill-creator" to "Skill 智能创作向导",
            "skill-installer" to "Skill 发现与安装器",
            "software-butler" to "Nexo 软件控制管家",
        )
    }

    private fun managedSkillDirectory(entry: SkillIndexEntry): File? {
        val canonicalRoot = skillsRoot.canonicalFile.toPath()
        val requested = File(entry.rootPath)
        if (Files.isSymbolicLink(requested.toPath())) return null
        val canonical = runCatching { requested.canonicalFile }.getOrNull() ?: return null
        val candidatePath = canonical.toPath()
        return canonical.takeIf {
            candidatePath.startsWith(canonicalRoot) && candidatePath != canonicalRoot && it.isDirectory
        }
    }
}
