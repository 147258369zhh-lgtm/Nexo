package io.github.mangi.nexo.data.repository

import java.io.FilterInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString

/** Converts exported Eta logical backups into the current Nexo portable-backup contract. */
object EtaBackupReader {
    suspend fun read(
        input: InputStream,
        password: String?,
        destinationFormat: String,
        onPhase: (String) -> Unit = {},
        consume: suspend (InputStream) -> NexoBackupSummary,
    ): NexoBackupSummary {
        val caller = currentCoroutineContext()
        onPhase("eta_read_logical_snapshot")
        val snapshot = readLogical(input, password, caller::ensureActive)
        caller.ensureActive()
        val root = parseRoot(snapshot.json)
        val version = validateMetadata(root)
        onPhase("eta_convert_logical_snapshot")
        caller.ensureActive()
        val converted = convertFormat(root, destinationFormat)
        return try {
            caller.ensureActive()
            consume(ByteArrayInputStream(converted)).copy(
                legacySource = true,
                encrypted = snapshot.encrypted,
                fullArchive = snapshot.archiveMetadata != null,
                // This export format identifies the schema, not a verified source package.
                sourceApplicationId = null,
                sourceVersionName = "Eta",
                migrationSchemaVersion = version,
                privateFileCount = snapshot.archiveMetadata?.privateFileCount ?: 0,
                privateBytes = snapshot.archiveMetadata?.privateBytes ?: 0L,
            )
        } finally {
            converted.fill(0)
        }
    }

    private fun parseRoot(source: ByteArray): JsonObject =
        try { Json.parseToJsonElement(source.decodeToString(throwOnInvalidSequence = true)).jsonObject }
        catch (failure: IllegalArgumentException) { throw NexoBackupException("Eta 逻辑备份 JSON 无效", failure) }

    private const val ETA_FORMAT = "eta-backup"
    private const val ETA_JSON_ENTRY = "eta-backup.json"
    private const val MAX_LOGICAL_BYTES = NexoBackupJsonStreams.MAX_BACKUP_BYTES
    private const val MAX_ARCHIVE_BYTES = 8L * 1024L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 16L * 1024L * 1024L
    private const val MAX_ARCHIVE_ENTRIES = 200_000
    private const val MANIFEST_ENTRY = "manifest.json"
    private val etaJson = Json { ignoreUnknownKeys = true }
    private data class ArchiveMetadata(val privateFileCount: Int, val privateBytes: Long)
    private data class LogicalSnapshot(val json: ByteArray, val encrypted: Boolean, val archiveMetadata: ArchiveMetadata? = null)

    @Serializable
    private data class ArchiveManifest(
        val format: String,
        val schemaVersion: Int,
        val encrypted: Boolean,
        val roots: List<ArchiveRoot>,
        val sections: List<ArchiveSection>,
        val entries: List<ArchiveEntry>,
        val links: List<ArchiveLink> = emptyList(),
        val directories: List<ArchiveDirectory> = emptyList(),
        val totalEntries: Int = 0,
        val totalBytes: Long = 0,
        val providerCount: Int,
        val modelCount: Int,
        val conversationCount: Int,
        val messageCount: Int,
    )
    @Serializable private data class ArchiveRoot(val name: String, val present: Boolean)
    @Serializable private data class ArchiveEntry(val path: String, val section: String, val size: Long, val sha256: String, val recordCount: Int = 0, val mode: Int? = null)
    @Serializable private data class ArchiveLink(val path: String, val target: String)
    @Serializable private data class ArchiveDirectory(val path: String, val mode: Int? = null)
    @Serializable private data class ArchiveSection(val name: String, val present: Boolean, val entryCount: Int, val files: Int, val bytes: Long, val sha256: String, val recordCount: Int = 0)
    private fun validateMetadata(root: JsonObject): Int {
        val format = root["format"]?.jsonPrimitive?.content
            ?: throw NexoBackupException("Eta 备份缺少格式标识")
        if (format != ETA_FORMAT) throw NexoBackupException("不支持的 Eta 备份格式：$format")
        val version = root["schemaVersion"]?.jsonPrimitive?.content?.toIntOrNull()
            ?: throw NexoBackupException("Eta 备份缺少版本")
        if (version !in 1..8) throw NexoBackupException("不支持的 Eta 备份版本：$version")
        return version
    }

    private fun convertFormat(root: JsonObject, destinationFormat: String): ByteArray {
        val providers = root["providers"] as? JsonArray
        val convertedProviders = providers?.let { rows ->
            JsonArray(rows.map { row ->
                val item = row as? JsonObject ?: throw NexoBackupException("Eta 提供商记录无效")
                val provider = item["provider"] as? JsonObject ?: throw NexoBackupException("Eta 提供商配置无效")
                val baseUrl = provider["baseUrl"]?.jsonPrimitive?.content.orEmpty().trim()
                val migratedProvider = if (baseUrl.startsWith("http://", ignoreCase = true)) {
                    JsonObject(provider + ("allowInsecureHttp" to JsonPrimitive(true)))
                } else provider
                JsonObject(item + ("provider" to migratedProvider))
            })
        }
        val converted = root.toMutableMap().apply {
            put("format", JsonPrimitive(destinationFormat))
            if (convertedProviders != null) put("providers", convertedProviders)
        }
        return JsonObject(converted).toString().toByteArray(Charsets.UTF_8)
    }

    private fun readLogical(input: InputStream, password: String?, checkActive: () -> Unit): LogicalSnapshot {
        val probe = PushbackInputStream(input, 8)
        checkActive()
        val encrypted = isRetiredBackupContainer(probe.peekBackupBytes(8))
        val decoded = if (encrypted) {
            val secret = password?.takeIf(String::isNotEmpty) ?: throw NexoBackupException("此 Eta 备份已加密，请输入备份密码")
            NexoBackupEncryptedInputStream.retired(probe, secret)
        } else probe
        return decoded.use { stream ->
            val header = PushbackInputStream(stream, 64)
            val prefix = header.peekBackupBytes(64)
            val first = prefix.firstOrNull { !it.toInt().toChar().isWhitespace() }
                ?: throw NexoBackupException("备份文件为空")
            when {
                first == '{'.code.toByte() -> LogicalSnapshot(readLimited(header, MAX_LOGICAL_BYTES, checkActive), encrypted)
                prefix.isZipHeader() -> {
                    val archive = readArchiveLogical(header, encrypted, checkActive)
                    LogicalSnapshot(archive.first, encrypted, archive.second)
                }
                else -> throw NexoBackupException("无法识别 Eta 备份内容")
            }
        }
    }

    private data class ArchivedFile(val size: Long, val sha256: String)

    private fun readArchiveLogical(input: InputStream, encrypted: Boolean, checkActive: () -> Unit): Pair<ByteArray, ArchiveMetadata> {
        var logical: ByteArray? = null
        var manifestBytes: ByteArray? = null
        var entryCount = 0
        var totalBytes = 0L
        val files = linkedMapOf<String, ArchivedFile>()
        val directories = linkedSetOf<String>()
        ZipInputStream(object : FilterInputStream(input) { override fun close() = Unit }, Charsets.UTF_8).use { zip ->
            while (true) {
                checkActive()
                val entry = zip.nextEntry ?: break
                if (++entryCount > MAX_ARCHIVE_ENTRIES) throw NexoBackupException("Eta 完整迁移包条目过多")
                val path = entry.name.trimEnd('/').also { validateArchivePath(it, entry.isDirectory) }
                if (entry.isDirectory) {
                    if (zip.read() != -1) throw NexoBackupException("Eta 目录条目包含数据")
                    if (!directories.add(path)) throw NexoBackupException("Eta 完整迁移包包含重复目录")
                    zip.closeEntry()
                    continue
                }
                if (path in files || path == MANIFEST_ENTRY && manifestBytes != null) throw NexoBackupException("Eta 完整迁移包包含重复条目")
                val output = ByteArrayOutputStream()
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                var size = 0L
                val limit = when (path) { ETA_JSON_ENTRY -> MAX_LOGICAL_BYTES; MANIFEST_ENTRY -> MAX_MANIFEST_BYTES; else -> MAX_ARCHIVE_BYTES }
                while (true) {
                    checkActive()
                    val read = zip.read(buffer)
                    if (read < 0) break
                    size += read
                    totalBytes += read
                    if (size > limit || totalBytes > MAX_ARCHIVE_BYTES) throw NexoBackupException("Eta 完整迁移包解压后超过大小限制")
                    digest.update(buffer, 0, read)
                    if (path == ETA_JSON_ENTRY || path == MANIFEST_ENTRY) output.write(buffer, 0, read)
                }
                val item = ArchivedFile(size, digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) })
                files[path] = item
                if (path == ETA_JSON_ENTRY) logical = output.toByteArray()
                if (path == MANIFEST_ENTRY) manifestBytes = output.toByteArray()
                zip.closeEntry()
            }
        }
        // ZipInputStream may stop at the central directory. Consume the containing
        // stream to verify completion before handing any data to the importer.
        val tail = ByteArray(64 * 1024)
        var tailBytes = 0L
        while (true) {
            checkActive()
            val count = input.read(tail)
            if (count < 0) break
            tailBytes += count
            if (count == 0 || tailBytes > MAX_ARCHIVE_BYTES) throw NexoBackupException("Eta 备份尾部无效")
        }
        val logicalBytes = logical ?: throw NexoBackupException("Eta 完整迁移包缺少逻辑备份")
        val manifestData = manifestBytes ?: throw NexoBackupException("Eta 完整迁移包缺少清单")
        val manifest = runCatching { etaJson.decodeFromString<ArchiveManifest>(manifestData.toString(Charsets.UTF_8)) }
            .getOrElse { throw NexoBackupException("Eta 完整迁移包清单无效", it) }
        if (manifest.format != "eta-full-backup" || manifest.schemaVersion !in 1..3) throw NexoBackupException("不支持的 Eta 完整迁移包版本")
        if (manifest.encrypted != encrypted) throw NexoBackupException("Eta 完整迁移包的加密状态与清单不一致")
        if (manifest.entries.size != manifest.totalEntries || manifest.entries.sumOf { it.size } != manifest.totalBytes) {
            throw NexoBackupException("Eta 完整迁移包清单计数不一致")
        }
        if (manifest.entries.map { it.path }.toSet().size != manifest.entries.size) throw NexoBackupException("Eta 完整迁移包清单含重复文件")
        val expectedRootNames = setOf("databases", "shared_prefs", "files", "no_backup")
        if (manifest.roots.map { it.name }.toSet() != expectedRootNames || manifest.roots.size != expectedRootNames.size) {
            throw NexoBackupException("Eta 完整迁移包清单根目录无效")
        }
        val archivedPaths = manifest.entries.mapTo(mutableSetOf()) { it.path } +
            manifest.directories.map { it.path } + manifest.links.map { it.path }
        if (manifest.roots.any { it.present != ("data/${it.name}" in archivedPaths) }) {
            throw NexoBackupException("Eta 完整迁移包根目录状态不一致")
        }
        val declaredDirectories = manifest.directories.mapTo(linkedSetOf()) { directory ->
            validateArchivePath(directory.path, directory = true)
            if (directory.mode != null && directory.mode !in 0..511) throw NexoBackupException("Eta 完整迁移包目录权限无效")
            directory.path
        }
        if (declaredDirectories.size != manifest.directories.size || declaredDirectories != directories) throw NexoBackupException("Eta 完整迁移包目录清单不一致")
        val declaredLinks = manifest.links.mapTo(linkedSetOf()) { link ->
            validateArchivePath(link.path)
            if (!link.path.startsWith("data/files/") || link.target.isBlank() || link.target.length > 4096 || '\u0000' in link.target) {
                throw NexoBackupException("Eta 完整迁移包链接无效")
            }
            val target = java.nio.file.Path.of(link.target)
            val resolved = java.nio.file.Path.of(link.path).parent.resolve(target).normalize()
            if (target.isAbsolute || '\\' in link.target || Regex("^[A-Za-z]:").containsMatchIn(link.target) ||
                !resolved.startsWith(java.nio.file.Path.of("data/files"))) throw NexoBackupException("Eta 完整迁移包链接越界")
            link.path
        }
        if (declaredLinks.size != manifest.links.size || (declaredDirectories intersect declaredLinks).isNotEmpty() ||
            (declaredDirectories intersect files.keys).isNotEmpty() ||
            (declaredLinks intersect manifest.entries.map { it.path }.toSet()).isNotEmpty()) {
            throw NexoBackupException("Eta 完整迁移包元数据路径冲突")
        }
        val expectedSections = listOf("core", "runtime", "meeting", "meeting_artifacts", "conversation_extensions", "learning", "tasks", "a2a", "projects", "notifications", "mcp_skills", "settings", "secrets", "workspace")
        if (manifest.sections.map { it.name }.toSet() != expectedSections.toSet() || manifest.sections.size != expectedSections.size) {
            throw NexoBackupException("Eta 完整迁移包分区清单无效")
        }
        val expectedPaths = manifest.entries.mapTo(linkedSetOf()) { entry ->
            checkActive()
            validateArchivePath(entry.path)
            if (entry.section !in expectedSections) throw NexoBackupException("Eta 完整迁移包分区无效")
            val actual = files[entry.path] ?: throw NexoBackupException("Eta 完整迁移包缺少文件")
            if (entry.size != actual.size || !entry.sha256.equals(actual.sha256, ignoreCase = true)) {
                throw NexoBackupException("Eta 完整迁移包文件校验失败")
            }
            entry.path
        }
        if (expectedPaths != files.keys - MANIFEST_ENTRY) throw NexoBackupException("Eta 完整迁移包包含清单外文件")
        manifest.sections.forEach { section ->
            val entries = manifest.entries.filter { it.section == section.name }
            if (section.files != entries.size || section.entryCount != entries.size || section.bytes != entries.sumOf { it.size }) {
                throw NexoBackupException("Eta 完整迁移包分区清单不一致")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            entries.sortedBy { it.path }.forEach { entry ->
                digest.update(entry.path.toByteArray(Charsets.UTF_8)); digest.update(0)
                digest.update(entry.sha256.toByteArray(Charsets.US_ASCII)); digest.update('\n'.code.toByte())
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (!actual.equals(section.sha256, ignoreCase = true)) throw NexoBackupException("Eta 完整迁移包分区哈希校验失败")
        }
        val privateEntries = manifest.entries.filter { it.path.startsWith("data/") }
        return logicalBytes to ArchiveMetadata(privateEntries.size, privateEntries.sumOf { it.size })
    }

    private fun validateArchivePath(path: String, directory: Boolean = false) {
        // Real full archives include the directory roots listed as present in the manifest.
        if (directory && path in setOf("data/files", "data/databases", "data/no_backup", "data/shared_prefs")) return
        if (path.isBlank() || path.startsWith('/') || '\\' in path || '\u0000' in path ||
            path.split('/').any { it.isBlank() || it == "." || it == ".." } ||
            (!(path.startsWith("data/databases/") || path.startsWith("data/shared_prefs/") ||
                path.startsWith("data/files/") || path.startsWith("data/no_backup/")) &&
                path !in setOf(ETA_JSON_ENTRY, MANIFEST_ENTRY))) {
            throw NexoBackupException("Eta 完整迁移包路径无效")
        }
    }
    private fun readLimited(input: InputStream, limit: Long, checkActive: () -> Unit): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            checkActive()
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (count == 0 || total > limit) throw NexoBackupException("Eta 备份逻辑数据超过 512 MiB 限制")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}
