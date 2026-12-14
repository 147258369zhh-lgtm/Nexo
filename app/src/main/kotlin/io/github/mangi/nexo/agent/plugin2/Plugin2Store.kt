package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import android.net.Uri
import android.os.FileObserver
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class Plugin2Record(
    val id: String,
    val version: String,
    val enabled: Boolean,
    val approved: Boolean,
    val sourceKind: String, // "dev" | "zip"
    val sourcePath: String,
    val installDir: String,
    val installedAt: Long,
    val updatedAt: Long,
    val consecutiveFailures: Int = 0,
    val trippedReason: String? = null,
    val manifest: Plugin2Manifest,
    val trustTier: PluginTrustTier = PluginTrustTier.resolveFromSourceKind(sourceKind),
    val auditDigest: String = "",
) {
    fun isOperational(safeMode: Boolean): Boolean =
        !safeMode && enabled && approved && trippedReason == null

    fun resolveInstallFile(relativePath: String): File {
        val root = File(installDir).canonicalFile
        val target = File(root, relativePath).canonicalFile
        require(target.toPath().startsWith(root.toPath())) { "非法插件文件路径：$relativePath" }
        return target
    }
}

internal data class Plugin2InventorySnapshot(val records: List<Plugin2Record>, val safeMode: Boolean)

internal data class Plugin2SlotEntry(
    val plugin: Plugin2Record,
    val entry: Plugin2UiEntryRef,
)

internal data class Plugin2CommandEntry(
    val plugin: Plugin2Record,
    val command: Plugin2CommandRef,
)

internal data class Plugin2ScreenEntry(
    val plugin: Plugin2Record,
    val screen: Plugin2ScreenRef,
)

internal data class Plugin2SettingsTakeover(
    val appContext: Context,
    private val candidate: Plugin2ScreenEntry?,
    private val slotEntries: Map<String, List<Plugin2SlotEntry>>,
    private val safeMode: Boolean,
) {
    val entry: Plugin2ScreenEntry? get() = candidate.takeUnless { safeMode }

    fun activeSlots(slot: String): List<Plugin2SlotEntry> = if (safeMode) emptyList() else slotEntries[slot].orEmpty()

    fun withSafeMode(enabled: Boolean) = copy(safeMode = enabled)
}

internal data class Plugin2ToolEntry(
    val qualifiedName: String,
    val plugin: Plugin2Record,
    val tool: Plugin2ToolRef,
    val schemaJson: JSONObject,
)

/**
 * Manages Plugin 2.0 installation, hot-reload from dev/, version snapshots & rollback,
 * per-plugin data:// files, encrypted secrets, preferences, Safe Mode & Circuit Breaker.
 */
internal class Plugin2Store(context: Context) {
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
    private val secretStore = Plugin2SecretStore(appContext)

    fun revisionFlow(): StateFlow<Int> = sharedRevision.asStateFlow()

    fun isSafeMode(): Boolean = statePrefs.getBoolean(KEY_SAFE_MODE, false)

    fun setSafeMode(enabled: Boolean) {
        synchronized(LOCK) {
            statePrefs.edit().putBoolean(KEY_SAFE_MODE, enabled).apply()
            cachedSettingsTakeover(appContext)?.let { settingsTakeover.value = it.withSafeMode(enabled) }
        }
        notifyChanged()
    }

    fun dataDirFor(pluginId: String): File {
        val safe = pluginId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(dataRoot, safe).apply { mkdirs() }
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

    fun findRecord(pluginId: String): Plugin2Record? =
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
        val settingsSlots = eligible.asSequence().flatMap { plugin ->
            plugin.manifest.contributes.uiEntries.asSequence()
                .filter { it.slot.startsWith("settings.") }
                .map { Plugin2SlotEntry(plugin, it) }
        }.groupBy { it.entry.slot }
        return Plugin2SettingsTakeover(
            appContext,
            firstScreen(eligible, Plugin2ScreenTargets.SETTINGS),
            settingsSlots,
            isSafeMode(),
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
        val dir = File(snapshotsRoot, safeFolderName(pluginId))
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()?.filter { it.isFile && it.extension == "zip" }
            ?.sortedWith(compareByDescending<File> { Files.getLastModifiedTime(it.toPath()) }.thenBy { it.name })
            ?.map { it.nameWithoutExtension }
            ?: emptyList()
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
        require(report.ok && report.manifest != null) {
            "插件校验失败：\n" + report.errors.joinToString("\n")
        }
        val expected = report.manifest
        if (restoring != null) require(expected.id == restoring.id && expected.version == snapshotVersion) { "快照声明与所选插件版本不符" }
        val canonicalSource = sourceDir.canonicalFile
        val now = System.currentTimeMillis()
        val (record, previous) = synchronized(LOCK) {
            val current = loadRegistryLocked().toMutableList()
            val prev = current.firstOrNull { it.id == expected.id }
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
            val parent = File(installedRoot, safeFolderName(expected.id)).canonicalFile
            require(!parent.toPath().startsWith(canonicalSource.toPath())) { "源目录包含安装目录" }
            Files.createDirectories(parent.toPath())
            val candidate = Files.createTempDirectory(parent.toPath(), "install-").toFile()
            val updated = try {
                copyDirectory(sourceDir, candidate)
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
                if (prev != null && prev.version != manifest.version) saveSnapshotLocked(prev)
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
        val active = record.isOperational(isSafeMode())
        if (previous != null) {
            val retained = record.manifest.contributes.providers.map { it.id }.toSet()
            val obsolete = previous.manifest.contributes.providers.filter { !active || it.id !in retained }
            syncProviders(previous, enable = false, providers = obsolete)
        }
        if (active) {
            syncProviders(record, enable = true)
        }
        notifyChanged()
        return record to true
    }

    suspend fun installFromZipUri(uri: Uri): Plugin2Record {
        val tmpDir = Files.createTempDirectory(rootDir.toPath(), "tmp_extract_").toFile()
        return try {
            appContext.contentResolver.openInputStream(uri)?.use { stream ->
                unzipSafely(stream, tmpDir)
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
                unzipSafely(stream, tmpDir)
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
            FileInputStream(zip).use { unzipSafely(it, tmpDir) }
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
            val records = loadRegistryLocked()
            val current = records.firstOrNull { it.id == expected.id } ?: error("插件未安装")
            check(current.installDir == expected.installDir && current.manifest == expected.manifest) { "插件已更新" }
            saveApproval(current, granted)
            val requiresApproval = current.manifest.requiresApprovalForUiOrPrivileged() || current.trustTier.isThirdParty
            val next = current.copy(approved = granted || !requiresApproval)
            publishSettingsTakeoverIfLoaded(records.map { if (it.id == next.id) next else it })
            next
        }
        syncProviders(updated, enable = updated.isOperational(isSafeMode()))
        notifyChanged()
        return updated
    }

    suspend fun setEnabled(pluginId: String, enabled: Boolean): Plugin2Record {
        val updated = synchronized(LOCK) {
            val current = loadRegistryLocked().toMutableList()
            val idx = current.indexOfFirst { it.id == pluginId }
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
        syncProviders(updated, enable = updated.isOperational(isSafeMode()))
        notifyChanged()
        return updated
    }

    suspend fun uninstall(pluginId: String) {
        val removed = synchronized(LOCK) {
            val current = loadRegistryLocked().toMutableList()
            val prev = current.firstOrNull { it.id == pluginId }
            prev?.let { saveApproval(it, false) }
            current.removeAll { it.id == pluginId }
            persistRegistryLocked(current)
            File(installedRoot, safeFolderName(pluginId)).deleteRecursively()
            File(snapshotsRoot, safeFolderName(pluginId)).deleteRecursively()
            prev
        }
        if (removed != null) {
            syncProviders(removed, enable = false)
        }
        notifyChanged()
    }

    fun recordSuccess(pluginId: String) {
        val rec = findRecord(pluginId) ?: return
        if (rec.consecutiveFailures == 0 && rec.trippedReason == null) return
        synchronized(LOCK) {
            val current = loadRegistryLocked().toMutableList()
            val idx = current.indexOfFirst { it.id == pluginId }
            if (idx >= 0) {
                current[idx] = current[idx].copy(consecutiveFailures = 0, trippedReason = null)
                persistRegistryLocked(current)
            }
        }
        notifyChanged()
    }

    fun recordFailure(pluginId: String, reason: String) {
        synchronized(LOCK) {
            val current = loadRegistryLocked().toMutableList()
            val idx = current.indexOfFirst { it.id == pluginId }
            if (idx >= 0) {
                val nextCount = current[idx].consecutiveFailures + 1
                val tripped = if (nextCount >= CIRCUIT_BREAKER_THRESHOLD) {
                    "连续失败 $nextCount 次已自动熔断：${reason.take(120)}"
                } else null
                current[idx] = current[idx].copy(
                    consecutiveFailures = nextCount,
                    trippedReason = tripped ?: current[idx].trippedReason,
                    enabled = if (tripped != null) false else current[idx].enabled,
                )
                persistRegistryLocked(current)
            }
        }
        notifyChanged()
    }

    private suspend fun syncProviders(record: Plugin2Record, enable: Boolean,
        providers: List<Plugin2ProviderRef> = record.manifest.contributes.providers,
    ) {
        providers.forEach { p ->
            val storageId = providerStorageId(record.id, p.id)
            runCatching {
                val existing = ProviderRepository.providerById(storageId)
                if (enable) {
                    val next = OpenAiCompatibleProviderSetting(
                        id = storageId,
                        name = "${p.name.resolve()} (插件)",
                        baseUrl = p.baseUrl,
                        sourceType = ProviderSourceTypes.CUSTOM,
                        apiKey = "plugin-managed",
                        isEnabled = true,
                        isBuiltIn = false,
                        models = existing?.models ?: emptyList(),
                    )
                    if (existing == null) ProviderRepository.addProvider(next)
                    else ProviderRepository.updateProvider(next)
                } else if (existing != null) {
                    ProviderRepository.deleteProvider(storageId)
                }
            }
        }
    }

    private fun loadRegistryLocked(): List<Plugin2Record> {
        if (!registryFile.isFile) return emptyList()
        return runCatching {
            val root = JSONObject(registryFile.readText(Charsets.UTF_8))
            val arr = root.optJSONArray("plugins") ?: JSONArray()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val installDir = obj.getString("installDir")
                    val manifestFile = File(installDir, "plugin.json")
                    if (!manifestFile.isFile) continue
                    val record = runCatching {
                        decodeRecord(obj, installDir, manifestFile.readText(Charsets.UTF_8), approvals)
                    }.getOrNull() ?: continue
                    add(record)
                }
            }
        }.getOrElse { emptyList() }
    }

    private fun persistRegistryLocked(records: List<Plugin2Record>) {
        val arr = JSONArray()
        records.forEach { r ->
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("version", r.version)
                    .put("enabled", r.enabled)
                    .put("sourceKind", r.sourceKind)
                    .put("sourcePath", r.sourcePath)
                    .put("installDir", r.installDir)
                    .put("installedAt", r.installedAt)
                    .put("updatedAt", r.updatedAt)
                    .put("consecutiveFailures", r.consecutiveFailures)
                    .put("trippedReason", r.trippedReason ?: "")
                    .put("trustTier", r.trustTier.wireValue)
                    .put("auditDigest", r.auditDigest),
            )
        }
        val pending = File.createTempFile("registry-", ".new", rootDir)
        try {
            FileOutputStream(pending).use { output ->
                output.write(JSONObject().put("plugins", arr).toString(2).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            Files.move(pending.toPath(), registryFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
        publishSettingsTakeoverIfLoaded(records)
    }

    private fun saveSnapshotLocked(record: Plugin2Record) {
        val dir = File(record.installDir)
        if (!dir.isDirectory) return
        val snapDir = File(snapshotsRoot, safeFolderName(record.id)).apply { mkdirs() }
        val snapZip = File(snapDir, "${record.version}.zip")
        val pending = File.createTempFile("snapshot-", ".new", snapDir)
        try {
            zipDirectory(dir, pending, record.sourcePath.takeIf { record.sourceKind == "github" })
            Files.move(pending.toPath(), snapZip.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
        // Retain at most 5 recent snapshots per plugin
        val old = snapDir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty().drop(5)
        old.forEach { it.delete() }
    }

    private fun notifyChanged() {
        sharedRevision.value = sharedRevision.value + 1
    }

    private fun saveApproval(record: Plugin2Record, granted: Boolean) {
        val file = scopedApprovalFile(record)
        if (granted) createApproval(file) else Files.deleteIfExists(file.toPath())
        Files.deleteIfExists(legacyApprovalFile(approvals, record.id, record.installDir).toPath())
    }

    private fun scopedApprovalFile(record: Plugin2Record): File = scopedApprovalFile(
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
                    val store = Plugin2Store(app)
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
            val root = File(app.filesDir, "plugin2")
            val file = File(root, "registry.json")
            val records = if (java.nio.file.Files.notExists(file.toPath())) emptyList() else {
                val rows = JSONObject(file.readText(Charsets.UTF_8)).getJSONArray("plugins")
                val installedRoot = File(root, "installed").canonicalFile.toPath()
                (0 until rows.length()).map { index ->
                    val row = rows.getJSONObject(index)
                    val dir = row.getString("installDir")
                    val manifestFile = File(dir, "plugin.json").canonicalFile
                    require(manifestFile.toPath().startsWith(installedRoot)) { "Plugin2 安装目录无效" }
                    decodeRecord(row, dir, manifestFile.readText(Charsets.UTF_8), File(app.noBackupFilesDir, APPROVALS_DIRECTORY))
                }.also { require(it.distinctBy(Plugin2Record::id).size == it.size) { "Plugin2 索引含重复标识" } }
            }
            val safeMode = app.getSharedPreferences("nexo_plugin2_state", Context.MODE_PRIVATE).getBoolean(KEY_SAFE_MODE, false)
            Plugin2InventorySnapshot(records, safeMode)
        }

        private fun decodeRecord(obj: JSONObject, installDir: String, raw: String,
            approvals: File,
        ): Plugin2Record {
            val root = JSONObject(raw)
            val manifest = Plugin2ManifestParser.parse(root)
            require(manifest.id == obj.getString("id") && manifest.version == obj.getString("version"))
            val kind = obj.optString("sourceKind", "dev")
            val source = obj.optString("sourcePath", installDir)
            val resolvedTier = PluginTrustTier.resolveFromSourceKind(kind)
            val storedTier = obj.optString("trustTier").takeIf(String::isNotBlank)?.let(PluginTrustTier::fromWireValue)
            val trustTier = if (storedTier == PluginTrustTier.THIRD_PARTY_IMPORTED) PluginTrustTier.THIRD_PARTY_IMPORTED else resolvedTier
            val requiresApproval = manifest.requiresApprovalForUiOrPrivileged() || trustTier.isThirdParty
            val approved = !requiresApproval ||
                Files.isRegularFile(scopedApprovalFile(approvals, manifest, kind, source, root).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                Files.isRegularFile(legacyApprovalFile(approvals, manifest.id, installDir, raw).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
            return Plugin2Record(
                id = manifest.id, version = manifest.version, enabled = obj.optBoolean("enabled", true), approved = approved,
                sourceKind = kind, sourcePath = source, installDir = installDir,
                installedAt = obj.optLong("installedAt", 0L), updatedAt = obj.optLong("updatedAt", 0L),
                consecutiveFailures = obj.optInt("consecutiveFailures", 0),
                trippedReason = obj.optString("trippedReason").takeIf(String::isNotBlank), manifest = manifest,
                trustTier = trustTier, auditDigest = obj.optString("auditDigest"),
            )
        }

        private fun scopedApprovalFile(directory: File, manifest: Plugin2Manifest, kind: String, source: String, root: JSONObject): File {
            val permissions = manifest.declaredPermissions().toSet().intersect(MiniAppPermissions.EXPLICIT_CONSENT_REQUIRED)
            val scope = JSONObject().put("permissions", JSONArray(permissions.sorted()))
            for (key in listOf("runtime", "login", "network", "triggers", "watchers", "requires")) {
                root.opt(key)?.let { scope.put(key, it) }
            }
            val contributes = root.getJSONObject("contributes")
            for (key in listOf("tools", "commands", "providers", "hooks", "screens", "uiEntries", "configPage", "styleTokens")) {
                contributes.opt(key)?.let { scope.put(key, it) }
            }
            if (!scope.has("triggers")) contributes.opt("triggers")?.let { scope.put("triggers", it) }
            if (!scope.has("watchers")) contributes.opt("watchers")?.let { scope.put("watchers", it) }
            val origin = if (kind == "github") githubProjectLocation(source) else source
            val identity = JSONArray().put(manifest.id).put(kind).put(origin).put(scope)
            return File(directory, "v2-" + sha256(canonicalJson(identity)))
        }

        private fun canonicalJson(value: Any): String = when (value) {
            is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
                JSONObject.quote(key) + ":" + canonicalJson(value.get(key))
            }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonicalJson(value.get(it)) }
            is String -> JSONObject.quote(value)
            else -> value.toString()
        }

        private fun legacyApprovalFile(directory: File, id: String, dir: String,
            raw: String = File(dir, "plugin.json").readText(Charsets.UTF_8),
        ): File = File(directory, sha256("$id\u0000$dir\u0000$raw"))

        private fun sha256(value: String): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).toHexString()
        internal const val APPROVALS_DIRECTORY = "plugin2-local-approvals"

        private const val KEY_SAFE_MODE = "safe_mode"
        private const val CIRCUIT_BREAKER_THRESHOLD = 3
        private val LOCK = Any()
        private val sharedRevision = MutableStateFlow(0)
        private val settingsTakeover = MutableStateFlow<Plugin2SettingsTakeover?>(null)
        private var settingsRegistryObserver: FileObserver? = null

        fun qualifyToolName(pluginId: String, toolId: String): String =
            "plugin__${pluginId.replace('.', '_')}__${toolId}"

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

        private fun safeFolderName(id: String): String = id.replace(Regex("[^A-Za-z0-9._-]"), "_")

        private fun copyDirectory(src: File, dst: File) {
            val root = src.canonicalFile.toPath()
            src.walkTopDown().onEnter { folder ->
                require(Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    folder.canonicalFile.toPath().startsWith(root)) { "插件包目录不可包含链接" }
                true
            }.onFail { _, error -> throw error }.forEach { file ->
                val rel = file.relativeTo(src).invariantSeparatorsPath
                if (rel.isEmpty()) return@forEach
                val out = File(dst, rel)
                if (file.isDirectory) check(out.mkdirs() || out.isDirectory) { "无法复制插件目录" }
                else {
                    require(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                        file.canonicalFile.toPath().startsWith(root)) { "插件包只允许普通文件" }
                    Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use {
                        Files.copy(it, out.toPath())
                    }
                }
            }
        }

        private fun githubProjectLocation(source: String): String =
            source.replaceFirst(Regex("/tree/[0-9a-fA-F]{40,64}(?=/|$)"), "/tree")

        private fun zipDirectory(src: File, outZip: File, upstream: String?) {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
                if (upstream != null) zos.setComment(upstream)
                src.walkTopDown().filter { it.isFile }.forEach { file ->
                    val entryName = file.relativeTo(src).invariantSeparatorsPath
                    zos.putNextEntry(ZipEntry(entryName))
                    FileInputStream(file).use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }

        private fun unzipSafely(input: java.io.InputStream, destDir: File) {
            val destCanonical = destDir.canonicalFile
            var entries = 0
            var totalBytes = 0L
            ZipInputStream(BufferedInputStream(input)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entries++
                    require(entries <= 800) { "压缩包文件过多" }
                    val out = File(destDir, entry.name).canonicalFile
                    require(out.path.startsWith(destCanonical.path + File.separator)) {
                        "检测到非法 Zip 路径穿越：${entry.name}"
                    }
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { fos ->
                            val buf = ByteArray(8192)
                            while (true) {
                                val read = zis.read(buf)
                                if (read <= 0) break
                                totalBytes += read
                                require(totalBytes <= 64L * 1024L * 1024L) { "解压体积超过 64MB 上限" }
                                fos.write(buf, 0, read)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
        }

        private fun locateManifestRoot(extracted: File): File? =
            NexusAppPackager.locatePackageRoot(extracted)
    }
}

internal class Plugin2PreferenceStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("nexo_plugin2_prefs", Context.MODE_PRIVATE)

    fun get(pluginId: String, manifest: Plugin2Manifest, key: String): String? {
        val stored = prefs.getString("${pluginId}::$key", null)
        if (stored != null) return stored
        return manifest.contributes.preferences.firstOrNull { it.key == key }?.defaultValue
    }

    fun getAll(pluginId: String, manifest: Plugin2Manifest): JSONObject {
        val obj = JSONObject()
        manifest.contributes.preferences.forEach { def ->
            val v = get(pluginId, manifest, def.key)
            if (v != null) {
                when (def.type) {
                    "boolean" -> obj.put(def.key, v.toBooleanStrictOrNull() ?: false)
                    "number" -> obj.put(def.key, v.toDoubleOrNull() ?: 0.0)
                    else -> obj.put(def.key, v)
                }
            }
        }
        // Include extra dynamic keys written directly if any
        val prefix = "${pluginId}::"
        prefs.all.forEach { (k, v) ->
            if (k.startsWith(prefix)) {
                val shortKey = k.removePrefix(prefix)
                if (!obj.has(shortKey)) obj.put(shortKey, v ?: JSONObject.NULL)
            }
        }
        return obj
    }

    fun set(pluginId: String, key: String, value: String?) {
        val editor = prefs.edit()
        if (value == null) editor.remove("${pluginId}::$key")
        else editor.putString("${pluginId}::$key", value)
        editor.apply()
    }
}

internal class Plugin2SecretStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("nexo_plugin2_secrets", Context.MODE_PRIVATE)

    fun get(pluginId: String, key: String): String {
        val raw = prefs.getString("${pluginId}::$key", null) ?: return ""
        return if (raw.startsWith(ENC_PREFIX)) decrypt(raw.removePrefix(ENC_PREFIX)).orEmpty()
        else if (raw.startsWith(PLAIN_PREFIX)) String(Base64.decode(raw.removePrefix(PLAIN_PREFIX), Base64.NO_WRAP), Charsets.UTF_8)
        else raw
    }

    fun set(pluginId: String, key: String, value: String) {
        val fullKey = "${pluginId}::$key"
        if (value.isEmpty()) {
            prefs.edit().remove(fullKey).apply()
            return
        }
        val encoded = encrypt(value)?.let { ENC_PREFIX + it }
            ?: (PLAIN_PREFIX + Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
        prefs.edit().putString(fullKey, encoded).apply()
    }

    private fun getOrCreateKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            gen.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            gen.generateKey()
        }
    }.getOrNull()

    private fun encrypt(plain: String): String? = runCatching {
        val key = getOrCreateKey() ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(1 + iv.size + enc.size)
        packed[0] = iv.size.toByte()
        System.arraycopy(iv, 0, packed, 1, iv.size)
        System.arraycopy(enc, 0, packed, 1 + iv.size, enc.size)
        Base64.encodeToString(packed, Base64.NO_WRAP)
    }.getOrNull()

    private fun decrypt(b64: String): String? = runCatching {
        val key = getOrCreateKey() ?: return null
        val packed = Base64.decode(b64, Base64.NO_WRAP)
        val ivLen = packed[0].toInt() and 0xFF
        val iv = packed.copyOfRange(1, 1 + ivLen)
        val enc = packed.copyOfRange(1 + ivLen, packed.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        String(cipher.doFinal(enc), Charsets.UTF_8)
    }.getOrNull()

    private companion object {
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "nexo_plugin2_secrets_v1"
        const val ENC_PREFIX = "enc_v1:"
        const val PLAIN_PREFIX = "b64_v1:"
    }
}
