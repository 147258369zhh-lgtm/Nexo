package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import android.net.Uri
import android.os.FileObserver
import io.github.mangi.nexo.agent.plugin2.Plugin2Registry.githubProjectLocation
import io.github.mangi.nexo.agent.plugin2.Plugin2Registry.legacyApprovalFile
import io.github.mangi.nexo.agent.plugin2.Plugin2Registry.ownedDirectory
import io.github.mangi.nexo.agent.plugin2.Plugin2Registry.safeFolderName
import io.github.mangi.nexo.agent.plugin2.Plugin2Registry.sha256
import io.github.mangi.nexo.core.AndroidAgentLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files

/**
 * Manages Plugin 2.0 installation, hot-reload from dev/, version snapshots & rollback,
 * per-plugin data:// files, encrypted secrets, preferences, Safe Mode & Circuit Breaker.
 */
class Plugin2Store(
    context: Context,
    private val syncProvider: suspend (storageId: String, active: Plugin2ProviderRef?) -> Unit,
    private val secretStore: Plugin2SecretStore = Plugin2SecretStore(context),
) : Plugin2ToolRegistry {
    private val appContext = context.applicationContext
    val rootDir: File = File(appContext.filesDir, "plugin2").apply { mkdirs() }
    val devRoot: File = File(rootDir, "dev").apply { mkdirs() }
    private val installedRoot: File = File(rootDir, "installed").apply { mkdirs() }
    private val snapshotsRoot: File = File(rootDir, "snapshots").apply { mkdirs() }
    private val dataRoot: File = File(rootDir, "data").apply { mkdirs() }
    private val registryFile: File = File(rootDir, "registry.json")
    private val statePrefs by lazy {
        appContext.getSharedPreferences("nexo_plugin2_state", Context.MODE_PRIVATE)
    }
    private val approvals = File(appContext.noBackupFilesDir, APPROVALS_DIRECTORY)
    private val prefStore = Plugin2PreferenceStore(appContext)

    fun revisionFlow(): StateFlow<Int> = sharedRevision.asStateFlow()

    override fun isSafeMode(): Boolean = statePrefs.getBoolean(KEY_SAFE_MODE, false)

    fun setSafeMode(enabled: Boolean) {
        synchronized(LOCK) {
            statePrefs.edit().putBoolean(KEY_SAFE_MODE, enabled).apply()
            cachedSettingsTakeover(appContext)?.let { settingsTakeover.value = it.withSafeMode(enabled) }
        }
        notifyChanged()
    }

    fun dataDirFor(pluginId: String): File {
        require(Plugin2ManifestParser.isValidId(pluginId))
        return synchronized(LOCK) {
            require(canAccessDirectory(pluginId)) { "PLUGIN2_STORAGE_OWNER_CONFLICT" }
            ownedDirectory(dataRoot, pluginId).apply { mkdirs() }
        }
    }

    private fun canAccessDirectory(pluginId: String): Boolean {
        val key = safeFolderName(pluginId)
        return key !in uninstalling && Plugin2Registry.read(appContext).none {
            it.id != pluginId && safeFolderName(it.id) == key
        }
    }

    fun resolveDataUri(pluginId: String, uri: String): File {
        require(uri.startsWith("data://")) { "仅允许访问 data:// 私有存储路径：$uri" }
        val rel = uri.removePrefix("data://").trimStart('/')
        require(!rel.contains("..")) { "非法存储路径：$uri" }
        val base = dataDirFor(pluginId).canonicalFile
        val resolved = if (rel.isEmpty()) base else File(base, rel).canonicalFile
        require(resolved.path == base.path || resolved.path.startsWith(base.path + File.separator)) {
            "路径越界：$uri"
        }
        return resolved
    }

    fun preferences(): Plugin2PreferenceStore = prefStore

    fun secrets(): Plugin2SecretStore = secretStore

    fun listRecords(): List<Plugin2Record> = synchronized(LOCK) { loadRegistryLocked() }

    override fun findRecord(pluginId: String): Plugin2Record? =
        listRecords().firstOrNull { it.id == pluginId }

    fun listOperational(): List<Plugin2Record> {
        val safe = isSafeMode()
        return listRecords().filter { it.isOperational(safe) }
    }

    fun activeStyleTokens(): Plugin2StyleTokens? =
        mergePlugin2StyleTokens(listOperational().mapNotNull { it.manifest.contributes.styleTokens })

    fun activeSlots(slot: String): List<Plugin2SlotEntry> =
        listOperational().flatMap { p ->
            p.manifest.contributes.uiEntries.filter { it.slot == slot }.map { Plugin2SlotEntry(p, it) }
        }

    fun activeCommands(): List<Plugin2CommandEntry> =
        listOperational().flatMap { p ->
            p.manifest.contributes.commands.map { Plugin2CommandEntry(p, it) }
        }

    fun activeScreen(target: String): Plugin2ScreenEntry? = firstScreen(listOperational(), target)

    private fun firstScreen(records: List<Plugin2Record>, target: String): Plugin2ScreenEntry? =
        records.firstNotNullOfOrNull { p ->
            p.manifest.contributes.screens.firstOrNull { it.target == target }?.let { Plugin2ScreenEntry(p, it) }
        }

    private fun settingsTakeoverFor(records: List<Plugin2Record>): Plugin2SettingsTakeover {
        val eligible = records.filter { it.isOperational(safeMode = false) }
        val slots = eligible.asSequence().flatMap { plugin ->
            plugin.manifest.contributes.uiEntries.asSequence()
                .map { Plugin2SlotEntry(plugin, it) }
        }.groupBy { it.entry.slot }
        return Plugin2SettingsTakeover(
            appContext,
            slotEntries = slots,
            safeMode = isSafeMode(),
            records = records.toList(),
            commands = eligible.flatMap { p ->
                p.manifest.contributes.commands.map { Plugin2CommandEntry(p, it) }
            },
            screens = Plugin2ScreenTargets.ALL.mapNotNull { target ->
                firstScreen(eligible, target)?.let { target to it }
            }.toMap(),
            style = mergePlugin2StyleTokens(eligible.mapNotNull { it.manifest.contributes.styleTokens }),
        )
    }

    private fun publishSettingsTakeoverIfLoaded(records: List<Plugin2Record>) {
        if (cachedSettingsTakeover(appContext) != null) settingsTakeover.value = settingsTakeoverFor(records)
    }

    fun activeTools(): List<Plugin2ToolEntry> =
        listOperational().filter { p -> p.manifest.runtime?.type in Plugin2RuntimeTypes.ALL }.flatMap { p ->
            p.manifest.contributes.tools.mapNotNull { tool ->
                runCatching {
                    val schemaText = p.resolveInstallFile(tool.inputSchema).readText(Charsets.UTF_8)
                    Plugin2ToolEntry(
                        qualifiedName = qualifyToolName(p.id, tool.id),
                        plugin = p,
                        tool = tool,
                        schemaJson = JSONObject(schemaText),
                    )
                }.getOrNull()
            }
        }

    fun listDevDirectories(): List<File> =
        devRoot.listFiles()?.filter { it.isDirectory && File(it, "plugin.json").isFile }
            ?.sortedBy { it.name }
            ?: emptyList()

    fun listSnapshots(pluginId: String): List<String> {
        if (!Plugin2ManifestParser.isValidId(pluginId)) return emptyList()
        return synchronized(LOCK) {
            if (!canAccessDirectory(pluginId)) emptyList()
            else PluginPackageFiles.versions(ownedDirectory(snapshotsRoot, pluginId))
        }
    }

    suspend fun installFromDirectory(
        sourceDir: File,
        sourceKind: String = "dev",
    ): Plugin2Record = installChecked(sourceDir, sourceKind).first

    suspend fun installVerifiedDevelopment(sourceDir: File, expectedDigest: ByteArray,
        checkActive: () -> Unit): Plugin2Record =
        installChecked(sourceDir, "dev", expectedDigest = expectedDigest, checkActive = checkActive).first

    suspend fun installGitHubProject(project: GitHubPluginProject, checkActive: () -> Unit): Pair<Plugin2Record, Boolean> =
        installChecked(project.directory, "github", upstream = project.sourceUrl, expectedDigest = project.digest,
            checkActive = checkActive)

    private suspend fun installChecked(
        sourceDir: File, sourceKind: String,
        restoring: Plugin2Record? = null, snapshotVersion: String? = null, upstream: String? = null,
        expectedDigest: ByteArray? = null, checkActive: () -> Unit = {}, archiveSource: String? = null,
    ): Pair<Plugin2Record, Boolean> {
        val report = Plugin2Validator.validateDirectory(sourceDir)
        val expected = report.manifest
        require(report.ok && expected != null) {
            "插件校验失败：\n" + report.errors.joinToString("\n")
        }
        if (restoring != null) require(expected.id == restoring.id && expected.version == snapshotVersion) { "快照声明与所选插件版本不符" }
        val canonicalSource = sourceDir.canonicalFile
        val now = System.currentTimeMillis()
        val (record, previous) = synchronized(LOCK) {
            val current = Plugin2Registry.read(appContext).toMutableList()
            val prev = current.firstOrNull { it.id == expected.id }
            check(safeFolderName(expected.id) !in uninstalling) { "PLUGIN2_UNINSTALL_IN_PROGRESS" }
            Plugin2Registry.checkOwners(current.filterNot { it.id == expected.id }.map { it.manifest } + expected)
            checkActive()
            if (restoring != null) check(prev == restoring) { "插件安装状态已变更，请重新选择版本" }
            if (restoring == null && sourceKind == "dev" && prev?.sourceKind == "dev" &&
                File(prev.sourcePath).canonicalFile != canonicalSource) {
                throw io.github.mangi.nexo.agent.tool.ToolPreconditionException(
                    "PLUGIN2_DEV_SOURCE_CONFLICT",
                    "插件 ${expected.id} 已绑定开发目录 ${prev.sourcePath}，请在原目录更新或为当前目录使用新 ID。",
                )
            }
            if (upstream != null && restoring == null && prev != null) {
                if (prev.sourceKind == "github" && prev.sourcePath == upstream && prev.manifest == expected &&
                    File(prev.installDir).isDirectory) return prev to false
                require(prev.sourceKind == "github" && githubProjectLocation(prev.sourcePath) == githubProjectLocation(upstream)) {
                    "该编号已由其他来源安装"
                }
            }
            val parent = ownedDirectory(installedRoot, expected.id).canonicalFile
            require(!parent.toPath().startsWith(canonicalSource.toPath())) { "源目录包含安装目录" }
            Files.createDirectories(parent.toPath())
            val candidate = Files.createTempDirectory(parent.toPath(), "install-").toFile()
            val updated = try {
                PluginPackageFiles.copyDirectory(sourceDir, candidate)
                val copied = Plugin2Validator.validateDirectory(candidate)
                val manifest = copied.manifest
                require(copied.ok && manifest != null) { "插件副本校验失败：\n" + copied.errors.joinToString("\n") }
                require(manifest == expected) { "复制时插件声明已变更" }
                if (expectedDigest != null) require(expectedDigest.contentEquals(GitHubPluginProject.digest(candidate))) {
                    "已检查的插件文件发生变化"
                }
                val sourcePath = upstream ?: restoring?.sourcePath ?: archiveSource ?: sourceDir.canonicalPath
                val trustTier = Plugin2RuntimeFenceEnforcer.enforceTrustTierNonPromotion(prev, sourceKind)
                val auditReport = Plugin2SecurityAuditor.auditDirectory(candidate, sourceKind, manifest)
                val auditDigest = sha256(Plugin2SecurityAuditor.toJson(auditReport).toString())
                val requiresApproval = manifest.requiresApprovalForUiOrPrivileged() || trustTier.isThirdParty
                val next = Plugin2Record(
                    id = manifest.id, version = manifest.version,
                    enabled = prev?.enabled ?: true,
                    approved = !requiresApproval || (
                        prev?.approved == true && (prev.manifest.requiresApprovalForUiOrPrivileged() || prev.trustTier.isThirdParty) &&
                            prev.sourceKind == sourceKind &&
                            prev.trustTier == trustTier &&
                            (restoring != null || prev.sourcePath == sourcePath ||
                                (upstream != null && githubProjectLocation(prev.sourcePath) == githubProjectLocation(upstream))) &&
                            prev.manifest.coversApprovalScopeOf(manifest)
                        ),
                    sourceKind = sourceKind, sourcePath = sourcePath, installDir = candidate.path,
                    installedAt = prev?.installedAt ?: now, updatedAt = now, manifest = manifest,
                    trustTier = trustTier, auditDigest = auditDigest,
                )
                if (prev != null && prev.version != manifest.version) {
                    PluginPackageFiles.snapshot(
                        File(prev.installDir), ownedDirectory(snapshotsRoot, prev.id),
                        prev.version, prev.sourcePath.takeIf { prev.sourceKind == "github" },
                    )
                }
                checkActive()
                current.removeAll { it.id == next.id }
                current.add(0, next)
                val newKey = scopedApprovalFile(next)
                val oldKey = prev?.let(::scopedApprovalFile)
                val oldLegacyKey = prev?.let { legacyApprovalFile(approvals, it.id, it.installDir) }
                val created = if (next.approved && requiresApproval) {
                    createApproval(newKey)
                } else {
                    Files.deleteIfExists(newKey.toPath())
                    false
                }
                try {
                    persistRegistryLocked(current)
                } catch (failure: Throwable) {
                    if (created) Files.deleteIfExists(newKey.toPath())
                    throw failure
                }
                if (oldKey != null && oldKey != newKey) oldKey.delete()
                oldLegacyKey?.delete()
                next
            } catch (failure: Throwable) {
                candidate.deleteRecursively()
                throw failure
            }
            // Old installs may still use installed/<id>/<version>. Only reclaim our own superseded copy.
            prev?.let { File(it.installDir) }?.takeIf { it.parentFile == parent && it.path != updated.sourcePath }
                ?.deleteRecursively()
            updated to prev
        }
        notifyChanged()
        val active = record.isOperational(isSafeMode())
        if (previous != null) {
            val retained = record.manifest.contributes.providers.map { it.id }.toSet()
            val obsolete = previous.manifest.contributes.providers.filter { !active || it.id !in retained }
            syncProviders(previous, obsolete)
        }
        if (active) {
            syncProviders(record)
        }
        return record to true
    }

    suspend fun installFromZipUri(uri: Uri): Plugin2Record {
        val tmpDir = Files.createTempDirectory(rootDir.toPath(), "tmp_extract_").toFile()
        return try {
            appContext.contentResolver.openInputStream(uri)?.use { stream ->
                PluginPackageFiles.extract(stream, tmpDir)
            } ?: error("无法读取选择的压缩包")
            val candidate = locateManifestRoot(tmpDir)
                ?: error("压缩包内未找到 plugin.json 或 manifest.json")
            NexusAppPackager.normalizeManifestRoot(candidate)
            installChecked(candidate, sourceKind = "zip", archiveSource = uri.toString()).first
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    suspend fun installFromZipFile(zipFile: File, sourceKind: String = "nexusapp"): Plugin2Record {
        val tmpDir = Files.createTempDirectory(rootDir.toPath(), "tmp_extract_").toFile()
        return try {
            FileInputStream(zipFile).use { stream ->
                PluginPackageFiles.extract(stream, tmpDir)
            }
            val candidate = locateManifestRoot(tmpDir)
                ?: error("压缩包内未找到 plugin.json 或 manifest.json")
            NexusAppPackager.normalizeManifestRoot(candidate)
            installChecked(candidate, sourceKind = sourceKind, archiveSource = zipFile.canonicalPath).first
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    suspend fun reload(pluginId: String, expectedDigest: ByteArray? = null, checkActive: () -> Unit = {}): Plugin2Record {
        val existing = findRecord(pluginId) ?: error("未安装插件：$pluginId")
        val src = File(existing.sourcePath)
        require(src.isDirectory && File(src, "plugin.json").isFile) {
            "找不到原始开发目录：${existing.sourcePath}（仅 dev/ 目录支持热重载）"
        }
        return installChecked(src, existing.sourceKind, expectedDigest = expectedDigest, checkActive = checkActive).first
    }

    suspend fun rollback(pluginId: String, targetVersion: String? = null): Plugin2Record {
        val existing = findRecord(pluginId) ?: error("未安装插件：$pluginId")
        val versions = listSnapshots(pluginId)
        val chosen = targetVersion ?: versions.firstOrNull { it != existing.version }
            ?: error("插件 $pluginId 没有可回滚的历史版本快照")
        require(chosen in versions) { "快照不存在：$chosen" }
        val zip = File(snapshotsRoot, "${safeFolderName(pluginId)}/$chosen.zip")
        require(zip.isFile) { "快照不存在：$chosen" }
        val tmpDir = Files.createTempDirectory(rootDir.toPath(), "tmp_rollback_").toFile()
        return try {
            FileInputStream(zip).use { PluginPackageFiles.extract(it, tmpDir) }
            val upstream = if (existing.sourceKind == "github") java.util.zip.ZipFile(zip).use { archive ->
                requireNotNull(archive.comment) { "快照缺少上游提交记录" }
            } else null
            installChecked(tmpDir, existing.sourceKind, restoring = existing, snapshotVersion = chosen,
                upstream = upstream).first
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    /** Call only after a user confirms the capability scope of this exact installed copy. */
    suspend fun recordPrivilegedApproval(expected: Plugin2Record, granted: Boolean): Plugin2Record {
        val updated = synchronized(LOCK) {
            check(safeFolderName(expected.id) !in uninstalling) { "PLUGIN2_UNINSTALL_IN_PROGRESS" }
            val records = Plugin2Registry.read(appContext)
            val current = records.firstOrNull { it.id == expected.id } ?: error("插件未安装")
            check(current.installDir == expected.installDir && current.manifest == expected.manifest) { "插件已更新" }
            saveApproval(current, granted)
            val requiresApproval = current.manifest.requiresApprovalForUiOrPrivileged() || current.trustTier.isThirdParty
            val next = current.copy(approved = granted || !requiresApproval)
            publishSettingsTakeoverIfLoaded(records.map { if (it.id == next.id) next else it })
            next
        }
        notifyChanged()
        syncProviders(updated)
        return updated
    }

    suspend fun setEnabled(pluginId: String, enabled: Boolean): Plugin2Record {
        val updated = synchronized(LOCK) {
            val current = Plugin2Registry.read(appContext).toMutableList()
            val idx = current.indexOfFirst { it.id == pluginId }
            check(safeFolderName(pluginId) !in uninstalling) { "PLUGIN2_UNINSTALL_IN_PROGRESS" }
            require(idx >= 0) { "未安装插件：$pluginId" }
            val next = current[idx].copy(
                enabled = enabled,
                consecutiveFailures = if (enabled) 0 else current[idx].consecutiveFailures,
                trippedReason = if (enabled) null else current[idx].trippedReason,
                updatedAt = System.currentTimeMillis(),
            )
            current[idx] = next
            persistRegistryLocked(current)
            next
        }
        notifyChanged()
        syncProviders(updated)
        return updated
    }

    suspend fun uninstall(pluginId: String, clearHostData: () -> Unit = {}) {
        val key = safeFolderName(pluginId)
        val pending = synchronized(LOCK) {
            val current = Plugin2Registry.read(appContext).toMutableList()
            val prev = current.firstOrNull { it.id == pluginId } ?: return
            check(key !in uninstalling) { "PLUGIN2_UNINSTALL_IN_PROGRESS" }
            val installed = ownedDirectory(installedRoot, pluginId)
            val snapshots = ownedDirectory(snapshotsRoot, pluginId)
            ownedDirectory(dataRoot, pluginId)
            saveApproval(prev, false)
            current[current.indexOf(prev)] = prev.copy(enabled = false, approved = false)
            persistRegistryLocked(current)
            uninstalling.add(key)
            prev to listOf(installed, snapshots)
        }
        try {
            // Retain a disabled owner until host cleanup succeeds, including across process death.
            clearHostData()
            synchronized(LOCK) {
                val current = Plugin2Registry.read(appContext)
                check(current.single { it.id == pluginId }.installDir == pending.first.installDir)
                persistRegistryLocked(current.filterNot { it.id == pluginId })
            }
            pending.second.forEach(Plugin2Registry::deleteTree)
        } finally {
            synchronized(LOCK) { uninstalling.remove(key) }
            notifyChanged()
            syncProviders(pending.first)
        }
    }

    /** Commit against the installation that ran, never its replacement with the same id. */
    fun recordSuccess(expected: Plugin2Record) = updateHealth(expected) { current ->
        if (current.consecutiveFailures == 0) current else current.copy(consecutiveFailures = 0)
    }

    fun recordFailure(expected: Plugin2Record, reason: String) = updateHealth(expected) { current ->
        val count = current.consecutiveFailures + 1
        val tripped = if (count >= CIRCUIT_BREAKER_THRESHOLD) {
            "连续失败 $count 次已自动熔断：${reason.take(120)}"
        } else null
        current.copy(consecutiveFailures = count, trippedReason = tripped, enabled = tripped == null)
    }

    private fun updateHealth(expected: Plugin2Record, change: (Plugin2Record) -> Plugin2Record) {
        synchronized(LOCK) {
            val records = Plugin2Registry.read(appContext).toMutableList()
            val index = records.indexOfFirst { it.id == expected.id }
            val current = requirePlugin2InvocationRecord(records.getOrNull(index), expected, isSafeMode())
            val next = change(current)
            if (next == current) return
            records[index] = next
            persistRegistryLocked(records)
        }
        notifyChanged()
    }

    /** Converge to the current registry even when an older provider write completes late. */
    private suspend fun syncProviders(record: Plugin2Record,
        providers: List<Plugin2ProviderRef> = record.manifest.contributes.providers,
    ) {
        if (providers.isEmpty()) return
        providerWrites.withLock {
            val current = synchronized(LOCK) { Plugin2Registry.read(appContext) }
            for (provider in providers) {
                val storageId = providerStorageId(record.id, provider.id)
                val owner = current.firstOrNull { candidate ->
                    candidate.manifest.contributes.providers.any { providerStorageId(candidate.id, it.id) == storageId }
                }
                if (owner != null && owner.id != record.id) continue
                val active = owner?.takeIf { it.isOperational(isSafeMode()) }
                    ?.manifest?.contributes?.providers?.singleOrNull { it.id == provider.id }
                try {
                    syncProvider(storageId, active)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    AndroidAgentLogger.warn("Plugin provider update failed: " + error.javaClass.simpleName)
                }
            }
        }
    }

    private fun loadRegistryLocked(): List<Plugin2Record> = try {
        Plugin2Registry.read(appContext, strict = false)
    } catch (error: Exception) {
        AndroidAgentLogger.warn("Plugin registry unavailable: " + error.javaClass.simpleName)
        emptyList()
    }

    private fun persistRegistryLocked(records: List<Plugin2Record>) {
        Plugin2Registry.write(rootDir, registryFile, records)
        publishSettingsTakeoverIfLoaded(records)
    }

    private fun notifyChanged() {
        sharedRevision.update { it + 1 }
    }

    private fun saveApproval(record: Plugin2Record, granted: Boolean) {
        val file = scopedApprovalFile(record)
        if (granted) createApproval(file) else Files.deleteIfExists(file.toPath())
        Files.deleteIfExists(legacyApprovalFile(approvals, record.id, record.installDir).toPath())
    }

    private fun scopedApprovalFile(record: Plugin2Record): File = Plugin2Registry.scopedApprovalFile(
        approvals, record.manifest, record.sourceKind, record.sourcePath,
        JSONObject(record.resolveInstallFile("plugin.json").readText(Charsets.UTF_8)),
    )

    private fun createApproval(file: File): Boolean {
        val path = file.toPath()
        Files.createDirectories(path.parent)
        return try {
            Files.createFile(path)
            true
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            check(Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            false
        }
    }

    companion object {
        fun settingsTakeoverFlow(): StateFlow<Plugin2SettingsTakeover?> = settingsTakeover.asStateFlow()

        fun cachedSettingsTakeover(context: Context): Plugin2SettingsTakeover? =
            settingsTakeover.value?.takeIf { it.appContext === context.applicationContext }

        suspend fun awaitSettingsTakeover(context: Context): Plugin2SettingsTakeover {
            cachedSettingsTakeover(context)?.let { return it }
            return withContext(Dispatchers.IO) {
                val app = context.applicationContext
                synchronized(LOCK) {
                    cachedSettingsTakeover(app)?.let { return@synchronized it }
                    val store = Plugin2Store(app, { _, _ -> error("Read-only settings observer") })
                    settingsRegistryObserver?.stopWatching()
                    val registryEvents = FileObserver.MOVED_TO or FileObserver.DELETE or FileObserver.CLOSE_WRITE
                    settingsRegistryObserver = object : FileObserver(store.rootDir, registryEvents) {
                        override fun onEvent(event: Int, path: String?) {
                            if (path != store.registryFile.name) return
                            // Runtime processes may update the registry without this process's revision signal.
                            synchronized(LOCK) {
                                if (settingsRegistryObserver === this) {
                                    store.publishSettingsTakeoverIfLoaded(store.loadRegistryLocked())
                                }
                            }
                        }
                    }.apply { startWatching() }
                    store.settingsTakeoverFor(store.loadRegistryLocked()).also { settingsTakeover.value = it }
                }
            }
        }

        /** Read the persisted registry directly; do not initialize the manager, cache or directories. */
        fun inventorySnapshot(context: Context): Plugin2InventorySnapshot = synchronized(LOCK) {
            val app = context.applicationContext
            val records = Plugin2Registry.read(app)
            val safeMode = app.getSharedPreferences("nexo_plugin2_state", Context.MODE_PRIVATE).getBoolean(KEY_SAFE_MODE, false)
            Plugin2InventorySnapshot(records, safeMode)
        }

        const val APPROVALS_DIRECTORY = "plugin2-local-approvals"

        private const val KEY_SAFE_MODE = "safe_mode"
        private const val CIRCUIT_BREAKER_THRESHOLD = 3
        private val LOCK = Any()
        private val providerWrites = Mutex()
        private val uninstalling = mutableSetOf<String>()
        private val sharedRevision = MutableStateFlow(0)
        private val settingsTakeover = MutableStateFlow<Plugin2SettingsTakeover?>(null)
        private var settingsRegistryObserver: FileObserver? = null

        fun qualifyToolName(pluginId: String, toolId: String): String =
            Plugin2ToolCatalog.qualifyToolName(pluginId, toolId)

        fun providerStorageId(pluginId: String, providerId: String): String =
            "plugin2_${pluginId.replace('.', '_')}_$providerId"

        fun requireApprovedProvider(context: Context, id: String, baseUrl: String) {
            if (!id.startsWith("plugin2_")) return
            val inventory = inventorySnapshot(context)
            check(inventory.records.any { record ->
                record.isOperational(inventory.safeMode) && record.manifest.contributes.providers.any { provider ->
                    providerStorageId(record.id, provider.id) == id &&
                        provider.baseUrl.trim().trimEnd('/') == baseUrl.trim().trimEnd('/')
                }
            }) { "插件模型服务没有当前执行批准" }
        }

        private fun locateManifestRoot(extracted: File): File? =
            NexusAppPackager.locatePackageRoot(extracted)
    }
}
