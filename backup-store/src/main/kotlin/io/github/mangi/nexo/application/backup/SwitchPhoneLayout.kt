package io.github.mangi.nexo.application.backup

import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.ProcessOwnership
import io.github.mangi.nexo.data.repository.NexoBackupException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Tables, preference names and resource paths shared by scan, export, validation and restore. */
open class SwitchPhoneLayout(
    val archive: SwitchPhoneArchive,
    private val mediaDirectory: String,
    private val draftPreferencesName: String,
    private val workspace: (File) -> File,
) {
    internal val LOCAL_MODELS_DIR = "local_models"
    private val LOCAL_MODEL_INDEX_REL = "local_models/index-v1.json"
    val PLUGIN2_PREFS_NAME = "nexo_plugin2_prefs"
    val PLUGIN2_STATE_NAME = "nexo_plugin2_state"
    val PLUGIN2_SECRETS_NAME = "nexo_plugin2_secrets"
    val A2A_INBOUND_PREFS_NAME = "nexo_a2a_inbound"
    val A2A_SECRETS_PREFS_NAME = "nexo_a2a_secrets"
    val CONNECTOR_CONFIGS_PREFS_NAME = "nexo_connector_configs"
    val AGENT_PREFS_NAME = "nexo_agent_preferences"
    val PROACTIVE_GOVERNANCE_PREFS_NAME = "nexo_proactive_governance"
    val EPISODIC_CAPSULE_PREFS_NAME = "nexo_episodic_capsule"
    val MCP_OAUTH_DIR_NAME = "mcp-oauth-v1"
    val OAUTH_CUSTODIAN_KEY_PREFIX = "oauth_custodian_"
    val BEARER_OAUTH_CUSTODIAN_PREF_PREFIX = "bearer_oauth_custodian_"
    internal val EPHEMERAL_LEASE_TABLES: Set<String> = setOf("job_leases", "agent_task_leases")
    val MAIL_PRESET_ID_PATTERN: Regex = Regex("[a-z0-9][a-z0-9._-]{0,47}")

    internal val legacyNotebookTables = listOf("folders", "notebook_metadata", "notes", "versions")
    internal val notebookExportRoot = "workspace/notebook-export"

    private val MODEL_WEIGHT_EXTENSIONS = setOf(
        "gguf", "litertlm", "task", "mnn", "onnx", "bin", "safetensors", "pt", "pth", "tflite", "part", "tmp",
    )

    fun coreTablesInInsertOrder(module: BackupModuleId, includeNotepad: Boolean = true): List<String> = when (module) {
        BackupModuleId.MODELS_AND_CREDENTIALS -> listOf("model_providers", "provider_models")
        BackupModuleId.CONVERSATIONS_AND_BRANCHES -> buildList {
            addAll(
                listOf(
                    "conversations",
                    "conversation_folders",
                    "projects",
                    "roleplay_characters",
                    "roleplay_user_persona",
                    "conversation_state",
                    "conversation_archive_settings",
                    "conversation_messages",
                    "conversation_context_checkpoints",
                    "conversation_branches",
                    "conversation_message_origins",
                    "conversation_branch_setups",
                    "conversation_extensions",
                    "conversation_archive_events",
                    "project_subject_bindings",
                    "branch_setup_receipts",
                ),
            )
            add("agent_text_chunks")
        }
        BackupModuleId.MEMORY_AND_PERSONA -> listOf(
            "memory_entries",
            "memory_entities",
            "memory_edges",
            "memory_embeddings",
            "memory_jobs",
            "memory_search_tokens",
            "memory_prompt_usage",
            "learning_candidates",
            "learning_evidence",
            "learning_rules",
            "learning_rule_versions",
            "learning_rule_changes",
            "learning_feedback",
        ) + SwitchPhoneKnowledge.tables
        BackupModuleId.SKILLS_AND_MCP -> listOf(
            "skill_registry",
            "skill_experiences",
            "skill_recipes",
            "skill_recipe_versions",
            "mcp_servers",
        )
        else -> emptyList()
    }

    fun automationTablesInInsertOrder(module: BackupModuleId): List<String> = when (module) {
        BackupModuleId.TASKS_AND_AUTOMATION -> listOf(
            "agent_task_definitions",
            "agent_task_schedules",
            "automation_triggers",
            "agent_task_runs",
            "agent_task_leases",
            "agent_task_events",
            "agent_task_attention",
            "meeting_rooms",
            "meeting_participants",
            "meeting_messages",
            "meeting_tasks",
            "meeting_events",
            "meeting_participant_contexts",
            "notification_history",
            "proactive_proposals",
            "job_records",
            "job_leases",
            "job_events",
        )
        else -> emptyList()
    }

    /** Logical SharedPreferences files owned by each switch-phone backup module. */
    fun sharedPreferencesNames(module: BackupModuleId): List<String> = when (module) {
        BackupModuleId.CONVERSATIONS_AND_BRANCHES -> listOf(draftPreferencesName)
        BackupModuleId.MEMORY_AND_PERSONA -> listOf(EPISODIC_CAPSULE_PREFS_NAME)
        BackupModuleId.NEXO_PLUGINS -> listOf(PLUGIN2_PREFS_NAME, PLUGIN2_STATE_NAME)
        BackupModuleId.TASKS_AND_AUTOMATION -> listOf(PROACTIVE_GOVERNANCE_PREFS_NAME)
        BackupModuleId.SKILLS_AND_MCP -> listOf(A2A_INBOUND_PREFS_NAME, CONNECTOR_CONFIGS_PREFS_NAME)
        BackupModuleId.APP_SETTINGS -> listOf(AGENT_PREFS_NAME)
        else -> emptyList()
    }

    /** Exported automation tables omit device-local execution leases so old leases never travel to a new phone. */
    fun automationTablesToExport(module: BackupModuleId): List<String> =
        automationTablesInInsertOrder(module).filterNot { it in EPHEMERAL_LEASE_TABLES }

    fun a2aTablesInInsertOrder(module: BackupModuleId): List<String> = when (module) {
        BackupModuleId.SKILLS_AND_MCP -> listOf(
            "a2a_agents",
            "a2a_tasks",
            "a2a_events",
            "a2a_artifacts",
            "a2a_inbound_tasks",
            "a2a_inbound_continuations",
            "a2a_inbound_artifacts",
            "a2a_inbound_approvals",
        )
        else -> emptyList()
    }

    /** Relative paths under `context.filesDir` owned by each module (excluding raw DBs, rootfs & weights). */
    fun resourceRoots(filesDir: File, module: BackupModuleId, includeNotepad: Boolean = true): List<String> = when (module) {
        BackupModuleId.MODELS_AND_CREDENTIALS -> listOf(LOCAL_MODEL_INDEX_REL)
        BackupModuleId.CONVERSATIONS_AND_BRANCHES -> buildList {
            add(mediaDirectory)
            add("conversation_attachment_images")
            add("conversation_attachment_drafts")
            add("roleplay")
            if (includeNotepad) {
                add("independent-notepad")
                add(notebookExportRoot)
            }
        }
        BackupModuleId.MEMORY_AND_PERSONA -> listOf("memory", "learning")
        BackupModuleId.NEXO_PLUGINS -> listOf(
            "plugin2/registry.json",
            "plugin2/installed",
            "plugin2/dev",
            "plugin2/snapshots",
            "plugin2/data",
        )
        BackupModuleId.TASKS_AND_AUTOMATION -> buildList {
            add("automation-inputs")
            add("workflow-state/automation-results")
            val meetingDirs = filesDir.listFiles()
                ?.filter { it.name.startsWith("meeting") && Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }
                ?.map { it.name }
                ?.sorted()
                ?: throw IOException("无法列出会议恢复目录")
            addAll(meetingDirs.ifEmpty { listOf("meeting-artifacts") })
        }.distinct()
        BackupModuleId.SKILLS_AND_MCP -> listOf("skills", "capability-center")
        BackupModuleId.APP_SETTINGS -> listOf("linux-environment", "nexo_app_control", "workflow-state")
        BackupModuleId.WORKSPACE_FILES -> listOf(
            workspaceRelativePath(filesDir),
            "workspace-artifacts.json",
        )
    }

    fun workspaceRelativePath(filesDir: File): String {
        val workspace = workspace(filesDir)
        return runCatching { workspace.relativeTo(filesDir).invariantSeparatorsPath }
            .getOrDefault("terminal-user/workspace")
    }

    fun isExcludedResourceRelativePath(module: BackupModuleId, relativeToFilesDir: String): Boolean {
        val normalized = relativeToFilesDir.replace('\\', '/').trimStart('/')
        if (archive.isForbiddenArchivePath(normalized)) return true
        if (module == BackupModuleId.APP_SETTINGS &&
            (normalized == "workflow-state/automation-results" ||
                normalized.startsWith("workflow-state/automation-results/"))
        ) {
            return true
        }
        if (module == BackupModuleId.MODELS_AND_CREDENTIALS && normalized != LOCAL_MODEL_INDEX_REL) {
            return true
        }
        if (module == BackupModuleId.NEXO_PLUGINS && normalized.startsWith("plugin2/tmp_")) {
            return true
        }
        return false
    }

    internal fun isLocalModelWeightFile(relativeToLocalModelsDir: String): Boolean {
        val lower = relativeToLocalModelsDir.replace('\\', '/').lowercase()
        if (lower == "index-v1.json") return false
        if (lower.startsWith("models/") || lower.startsWith("downloads/") ||
            lower.startsWith("litert-cache/") || lower.startsWith("mnn-cache/")
        ) return true
        val ext = lower.substringAfterLast('.', "")
        return ext in MODEL_WEIGHT_EXTENSIONS
    }

    fun resourceSwapUnits(
        filesDir: File,
        staged: File,
        selectedModules: Set<BackupModuleId>,
        declared: Map<BackupModuleId, List<String>>,
        replaceBookmarks: Boolean,
        includeNotepad: Boolean,
    ): List<String> {
        val units = linkedSetOf<String>()
        if (replaceBookmarks) {
            units += SwitchPhoneBookmarks.RELATIVE_FILE
        }
        selectedModules.forEach { module ->
            val declaredRoots = (
                resourceRoots(filesDir, module, includeNotepad) +
                    declared[module].orEmpty()
                ).distinct()
            declaredRoots.forEach rootLoop@{ root ->
                if (module == BackupModuleId.CONVERSATIONS_AND_BRANCHES &&
                    (root == "independent-notepad" || root == notebookExportRoot) &&
                    root !in declared[module].orEmpty()
                ) return@rootLoop
                if (root == "independent-notepad") return@rootLoop
                if (module == BackupModuleId.APP_SETTINGS && root == "workflow-state") {
                    listOf(
                        File(filesDir, "workflow-state"),
                        File(staged, "${archive.resourceEntryPrefix(module)}workflow-state"),
                    ).forEach { dir ->
                        if (Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) {
                            (dir.listFiles() ?: throw IOException("无法列出工作流恢复目录"))
                                .filter { it.name != "automation-results" }
                                .sortedBy { it.name }
                                .forEach { child -> units += "workflow-state/${child.name}" }
                        }
                    }
                } else if (module == BackupModuleId.WORKSPACE_FILES && root != "workspace-artifacts.json") {
                    units += workspaceRelativePath(filesDir)
                } else {
                    units += root
                }
            }
        }
        return units.toList()
    }

    fun validateLogicalTables(
        module: BackupModuleId,
        includeNotepad: Boolean,
        snapshots: List<LogicalTableSnapshot>,
        prefs: List<LogicalPrefsSnapshot>,
        miniAppDatabases: List<MiniAppLogicalDatabase>,
    ) {
        val tables = mapOf(
            ProcessOwnership.CORE_DB_NAME to (coreTablesInInsertOrder(module, includeNotepad) +
                if (module == BackupModuleId.CONVERSATIONS_AND_BRANCHES && includeNotepad) legacyNotebookTables else emptyList()),
            ProcessOwnership.AUTOMATION_DB_NAME to automationTablesInInsertOrder(module),
            ProcessOwnership.A2A_DB_NAME to a2aTablesInInsertOrder(module),
        )
        LogicalPreferences.validate(prefs)
        val names = sharedPreferencesNames(module)
        if (snapshots.any { it.table !in tables[it.database].orEmpty() } ||
            prefs.any { it.name !in names } ||
            (miniAppDatabases.isNotEmpty() && module != BackupModuleId.NEXO_PLUGINS)
        ) throw NexoBackupException("备份包含不属于所选模块的数据")

        LogicalSqlSnapshot.validate(snapshots, miniAppDatabases)
    }

    fun validateResources(
        filesDir: File,
        manifest: SwitchPhoneBackupManifest,
        module: BackupModuleId,
        declaredRoots: List<String>,
    ) {
        val allowed = resourceRoots(filesDir, module, manifest.includeNotepad)
        fun ownsRoot(root: String): Boolean = root in allowed ||
            (module == BackupModuleId.TASKS_AND_AUTOMATION && root.startsWith("meeting") && '/' !in root) ||
            (module == BackupModuleId.WORKSPACE_FILES &&
                root in setOf("terminal-user/workspace", "terminal/workspace", "workspace"))
        if (declaredRoots.any { !ownsRoot(archive.normalizeArchiveEntry(it)) }) {
            throw NexoBackupException("备份资源目录与模块不匹配")
        }
        val roots = if (module == BackupModuleId.WORKSPACE_FILES) {
            setOf("workspace", "workspace-artifacts.json")
        } else (allowed + declaredRoots).toSet()
        val prefix = archive.resourceEntryPrefix(module)
        for (entry in manifest.entries) {
            if (!entry.path.startsWith(prefix)) continue
            val relative = entry.path.removePrefix(prefix)
            // The only dynamically sized group is the meeting directories. Their roots
            // are single path components, so never scan all meeting IDs for each file.
            val owned = if (module == BackupModuleId.TASKS_AND_AUTOMATION) {
                val root = relative.substringBefore('/')
                root in roots || relative == "workflow-state/automation-results" ||
                    relative.startsWith("workflow-state/automation-results/")
            } else roots.any { relative == it || relative.startsWith("$it/") }
            if (isExcludedResourceRelativePath(module, relative) ||
                !owned
            ) throw NexoBackupException("备份资源与模块不匹配")
        }
    }
}
