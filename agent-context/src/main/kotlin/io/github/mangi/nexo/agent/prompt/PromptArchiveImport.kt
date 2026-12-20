package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.prompt.PromptImportCodec.MAX_ZIP_ENTRIES
import io.github.mangi.nexo.agent.prompt.PromptImportCodec.MAX_ZIP_ENTRY_BYTES
import io.github.mangi.nexo.agent.prompt.PromptImportCodec.MAX_ZIP_TOTAL_BYTES
import io.github.mangi.nexo.agent.prompt.PromptImportCodec.decodeUtf8
import io.github.mangi.nexo.agent.prompt.PromptImportCodec.fail
import io.github.mangi.nexo.agent.prompt.PromptImportCodec.importJson
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import java.util.zip.ZipException
import java.util.zip.ZipFile

internal object PromptArchiveImport {
    private const val MAX_COMPRESSION_RATIO = 200L
    private const val RATIO_CHECK_MIN_BYTES = 64L * 1024L
    internal fun importZip(bytes: ByteArray, baseName: String?, sourceHash: String): PromptImportPreview {
        val archive = File.createTempFile("nexo-prompt-import-", ".zip")
        try {
            archive.writeBytes(bytes)
            ZipFile(archive).use { zip ->
                val entries = Collections.list(zip.entries())
                if (entries.size > MAX_ZIP_ENTRIES) {
                    fail(PromptImportErrorCode.ZIP_TOO_MANY_ENTRIES, "ZIP 条目超过 64 个")
                }
                val seen = linkedMapOf<String, Boolean>()
                var totalBytes = 0L
                entries.forEach { entry ->
                    val normalized = validateZipPath(entry.name)
                    val key = normalized.lowercase()
                    if (seen.containsKey(key)) {
                        fail(PromptImportErrorCode.ZIP_DUPLICATE_ENTRY, "ZIP 包含重复条目：" + entry.name)
                    }
                    val isDirectory = entry.isDirectory
                    val segments = normalized.split('/')
                    val ancestors = (1 until segments.size).map {
                        segments.take(it).joinToString("/").lowercase()
                    }
                    if (ancestors.any { seen[it] == false }) {
                        fail(PromptImportErrorCode.ZIP_DUPLICATE_ENTRY, "ZIP 条目存在文件与目录冲突：" + entry.name)
                    }
                    if (!isDirectory && seen.keys.any { it.startsWith(key + "/") }) {
                        fail(PromptImportErrorCode.ZIP_DUPLICATE_ENTRY, "ZIP 条目存在文件与目录冲突：" + entry.name)
                    }
                    seen[key] = isDirectory
                    if (!isDirectory) {
                        if (entry.size < 0) fail(PromptImportErrorCode.ZIP_INVALID, "ZIP 条目大小无效：" + entry.name)
                        if (entry.size > MAX_ZIP_ENTRY_BYTES) {
                            fail(PromptImportErrorCode.ZIP_ENTRY_TOO_LARGE, "ZIP 单条目超过 4 MiB：" + entry.name)
                        }
                        if (entry.size > RATIO_CHECK_MIN_BYTES) {
                            val compressed = entry.compressedSize
                            if (compressed <= 0 || entry.size > compressed * MAX_COMPRESSION_RATIO) {
                                fail(PromptImportErrorCode.ZIP_COMPRESSION_RATIO, "ZIP 条目压缩比异常：" + entry.name)
                            }
                        }
                        totalBytes += entry.size
                        if (totalBytes > MAX_ZIP_TOTAL_BYTES) {
                            fail(PromptImportErrorCode.ZIP_TOTAL_TOO_LARGE, "ZIP 解压内容超过 8 MiB")
                        }
                    }
                }
                PromptModulePackCodec.tryImportMultiPresetZip(
                    zip = zip,
                    entries = entries,
                    baseName = baseName,
                    sourceHash = sourceHash,
                    sourceBytes = bytes.size,
                    readEntry = ::readZipEntry,
                )?.let { return it }
                val presetEntries = entries.filter { entry ->
                    !entry.isDirectory && entry.name.substringAfterLast('/').equals("preset.json", ignoreCase = true)
                }
                when (presetEntries.size) {
                    0 -> fail(PromptImportErrorCode.ZIP_PRESET_MISSING, "ZIP 中没有 preset.json")
                    1 -> Unit
                    else -> fail(PromptImportErrorCode.ZIP_PRESET_MULTIPLE, "ZIP 中包含多个 preset.json")
                }
                val preset = presetEntries.single()
                val presetBytes = readZipEntry(zip, preset, preset.size)
                val text = decodeUtf8(presetBytes)
                val preview = importJson(text, baseName, sourceHash, bytes.size)
                if (preview.format != PromptImportFormat.PRO_PRESET) {
                    fail(PromptImportErrorCode.UNSUPPORTED_FORMAT, "ZIP 内 preset.json 不是小 PRO schema=2 预设")
                }
                val extraNotices = mutableListOf(
                    PromptImportNotice(PromptImportNoticeKind.CONVERSION, "已从 ZIP 条目 " + preset.name + " 读取 preset.json。"),
                )
                val unused = entries.count { !it.isDirectory } - 1
                if (unused > 0) {
                    extraNotices += PromptImportNotice(PromptImportNoticeKind.IGNORED, "ZIP 内另有 " + unused + " 个文件未使用。")
                }
                return preview.copy(notices = preview.notices + extraNotices)
            }
        } catch (failure: PromptImportException) {
            throw failure
        } catch (failure: ZipException) {
            fail(PromptImportErrorCode.ZIP_INVALID, "ZIP 格式无效或已损坏", failure)
        } catch (failure: Exception) {
            fail(PromptImportErrorCode.ZIP_INVALID, "无法读取 ZIP：" + (failure.message ?: "未知错误"), failure)
        } finally {
            archive.delete()
        }
    }

    private fun readZipEntry(zip: ZipFile, entry: java.util.zip.ZipEntry, declared: Long): ByteArray {
        val output = ByteArrayOutputStream(minOf(declared, 64L * 1024L).toInt())
        zip.getInputStream(entry).use { input ->
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > declared || total > MAX_ZIP_ENTRY_BYTES) {
                    fail(PromptImportErrorCode.ZIP_ENTRY_TOO_LARGE, "ZIP 条目实际解压大小超过限制：" + entry.name)
                }
                output.write(buffer, 0, count)
            }
            if (total != declared) fail(PromptImportErrorCode.ZIP_INVALID, "ZIP 条目大小与声明不一致：" + entry.name)
        }
        return output.toByteArray()
    }

    private fun validateZipPath(name: String): String {
        if (name.isBlank() || name.startsWith("/") || name.contains('\\') || name.contains('\u0000')) {
            fail(PromptImportErrorCode.ZIP_UNSAFE_PATH, "ZIP 条目路径不安全：" + name)
        }
        val normalized = name.removeSuffix("/")
        val segments = normalized.split('/')
        if (segments.isEmpty() || segments.any { it.isBlank() || it == "." || it == ".." || it.any { ch -> ch.code < 0x20 } }) {
            fail(PromptImportErrorCode.ZIP_UNSAFE_PATH, "ZIP 条目路径不安全：" + name)
        }
        if (segments.first().contains(':') || segments.first().startsWith("~")) {
            fail(PromptImportErrorCode.ZIP_UNSAFE_PATH, "ZIP 条目路径不安全：" + name)
        }
        return normalized
    }
}
