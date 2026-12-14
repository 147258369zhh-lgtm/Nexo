package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.kernel.api.PluginSecurityAuditReport
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

internal data class NexoAppInspectReport(
    val ok: Boolean,
    val pluginId: String,
    val name: String,
    val version: String,
    val appType: String,
    val permissions: List<String>,
    val fileCount: Int,
    val totalBytes: Long,
    val hasDataExport: Boolean,
    val warnings: List<String>,
    val errors: List<String>,
    val allowedDomains: List<String> = emptyList(),
    val auditReport: PluginSecurityAuditReport? = null,
)

/**
 * Exports and inspects `.nexusapp` distribution packages:
 * - Includes `plugin.json` and synchronized `manifest.json`
 * - Includes `permissions.json` & SHA-256 `integrity.json`
 * - Strips any secret-looking keys if non-secret `data_export.json` is attached
 */
internal object NexusAppPackager {
    private val SECRET_KEY_PATTERN = Regex("""(?i)(token|secret|password|passwd|apikey|api_key|cookie|credential|auth)""")
    private val META_FILES = setOf("manifest.json", "permissions.json", "integrity.json", "data_export.json")

    fun exportToZip(
        record: Plugin2Record,
        output: OutputStream,
        includeDataJson: String? = null,
    ): Long {
        val rootDir = File(record.installDir).canonicalFile
        require(rootDir.isDirectory) { "应用安装目录不存在：${record.installDir}" }

        val integrityFiles = JSONObject()
        var archiveBytes = 0L
        val countedOutput = object : FilterOutputStream(output) {
            override fun write(value: Int) {
                output.write(value)
                archiveBytes++
            }

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                output.write(bytes, offset, length)
                archiveBytes += length
            }
        }
        ZipOutputStream(BufferedOutputStream(countedOutput)).use { zos ->
            rootDir.walkTopDown()
                .filter { it.isFile }
                .sortedBy { it.relativeTo(rootDir).invariantSeparatorsPath }
                .forEach { file ->
                    val rel = file.relativeTo(rootDir).invariantSeparatorsPath
                    if (rel in META_FILES) return@forEach
                    val bytes = file.readBytes()
                    integrityFiles.put(rel, sha256Hex(bytes))
                    zos.putNextEntry(ZipEntry(rel))
                    zos.write(bytes)
                    zos.closeEntry()
                }

            // Write normalized manifest.json mirror alongside plugin.json
            val pluginJsonFile = File(rootDir, "plugin.json")
            if (pluginJsonFile.isFile) {
                val manifestBytes = pluginJsonFile.readBytes()
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(manifestBytes)
                zos.closeEntry()
            }

            // Write permissions summary
            val permsObj = JSONObject()
                .put("id", record.id)
                .put("version", record.version)
                .put("appType", record.manifest.appType)
                .put("permissions", JSONArray(record.manifest.miniApp?.permissions.orEmpty()))
            val permBytes = permsObj.toString(2).toByteArray(Charsets.UTF_8)
            zos.putNextEntry(ZipEntry("permissions.json"))
            zos.write(permBytes)
            zos.closeEntry()

            // Optional stripped data export (never secrets)
            if (!includeDataJson.isNullOrBlank()) {
                val cleanData = stripSecretsFromJson(includeDataJson)
                val dataBytes = cleanData.toByteArray(Charsets.UTF_8)
                integrityFiles.put("data_export.json", sha256Hex(dataBytes))
                zos.putNextEntry(ZipEntry("data_export.json"))
                zos.write(dataBytes)
                zos.closeEntry()
            }

            val integrity = JSONObject()
                .put("format", "nexusapp/1")
                .put("pluginId", record.id)
                .put("version", record.version)
                .put("exportedAt", System.currentTimeMillis())
                .put("files", integrityFiles)
            val integrityBytes = integrity.toString(2).toByteArray(Charsets.UTF_8)
            zos.putNextEntry(ZipEntry("integrity.json"))
            zos.write(integrityBytes)
            zos.closeEntry()
        }
        return archiveBytes
    }

    fun inspectZip(input: InputStream, tempParent: File): NexoAppInspectReport {
        tempParent.mkdirs()
        val tmpDir = Files.createTempDirectory(tempParent.toPath(), "nexusapp_inspect_").toFile()
        return try {
            var fileCount = 0
            var totalBytes = 0L
            val destCanonical = tmpDir.canonicalFile
            ZipInputStream(BufferedInputStream(input)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    fileCount++
                    require(fileCount <= 800) { "压缩包文件数量超出上限" }
                    val out = File(tmpDir, entry.name).canonicalFile
                    require(out.path.startsWith(destCanonical.path + File.separator)) {
                        "检测到非法路径穿越：${entry.name}"
                    }
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { fos ->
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
            val root = locatePackageRoot(tmpDir)
                ?: return NexoAppInspectReport(
                    ok = false,
                    pluginId = "",
                    name = "",
                    version = "",
                    appType = "unknown",
                    permissions = emptyList(),
                    fileCount = fileCount,
                    totalBytes = totalBytes,
                    hasDataExport = false,
                    warnings = emptyList(),
                    errors = listOf("压缩包内未找到 plugin.json 或 manifest.json"),
                )
            normalizeManifestRoot(root)
            val report = Plugin2Validator.validateDirectory(root)
            val m = report.manifest
            val audit = Plugin2SecurityAuditor.auditDirectory(root, sourceKind = "nexusapp", manifestOverride = m)
            NexoAppInspectReport(
                ok = report.ok && m != null,
                pluginId = m?.id.orEmpty(),
                name = m?.name?.resolve().orEmpty(),
                version = m?.version.orEmpty(),
                appType = m?.appType ?: "tool",
                permissions = m?.miniApp?.permissions.orEmpty(),
                fileCount = fileCount,
                totalBytes = totalBytes,
                hasDataExport = File(root, "data_export.json").isFile,
                warnings = report.warnings,
                errors = report.errors,
                allowedDomains = m?.network?.allowedDomains.orEmpty(),
                auditReport = audit,
            )
        } catch (t: Throwable) {
            NexoAppInspectReport(
                ok = false,
                pluginId = "",
                name = "",
                version = "",
                appType = "unknown",
                permissions = emptyList(),
                fileCount = 0,
                totalBytes = 0L,
                hasDataExport = false,
                warnings = emptyList(),
                errors = listOf(t.message ?: "安装包解析失败"),
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    fun readDataExportFromZip(zipFile: File): String? {
        if (!zipFile.isFile) return null
        return runCatching {
            FileInputStream(zipFile).use { fis ->
                ZipInputStream(BufferedInputStream(fis)).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val name = entry.name.substringAfterLast('/')
                        if (!entry.isDirectory && entry.name == "data_export.json" || name == "data_export.json") {
                            if (entry.name.count { it == '/' } <= 1) {
                                return@runCatching zis.readBytes().toString(Charsets.UTF_8)
                            }
                        }
                        zis.closeEntry()
                    }
                    null
                }
            }
        }.getOrNull()
    }

    internal fun locatePackageRoot(extracted: File): File? {
        if (File(extracted, "plugin.json").isFile || File(extracted, "manifest.json").isFile) return extracted
        val children = extracted.listFiles()?.filter { it.isDirectory }.orEmpty()
        if (children.size == 1 && (File(children[0], "plugin.json").isFile || File(children[0], "manifest.json").isFile)) {
            return children[0]
        }
        return null
    }

    internal fun normalizeManifestRoot(root: File) {
        val pluginJson = File(root, "plugin.json")
        val manifestJson = File(root, "manifest.json")
        if (!pluginJson.isFile && manifestJson.isFile) {
            manifestJson.copyTo(pluginJson, overwrite = false)
        }
    }

    internal fun stripSecretsFromJson(rawJson: String): String = runCatching {
        val root = JSONObject(rawJson)
        val kv = root.optJSONObject("kv")
        if (kv != null) {
            val cleaned = JSONObject()
            val keys = kv.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (!isSecretKeyName(k)) cleaned.put(k, kv.get(k))
            }
            root.put("kv", cleaned)
        }
        root.toString(2)
    }.getOrElse { "{}" }

    fun isSecretKeyName(key: String): Boolean = SECRET_KEY_PATTERN.containsMatchIn(key)

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
