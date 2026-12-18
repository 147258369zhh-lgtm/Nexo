package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupJsonStreams
import io.github.mangi.nexo.data.repository.NexoBackupMigration
import io.github.mangi.nexo.data.repository.NexoBackupSummary
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.kernel.api.BackupModuleId
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipInputStream

/**
 * Archive extraction, manifest & SHA-256 verification, and forbidden-entry enforcement
 * for Nexo 2.0 switch-phone archives.
 */
internal object SwitchPhoneBackupVerifier {
    const val MAX_ENTRIES = 200_000
    const val MAX_ARCHIVE_BYTES = 8L * 1024L * 1024L * 1024L
    const val MAX_MANIFEST_BYTES = 16L * 1024L * 1024L
    const val MAX_SECRETS_BYTES = 4 * 1024 * 1024

    private val json = NexoBackupJsonStreams.json

    fun extractArchive(
        input: InputStream,
        target: File,
        checkActive: () -> Unit,
    ): ByteArray? {
        val seen = hashSetOf<String>()
        var inMemorySecrets: ByteArray? = null
        var total = 0L
        var count = 0
        val canonicalTarget = target.canonicalFile.toPath()
        ZipInputStream(object : FilterInputStream(input) { override fun close() = Unit }).use { zip ->
            while (true) {
                checkActive()
                val entry = zip.nextEntry ?: break
                if (++count > MAX_ENTRIES) throw NexoBackupException("备份条目过多")
                val rawName = if (entry.isDirectory) entry.name.trimEnd('/') else entry.name
                val path = SwitchPhoneModuleLayout.normalizeArchiveEntry(rawName)
                if (SwitchPhoneModuleLayout.isForbiddenArchivePath(path)) {
                    throw NexoBackupException("备份包含禁止的数据库、系统镜像或本机凭据条目：$path")
                }
                if (!seen.add(path)) throw NexoBackupException("备份包含重复条目")
                if (entry.isDirectory) {
                    zip.closeEntry()
                    continue
                }
                if (path != SWITCH_MANIFEST_ENTRY &&
                    !path.startsWith("modules/") &&
                    !path.startsWith("resources/")
                ) {
                    throw NexoBackupException("备份格式或条目不受支持；现有数据未更改。")
                }
                val isSecrets = path == SWITCH_SECRETS_ENTRY
                val limit = when {
                    path == SWITCH_MANIFEST_ENTRY -> MAX_MANIFEST_BYTES
                    isSecrets -> MAX_SECRETS_BYTES.toLong()
                    else -> MAX_ARCHIVE_BYTES
                }
                val outputFile = if (isSecrets) null else File(target, path).also { file ->
                    if (!file.canonicalFile.toPath().startsWith(canonicalTarget)) {
                        throw NexoBackupException("备份条目路径无效")
                    }
                    file.parentFile?.mkdirs()
                }
                val mem = if (isSecrets) ByteArrayOutputStream() else null
                (mem ?: outputFile!!.outputStream()).use { out ->
                    val buffer = ByteArray(32 * 1024)
                    var entryBytes = 0L
                    while (true) {
                        checkActive()
                        val read = zip.read(buffer)
                        if (read < 0) break
                        entryBytes += read
                        total += read
                        if (entryBytes > limit || total > MAX_ARCHIVE_BYTES) {
                            throw NexoBackupException("备份解压后超过大小限制")
                        }
                        out.write(buffer, 0, read)
                    }
                }
                if (mem != null) inMemorySecrets = mem.toByteArray()
                zip.closeEntry()
            }
        }
        val tailBuffer = ByteArray(64 * 1024)
        var tailBytes = 0L
        while (true) {
            checkActive()
            val n = input.read(tailBuffer)
            if (n < 0) break
            tailBytes += n
            if (tailBytes > MAX_ARCHIVE_BYTES) throw NexoBackupException("备份尾部超过大小限制")
        }
        return inMemorySecrets
    }

    fun readAndVerifyManifest(
        directory: File,
        expectedEncrypted: Boolean?,
        inMemorySecrets: ByteArray?,
        allowMissingSecrets: Boolean,
    ): SwitchPhoneBackupManifest {
        val manifestFile = File(directory, SWITCH_MANIFEST_ENTRY)
        if (!manifestFile.isFile || manifestFile.length() > MAX_MANIFEST_BYTES) {
            throw NexoBackupException("换机备份缺少有效清单")
        }
        val manifest = runCatching {
            json.decodeFromString<SwitchPhoneBackupManifest>(manifestFile.readText(Charsets.UTF_8))
        }.getOrElse { throw NexoBackupException("换机备份清单格式无效", it) }

        if (manifest.format != SWITCH_BACKUP_FORMAT || manifest.schemaVersion !in 1..SWITCH_BACKUP_SCHEMA_VERSION) {
            throw NexoBackupException("此换机备份格式或版本不受支持；现有数据未更改。")
        }
        NexoBackupMigration.validateSwitchManifest(manifest)
        if (expectedEncrypted != null && manifest.encrypted != expectedEncrypted) {
            throw NexoBackupException("备份加密状态与清单不一致")
        }
        val modules = manifest.resolvedModules()
        if (modules.isEmpty() || modules.size != manifest.selectedModules.size) {
            throw NexoBackupException("备份清单模块列表无效")
        }
        val currentVersions = DatabaseRegistry.currentVersions()
        manifest.databaseVersions.forEach { (dbName, version) ->
            val current = currentVersions[dbName]
            if (current != null && (version < 1 || version > current)) {
                throw NexoBackupException("$dbName 数据库版本不兼容，请使用同版或更新版 Nexo 恢复")
            }
        }
        if (manifest.totalEntries != manifest.entries.size ||
            manifest.totalBytes != manifest.entries.sumOf { it.size }
        ) {
            throw NexoBackupException("备份清单总计数校验失败")
        }

        val listedPaths = hashSetOf<String>()
        manifest.entries.forEach { entry ->
            val path = SwitchPhoneModuleLayout.normalizeArchiveEntry(entry.path)
            if (SwitchPhoneModuleLayout.isForbiddenArchivePath(path)) {
                throw NexoBackupException("备份清单包含禁止条目：$path")
            }
            if (!listedPaths.add(path)) throw NexoBackupException("备份清单包含重复条目")
            if (entry.size < 0L || (entry.mode != null && entry.mode !in 0..511)) {
                throw NexoBackupException("备份条目元数据无效")
            }
            if (path == SWITCH_SECRETS_ENTRY) {
                if (!manifest.encrypted) throw NexoBackupException("迁移凭据必须保存在加密备份中")
                if (inMemorySecrets != null) {
                    if (inMemorySecrets.size.toLong() != entry.size) throw NexoBackupException("备份凭据大小校验失败")
                    if (SwitchPhoneModuleLayout.sha256Hex(inMemorySecrets) != entry.sha256) {
                        throw NexoBackupException("备份凭据哈希校验失败")
                    }
                    json.decodeFromString<PortableSecretsBundle>(inMemorySecrets.toString(Charsets.UTF_8))
                } else if (!allowMissingSecrets) {
                    throw NexoBackupException("备份缺少迁移凭据条目")
                }
            } else {
                val file = File(directory, path)
                if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) {
                    throw NexoBackupException("备份缺少条目：$path")
                }
                if (file.length() != entry.size) throw NexoBackupException("备份文件大小校验失败：$path")
                if (SwitchPhoneModuleLayout.sha256Hex(file) != entry.sha256) {
                    throw NexoBackupException("备份文件哈希校验失败：$path")
                }
            }
        }

        if (inMemorySecrets != null && SWITCH_SECRETS_ENTRY !in listedPaths) {
            throw NexoBackupException("备份包含清单外凭据条目")
        }
        Files.walkFileTree(directory.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val rel = directory.toPath().relativize(file).toString().replace(File.separatorChar, '/')
                if (!attrs.isRegularFile || (rel != SWITCH_MANIFEST_ENTRY && rel !in listedPaths)) {
                    throw NexoBackupException("备份包含清单外文件：$rel")
                }
                return FileVisitResult.CONTINUE
            }
        })

        manifest.moduleSummaries.forEach { modSummary ->
            val members = manifest.entries.filter { it.moduleId == modSummary.moduleId }
            if (modSummary.entryCount != members.size ||
                modSummary.bytes != members.sumOf { it.size } ||
                SwitchPhoneModuleLayout.moduleSha256(members) != modSummary.sha256
            ) {
                throw NexoBackupException("备份模块校验失败：${modSummary.moduleId}")
            }
        }
        return manifest
    }

    fun verifyModulePayloads(directory: File, manifest: SwitchPhoneBackupManifest) {
        manifest.resolvedModules().forEach { module ->
            val file = File(directory, SwitchPhoneModuleLayout.modulePayloadEntry(module))
            if (!file.isFile) throw NexoBackupException("备份缺少模块数据：${module.title}")
            val payload = runCatching {
                json.decodeFromString<SwitchPhoneModulePayload>(file.readText(Charsets.UTF_8))
            }.getOrElse { throw NexoBackupException("备份模块数据损坏：${module.title}", it) }
            if (payload.moduleId != module.wireId) {
                throw NexoBackupException("备份模块标识不匹配：${module.title}")
            }
            verifyLibraryData(module, payload, manifest.schemaVersion)
            val prefix = SwitchPhoneModuleLayout.resourceEntryPrefix(module)
            if (manifest.entries.any { it.path.startsWith(prefix) && it.path.removePrefix(prefix).substringBefore('/') == "browser" }) {
                throw NexoBackupException("收藏不能通过浏览器原始文件恢复")
            }
        }
    }

    internal fun verifyLibraryData(module: BackupModuleId, payload: SwitchPhoneModulePayload, schemaVersion: Int) {
        val bookmarksExpected = schemaVersion >= 2 && module == BackupModuleId.APP_SETTINGS
        if (bookmarksExpected != (payload.browserBookmarks != null) ||
            payload.resourceRoots.any { SwitchPhoneModuleLayout.normalizeArchiveEntry(it).substringBefore('/') == "browser" }
        ) {
            throw NexoBackupException("备份中的收藏清单不完整或归属错误")
        }
        payload.browserBookmarks?.validate()
        val knowledge = payload.tables.filter { it.table.startsWith("kb_", ignoreCase = true) }
        if (schemaVersion >= 2 && module == BackupModuleId.MEMORY_AND_PERSONA) {
            SwitchPhoneKnowledge.validate(knowledge)
        } else if (knowledge.isNotEmpty()) {
            throw NexoBackupException("知识库备份数据归属错误")
        }
    }

    fun summaryFromManifest(manifest: SwitchPhoneBackupManifest, restartRequired: Boolean): NexoBackupSummary {
        val counts = linkedMapOf<BackupModuleId, Int>()
        val bytes = linkedMapOf<BackupModuleId, Long>()
        manifest.moduleSummaries.forEach { summary ->
            BackupModuleId.fromWireId(summary.moduleId)?.let { id ->
                counts[id] = summary.itemCount
                bytes[id] = summary.bytes
            }
        }
        return NexoBackupSummary(
            providerCount = manifest.providerCount,
            modelCount = manifest.modelCount,
            conversationCount = manifest.conversationCount,
            messageCount = manifest.messageCount,
            memoryBytes = manifest.memoryBytes,
            characterCount = manifest.characterCount,
            privateFileCount = manifest.totalEntries,
            privateBytes = manifest.totalBytes,
            encrypted = manifest.encrypted,
            restartRequired = restartRequired,
            fullArchive = true,
            sourceApplicationId = manifest.sourceApplicationId,
            sourceVersionName = manifest.appVersion.takeIf(String::isNotBlank),
            migrationSchemaVersion = manifest.migrationSchemaVersion,
            selectedModules = manifest.resolvedModules(),
            moduleItemCounts = counts,
            moduleBytes = bytes,
            excludedLinuxBytes = manifest.excludedLinuxBytes,
            excludedLocalModelBytes = manifest.excludedLocalModelBytes,
        )
    }
}
