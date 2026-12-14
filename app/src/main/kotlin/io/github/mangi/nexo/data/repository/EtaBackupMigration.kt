package io.github.mangi.nexo.data.repository

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.security.MessageDigest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString

/** Converts exported Eta logical backups into the current Nexo portable-backup contract. */
internal object EtaBackupMigration {
    private const val ETA_FORMAT = "eta-backup"
    private const val ETA_JSON_ENTRY = "eta-backup.json"
    private const val MAX_LOGICAL_BYTES = 512L * 1024L * 1024L
    private const val MAX_ARCHIVE_BYTES = 8L * 1024L * 1024L * 1024L
    private const val MAX_MANIFEST_BYTES = 16L * 1024L * 1024L
    private const val MAX_ARCHIVE_ENTRIES = 200_000
    private const val MANIFEST_ENTRY = "manifest.json"
    private val etaJson = Json { ignoreUnknownKeys = true }
    private val ETA_MAGIC = byteArrayOf(0x45, 0x54, 0x41, 0x42, 0x41, 0x4b, 0x31, 0x00)

    suspend fun inspect(context: Context, input: InputStream, password: String? = null): NexoBackupSummary = withContext(Dispatchers.IO) {
        val snapshot = readLogical(input, password)
        val metadata = validateMetadata(snapshot.json).copy(
            fullArchive = snapshot.archiveMetadata?.fullArchive ?: false,
            encrypted = snapshot.encrypted,
            privateFileCount = snapshot.archiveMetadata?.privateFileCount ?: 0,
            privateBytes = snapshot.archiveMetadata?.privateBytes ?: 0L,
        )
        NexoBackupRepository.inspect(context, ByteArrayInputStream(convertFormat(snapshot.json))).copy(
            legacySource = true,
            encrypted = metadata.encrypted,
            fullArchive = metadata.fullArchive,
            sourceApplicationId = "fuck.andes",
            sourceVersionName = "Eta",
            migrationSchemaVersion = metadata.schemaVersion,
            privateFileCount = metadata.privateFileCount,
            privateBytes = metadata.privateBytes,
        )
    }

    suspend fun import(
        context: Context,
        input: InputStream,
        password: String? = null,
        onCommitted: () -> Unit = {},
        forgetCredentials: (String) -> Unit = ProviderCredentialRepository::forget,
        onPhase: (String) -> Unit = {},
        providerKeyCipher: ProviderApiKeyCipher = ProviderApiKeyCipher(context),
    ): NexoBackupSummary = withContext(Dispatchers.IO) {
        onPhase("eta_read_logical_snapshot")
        val snapshot = readLogical(input, password)
        val metadata = validateMetadata(snapshot.json).copy(
            fullArchive = snapshot.archiveMetadata?.fullArchive ?: false,
            encrypted = snapshot.encrypted,
            privateFileCount = snapshot.archiveMetadata?.privateFileCount ?: 0,
            privateBytes = snapshot.archiveMetadata?.privateBytes ?: 0L,
        )
        onPhase("eta_convert_logical_snapshot")
        NexoBackupRepository.import(
            context = context,
            input = ByteArrayInputStream(convertFormat(snapshot.json)),
            onCommitted = onCommitted,
            forgetCredentials = forgetCredentials,
            onPhase = onPhase,
            providerKeyCipher = providerKeyCipher,
            importMode = NexoBackupImportMode.MERGE,
        ).copy(
            legacySource = true,
            encrypted = metadata.encrypted,
            fullArchive = metadata.fullArchive,
            sourceApplicationId = "fuck.andes",
            sourceVersionName = "Eta",
            migrationSchemaVersion = metadata.schemaVersion,
            privateFileCount = metadata.privateFileCount,
            privateBytes = metadata.privateBytes,
        )
    }

    private data class Metadata(
        val schemaVersion: Int,
        val fullArchive: Boolean = false,
        val encrypted: Boolean = false,
        val privateFileCount: Int = 0,
        val privateBytes: Long = 0L,
    )
    private data class ArchiveMetadata(val privateFileCount: Int, val privateBytes: Long, val encrypted: Boolean, val fullArchive: Boolean = true)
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
    private fun validateMetadata(logical: ByteArray): Metadata {
        val root = runCatching { Json.parseToJsonElement(logical.toString(Charsets.UTF_8)).jsonObject }
            .getOrElse { throw NexoBackupException("Eta 逻辑备份 JSON 无效", it) }
        val format = root["format"]?.jsonPrimitive?.content
            ?: throw NexoBackupException("Eta 备份缺少格式标识")
        if (format != ETA_FORMAT) throw NexoBackupException("不支持的 Eta 备份格式：$format")
        val version = root["schemaVersion"]?.jsonPrimitive?.content?.toIntOrNull()
            ?: throw NexoBackupException("Eta 备份缺少版本")
        if (version !in 1..8) throw NexoBackupException("不支持的 Eta 备份版本：$version")
        return Metadata(version)
    }

    internal fun convertFormat(source: ByteArray): ByteArray {
        val root = runCatching { Json.parseToJsonElement(source.toString(Charsets.UTF_8)).jsonObject }
            .getOrElse { throw NexoBackupException("Eta 逻辑备份 JSON 无效", it) }
        if (root["format"]?.jsonPrimitive?.content != ETA_FORMAT) {
            throw NexoBackupException("Eta 备份格式标识无效")
        }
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
            put("format", JsonPrimitive(NexoBackupDocument.FORMAT))
            if (convertedProviders != null) put("providers", convertedProviders)
        }
        return JsonObject(converted).toString().toByteArray(Charsets.UTF_8)
    }

    private fun readLogical(input: InputStream, password: String?): LogicalSnapshot {
        val probe = PushbackInputStream(input, 8)
        val prefix = ByteArray(8)
        val count = probe.read(prefix)
        if (count > 0) probe.unread(prefix, 0, count)
        val encrypted = count == ETA_MAGIC.size && isEncrypted(prefix)
        val decoded = if (encrypted) {
            val secret = password?.takeIf(String::isNotEmpty) ?: throw NexoBackupException("此 Eta 备份已加密，请输入备份密码")
            EtaEncryptedInputStream(probe, secret)
        } else probe
        return decoded.use { stream ->
            val header = PushbackInputStream(stream, 64)
            val prefix = ByteArray(64)
            var count = 0
            while (count < prefix.size) {
                val next = header.read()
                if (next < 0) break
                prefix[count++] = next.toByte()
                if (!next.toChar().isWhitespace()) break
            }
            if (count == 0) throw NexoBackupException("备份文件为空")
            header.unread(prefix, 0, count)
            val first = prefix.take(count).first { !it.toInt().toChar().isWhitespace() }.toInt() and 0xff
            when {
                first == '{'.code -> LogicalSnapshot(readLimited(header, MAX_LOGICAL_BYTES + 1), encrypted)
                else -> {
                    val zipPrefix = ByteArray(4)
                    val zipCount = header.read(zipPrefix)
                    if (zipCount > 0) header.unread(zipPrefix, 0, zipCount)
                    if (zipCount >= 2 && zipPrefix[0] == 'P'.code.toByte() && zipPrefix[1] == 'K'.code.toByte()) {
                        val archive = readArchiveLogical(header, encrypted)
                        LogicalSnapshot(archive.first, encrypted || archive.second.encrypted, archive.second)
                    } else throw NexoBackupException("无法识别 Eta 备份内容")
                }
            }
        }
    }

    private data class ArchivedFile(val size: Long, val sha256: String)

    private fun readArchiveLogical(input: InputStream, encrypted: Boolean): Pair<ByteArray, ArchiveMetadata> {
        var logical: ByteArray? = null
        var manifestBytes: ByteArray? = null
        var entryCount = 0
        var totalBytes = 0L
        val files = linkedMapOf<String, ArchivedFile>()
        val directories = linkedSetOf<String>()
        ZipInputStream(input, Charsets.UTF_8).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++entryCount > MAX_ARCHIVE_ENTRIES) throw NexoBackupException("Eta 完整迁移包条目过多")
                val path = entry.name.trimEnd('/').also(::validateArchivePath)
                if (entry.isDirectory) {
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
            validateArchivePath(directory.path)
            if (directory.mode != null && directory.mode !in 0..511) throw NexoBackupException("Eta 完整迁移包目录权限无效")
            directory.path
        }
        if (declaredDirectories != directories) throw NexoBackupException("Eta 完整迁移包目录清单不一致")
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
        if ((declaredDirectories intersect declaredLinks).isNotEmpty() ||
            (declaredLinks intersect manifest.entries.map { it.path }.toSet()).isNotEmpty()) {
            throw NexoBackupException("Eta 完整迁移包元数据路径冲突")
        }
        val expectedSections = listOf("core", "runtime", "meeting", "meeting_artifacts", "conversation_extensions", "learning", "tasks", "a2a", "projects", "notifications", "mcp_skills", "settings", "secrets", "workspace")
        if (manifest.sections.map { it.name }.toSet() != expectedSections.toSet() || manifest.sections.size != expectedSections.size) {
            throw NexoBackupException("Eta 完整迁移包分区清单无效")
        }
        val expectedPaths = manifest.entries.mapTo(linkedSetOf()) { entry ->
            validateArchivePath(entry.path)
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
        return logicalBytes to ArchiveMetadata(privateEntries.size, privateEntries.sumOf { it.size }, manifest.encrypted)
    }

    private fun validateArchivePath(path: String) {
        if (path.isBlank() || path.startsWith('/') || '\\' in path || '\u0000' in path ||
            path.split('/').any { it.isBlank() || it == "." || it == ".." } ||
            (!(path.startsWith("data/databases/") || path.startsWith("data/shared_prefs/") ||
                path.startsWith("data/files/") || path.startsWith("data/no_backup/")) &&
                path !in setOf(ETA_JSON_ENTRY, MANIFEST_ENTRY))) {
            throw NexoBackupException("Eta 完整迁移包路径无效")
        }
    }
    private fun readLimited(input: InputStream, limit: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) throw NexoBackupException("Eta 备份逻辑数据超过 512 MiB 限制")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun isEncrypted(bytes: ByteArray) = bytes.size >= ETA_MAGIC.size && ETA_MAGIC.indices.all { bytes[it] == ETA_MAGIC[it] }

    private class EtaEncryptedInputStream(input: InputStream, password: String) : InputStream() {
        private val source = input
        private val key: ByteArray
        private val noncePrefix: ByteArray
        private var frame = 0
        private var current = ByteArray(0)
        private var offset = 0
        private var finalSeen = false
        private var ended = false

        init {
            check(source.readExact(ETA_MAGIC.size).contentEquals(ETA_MAGIC)) { "Eta 加密备份文件头无效" }
            val version = source.readInt()
            val iterations: Int
            val salt: ByteArray
            when (version) {
                1 -> { source.readUnsignedShort(); salt = source.readExact(16); check(source.readUnsignedByte() == 16); iterations = 180_000 }
                2 -> { iterations = source.readInt(); require(iterations in 1_000..1_000_000); val size = source.readUnsignedByte(); require(size in 8..64); salt = source.readExact(size) }
                else -> throw NexoBackupException("不支持的 Eta 加密备份版本")
            }
            noncePrefix = source.readExact(8)
            key = deriveKey(password, salt, iterations)
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (offset >= current.size) { if (ended) return -1; loadFrame(); if (ended) return -1 }
            val count = minOf(len, current.size - offset)
            current.copyInto(buffer, off, offset, offset + count)
            offset += count
            return count
        }
        override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255 }
        override fun close() { key.fill(0); current.fill(0); source.close() }

        private fun loadFrame() {
            val size = source.readInt()
            if (size == -1) { if (!finalSeen) throw NexoBackupException("Eta 加密备份缺少结束帧"); if (source.read() != -1) throw NexoBackupException("Eta 加密结束标记后存在额外数据"); ended = true; return }
            if (finalSeen || size <= 16 || size > 1024 * 1024 + 17) throw NexoBackupException("Eta 加密备份帧长度无效")
            val encrypted = source.readExact(size)
            val iv = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).put(noncePrefix).putInt(frame++).array()
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                val plain = cipher.doFinal(encrypted)
                val isFinal = plain.firstOrNull() == 1.toByte()
                if (isFinal && plain.size != 1) throw NexoBackupException("Eta 加密结束帧无效")
                current.fill(0); current = if (plain.isEmpty()) ByteArray(0) else plain.copyOfRange(1, plain.size); plain.fill(0)
                offset = 0; finalSeen = isFinal
            } catch (failure: NexoBackupException) { throw failure }
            catch (failure: Throwable) { throw NexoBackupException("备份密码错误或文件已损坏", failure) }
        }
    }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
    }
    private fun InputStream.readExact(size: Int): ByteArray { val result = ByteArray(size); var offset = 0; while (offset < size) { val count = read(result, offset, size - offset); if (count < 0) throw NexoBackupException("Eta 加密备份不完整"); offset += count }; return result }
    private fun InputStream.readInt(): Int = ByteBuffer.wrap(readExact(4)).order(ByteOrder.BIG_ENDIAN).int
    private fun InputStream.readUnsignedShort(): Int = ByteBuffer.wrap(readExact(2)).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xffff
    private fun InputStream.readUnsignedByte(): Int = readExact(1)[0].toInt() and 0xff
}


