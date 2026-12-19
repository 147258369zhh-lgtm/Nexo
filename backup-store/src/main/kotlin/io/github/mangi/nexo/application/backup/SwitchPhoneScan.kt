package io.github.mangi.nexo.application.backup

import io.github.zhh_lgtm.nexo.kernel.api.ProcessOwnership
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.github.mangi.nexo.storage.DatabaseTableStats
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleScanItem
import io.github.zhh_lgtm.nexo.kernel.api.BackupScanReport
import io.github.zhh_lgtm.nexo.kernel.api.ExcludedArtifactSummary
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Snapshot all application-specific counters once, then estimate every module locally. */
class SwitchPhoneScan(
    private val layout: SwitchPhoneLayout,
    private val mediaCount: Int,
    private val connectors: Int,
    private val mailAccounts: Int,
    private val cloudDrives: Int,
    private val mcpOAuth: Int,
) {
    private val MAX_WALK_FILES_PER_ROOT = 50_000
    private val AVG_ROW_ESTIMATE_BYTES = 512L

    suspend fun scan(
        filesDir: File,
        dbStats: Map<String, DatabaseTableStats>,
        includeNotepad: Boolean,
        nowMillis: () -> Long,
        detectLiveSecrets: suspend (BackupModuleId) -> Boolean,
    ): BackupScanReport {
        val coreStats = dbStats[ProcessOwnership.CORE_DB_NAME]
        val automationStats = dbStats[ProcessOwnership.AUTOMATION_DB_NAME]
        val a2aStats = dbStats[ProcessOwnership.A2A_DB_NAME]

        val linuxExcluded = measureLinuxRootfs(filesDir)
        val modelWeightsExcluded = measureLocalModelWeights(filesDir)
        val excludedSummary = ExcludedArtifactSummary(
            linuxRootfsBytes = linuxExcluded.bytes,
            localModelWeightsBytes = modelWeightsExcluded.bytes,
            linuxRootfsFileCount = linuxExcluded.files,
            localModelWeightFileCount = modelWeightsExcluded.files,
        )

        val items = BackupModuleId.entries.map { module ->
            scanModule(
                filesDir = filesDir,
                hasSecrets = detectLiveSecrets(module),
                module = module,
                coreStats = coreStats,
                automationStats = automationStats,
                a2aStats = a2aStats,
                includeNotepad = includeNotepad,
            )
        }

        return BackupScanReport(
            modules = items,
            excludedLinuxBytes = excludedSummary.linuxRootfsBytes,
            excludedLocalModelBytes = excludedSummary.localModelWeightsBytes,
            scannedAt = nowMillis(),
            excluded = excludedSummary,
        )
    }

    private suspend fun scanModule(
        filesDir: File,
        hasSecrets: Boolean,
        module: BackupModuleId,
        coreStats: DatabaseTableStats?,
        automationStats: DatabaseTableStats?,
        a2aStats: DatabaseTableStats?,
        includeNotepad: Boolean,
    ): BackupModuleScanItem {
        val coreTables = layout.coreTablesInInsertOrder(module, includeNotepad)
        val autoTables = layout.automationTablesInInsertOrder(module)
        val a2aTables = layout.a2aTablesInInsertOrder(module)

        val coreRows = sumRows(coreStats, coreTables)
        val autoRows = sumRows(automationStats, autoTables)
        val a2aRows = sumRows(a2aStats, a2aTables)
        val dbEstimateBytes = estimateDbSliceBytes(coreStats, coreRows) +
            estimateDbSliceBytes(automationStats, autoRows) +
            estimateDbSliceBytes(a2aStats, a2aRows)

        val resourceRoots = layout.resourceRoots(filesDir, module, includeNotepad)
        val fileTotals = measureResourceRoots(filesDir, module, resourceRoots)

        val (itemCount, detail) = when (module) {
            BackupModuleId.MODELS_AND_CREDENTIALS -> {
                val providers = coreStats?.rowCount("model_providers")?.toInt() ?: 0
                val models = coreStats?.rowCount("provider_models")?.toInt() ?: 0
                val count = (providers + models).coerceAtLeast(if (fileTotals.files > 0) 1 else 0)
                count to "$providers 个服务商 · $models 个模型"
            }
            BackupModuleId.CONVERSATIONS_AND_BRANCHES -> {
                val convs = coreStats?.rowCount("conversations")?.toInt() ?: 0
                val msgs = coreStats?.rowCount("conversation_messages")?.toInt() ?: 0
                val notes = if (includeNotepad) (coreStats?.rowCount("notes")?.toInt() ?: 0) else 0
                val count = convs + notes + mediaCount
                val parts = buildList {
                    add("$convs 个会话")
                    add("$msgs 条消息")
                    if (notes > 0) add("$notes 条笔记")
                    if (mediaCount > 0) add("$mediaCount 个媒体")
                }
                count to parts.joinToString(" · ")
            }
            BackupModuleId.MEMORY_AND_PERSONA -> {
                val entries = coreStats?.rowCount("memory_entries")?.toInt() ?: 0
                val rules = coreStats?.rowCount("learning_rules")?.toInt() ?: 0
                val docs = fileTotals.files + (coreStats?.rowCount("kb_documents")?.toInt() ?: 0)
                val tables = coreStats?.rowCount("kb_tables")?.toInt() ?: 0
                val rows = coreStats?.rowCount("kb_table_rows")?.toInt() ?: 0
                val tableDetail = if (tables > 0) " · $tables 个微表 · $rows 行" else ""
                (entries + rules + docs + tables + rows) to "$entries 条记忆 · $rules 条规则 · $docs 个文档$tableDetail"
            }
            BackupModuleId.NEXO_PLUGINS -> {
                val pluginCount = countInstalledPlugins(filesDir)
                val miniAppDbBytes = measureMiniAppDbBytes(File(filesDir, "plugin2/data"))
                val totalCount = pluginCount.coerceAtLeast(if (fileTotals.files > 0) 1 else 0)
                return BackupModuleScanItem(
                    id = module,
                    itemCount = totalCount,
                    estimatedBytes = fileTotals.bytes + miniAppDbBytes,
                    hasSecrets = hasSecrets,
                    detail = "$pluginCount 个插件 · ${fileTotals.files} 个文件",
                )
            }
            BackupModuleId.TASKS_AND_AUTOMATION -> {
                val tasks = automationStats?.rowCount("agent_task_definitions")?.toInt() ?: 0
                val rooms = automationStats?.rowCount("meeting_rooms")?.toInt() ?: 0
                (tasks + rooms) to "$tasks 个任务 · $rooms 个会议室"
            }
            BackupModuleId.SKILLS_AND_MCP -> {
                val skills = coreStats?.rowCount("skill_registry")?.toInt() ?: 0
                val recipes = coreStats?.rowCount("skill_recipes")?.toInt() ?: 0
                val mcps = coreStats?.rowCount("mcp_servers")?.toInt() ?: 0
                val a2as = a2aStats?.rowCount("a2a_agents")?.toInt() ?: 0
                val totalCount = skills + recipes + mcps + a2as + connectors + mailAccounts + cloudDrives + mcpOAuth + fileTotals.files
                val detailParts = buildList {
                    add("${skills + recipes} 个 Skill")
                    add("$mcps 个 MCP")
                    if (mcpOAuth > 0) add("$mcpOAuth 项 MCP OAuth")
                    add("$connectors 个连接器")
                    add("$mailAccounts 个邮箱")
                    add("$cloudDrives 个 115/123 网盘")
                    if (a2as > 0) add("$a2as 个 A2A")
                }
                totalCount to detailParts.joinToString(" · ")
            }
            BackupModuleId.APP_SETTINGS -> {
                val prefFileBytes = File(filesDir, "datastore/nexo_settings.preferences_pb")
                    .takeIf { it.isFile }?.length() ?: 0L
                // A damaged library should not prevent scanning or exporting unrelated modules.
                // The exporter performs a strict read if settings are actually selected.
                val bookmarks = runCatching { SwitchPhoneBookmarks.capture(filesDir).items }.getOrNull().orEmpty()
                val bookmarkDetail = if (bookmarks.isEmpty()) "" else " · ${bookmarks.size} 个收藏"
                return BackupModuleScanItem(
                    id = module,
                    itemCount = 1 + fileTotals.files + bookmarks.size,
                    estimatedBytes = prefFileBytes + fileTotals.bytes + bookmarks.sumOf { it.url.toByteArray().size.toLong() + it.title.toByteArray().size },
                    hasSecrets = hasSecrets,
                    detail = "应用偏好与 ${fileTotals.files} 个配置文件$bookmarkDetail",
                )
            }
            BackupModuleId.WORKSPACE_FILES -> {
                fileTotals.files to "${fileTotals.files} 个工作区文件"
            }
        }

        return BackupModuleScanItem(
            id = module,
            itemCount = itemCount.coerceAtLeast(0),
            estimatedBytes = (dbEstimateBytes + fileTotals.bytes).coerceAtLeast(0L),
            hasSecrets = hasSecrets,
            detail = detail,
        )
    }

    private fun sumRows(stats: DatabaseTableStats?, tables: List<String>): Long =
        if (stats == null) 0L else tables.sumOf { stats.rowCount(it) }

    private fun estimateDbSliceBytes(stats: DatabaseTableStats?, moduleRows: Long): Long {
        if (stats == null || moduleRows <= 0L) return 0L
        val totalRows = stats.totalRows.coerceAtLeast(1L)
        val proportional = (stats.fileBytes * moduleRows) / totalRows
        return proportional.coerceAtLeast(moduleRows * AVG_ROW_ESTIMATE_BYTES / 4L)
    }

    private fun countInstalledPlugins(filesDir: File): Int {
        val registry = File(filesDir, "plugin2/registry.json")
        if (registry.isFile) {
            runCatching {
                val arr = org.json.JSONObject(registry.readText(Charsets.UTF_8)).optJSONArray("plugins")
                if (arr != null) return arr.length()
            }
        }
        val installed = File(filesDir, "plugin2/installed")
        return installed.listFiles()?.count { it.isDirectory } ?: 0
    }

    private fun measureMiniAppDbBytes(plugin2DataRoot: File): Long {
        if (!plugin2DataRoot.isDirectory) return 0L
        var bytes = 0L
        plugin2DataRoot.listFiles().orEmpty().forEach { dir ->
            val db = File(dir, "miniapp.db")
            if (db.isFile) bytes += db.length().coerceAtLeast(0L)
        }
        return bytes
    }

    private suspend fun measureResourceRoots(filesDir: File, module: BackupModuleId, roots: List<String>): WalkTotals {
        var files = 0
        var bytes = 0L
        val basePath = filesDir.toPath().toAbsolutePath().normalize()
        roots.forEach { rel ->
            val target = File(filesDir, rel)
            if (!Files.exists(target.toPath(), NOFOLLOW_LINKS)) return@forEach
            val attrs = runCatching {
                Files.readAttributes(target.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            }.getOrNull() ?: return@forEach
            if (attrs.isSymbolicLink) return@forEach
            if (attrs.isRegularFile) {
                if (!layout.isExcludedResourceRelativePath(module, rel)) {
                    files += 1
                    bytes += attrs.size().coerceAtLeast(0L)
                }
                return@forEach
            }
            if (attrs.isDirectory) {
                val sub = walkDirectoryBounded(target.toPath(), basePath) { relative ->
                    !layout.isExcludedResourceRelativePath(module, relative)
                }
                files += sub.files
                bytes += sub.bytes
            }
        }
        return WalkTotals(files, bytes)
    }

    private suspend fun measureLinuxRootfs(filesDir: File): WalkTotals {
        var files = 0
        var bytes = 0L
        val basePath = filesDir.toPath().toAbsolutePath().normalize()
        listOf("terminal/proot", "terminal-user/proot", "terminal/rootfs", "terminal-user/rootfs").forEach { rel ->
            val dir = File(filesDir, rel)
            if (Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)) {
                val sub = walkDirectoryBounded(dir.toPath(), basePath) { true }
                files += sub.files
                bytes += sub.bytes
            }
        }
        return WalkTotals(files, bytes)
    }

    private suspend fun measureLocalModelWeights(filesDir: File): WalkTotals {
        val localModelsDir = File(filesDir, layout.LOCAL_MODELS_DIR)
        if (!Files.isDirectory(localModelsDir.toPath(), NOFOLLOW_LINKS)) return WalkTotals(0, 0L)
        val rootPath = localModelsDir.toPath().toAbsolutePath().normalize()
        return walkDirectoryBounded(rootPath, rootPath) { rel ->
            layout.isLocalModelWeightFile(rel)
        }
    }

    private suspend fun walkDirectoryBounded(
        startDir: Path,
        baseForRelative: Path,
        includeFile: (relativePath: String) -> Boolean,
    ): WalkTotals {
        var files = 0
        var bytes = 0L
        var visited = 0
        val caller = currentCoroutineContext()
        try {
            Files.walkFileTree(startDir, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                    caller.ensureActive()
                    if (++visited > MAX_WALK_FILES_PER_ROOT) return FileVisitResult.TERMINATE
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    caller.ensureActive()
                    if (++visited > MAX_WALK_FILES_PER_ROOT) return FileVisitResult.TERMINATE
                    if (!attrs.isRegularFile || attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                    val rel = baseForRelative.relativize(file).toString().replace(File.separatorChar, '/')
                    if (includeFile(rel)) {
                        files += 1
                        bytes += attrs.size().coerceAtLeast(0L)
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException?): FileVisitResult =
                    FileVisitResult.CONTINUE
            })
        } catch (_: java.io.IOException) {
            // Estimates include the readable subset. Archive writing still requires a complete scan.
            caller.ensureActive()
        }
        return WalkTotals(files, bytes)
    }

    private data class WalkTotals(val files: Int, val bytes: Long)
}
