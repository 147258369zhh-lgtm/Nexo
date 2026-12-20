package io.github.mangi.nexo.agent.roleplay

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

internal data class CharxImportResult(
    val card: CharacterCard,
    val avatarBytes: ByteArray?,
)

/**
 * CCv3 `.charx`（ZIP 容器）导入解析器：
 * 安全读取 `card.json` 与内嵌主头像，拒绝路径穿越与 ZIP 炸弹。
 */
internal object CharacterCardCharx {
    private const val MAX_ENTRIES = 512
    private const val MAX_UNCOMPRESSED_BYTES = 128L * 1024 * 1024
    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")

    fun isZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()

    fun read(bytes: ByteArray): CharxImportResult {
        val root = File(System.getProperty("java.io.tmpdir"))
        return read(ByteArrayInputStream(bytes), root)
    }

    fun read(input: InputStream, stagingRoot: File): CharxImportResult {
        val staging = kotlin.io.path.createTempDirectory(stagingRoot.toPath(), "charx-").toFile()
        try {
            val entries = linkedMapOf<String, File>()
            var totalBytes = 0L
            var count = 0
            try {
                ZipInputStream(input).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        count++
                        if (count > MAX_ENTRIES) {
                            throw CharacterCardException("CARD_TOO_LARGE", "CHARX 文件条目数量超过安全限制")
                        }
                        val name = normalizeEntryPath(entry.name)
                        val destination = File(staging, count.toString())
                        val output = if (!entry.isDirectory && name != null) destination.outputStream() else null
                        try {
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                val read = zip.read(buffer)
                                if (read < 0) break
                                totalBytes += read
                                if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                                    throw CharacterCardException("CARD_TOO_LARGE", "CHARX 解压内容超过安全限制")
                                }
                                output?.write(buffer, 0, read)
                            }
                        } finally {
                            output?.close()
                        }
                        if (output != null && name != null) entries.put(name, destination)?.delete()
                        zip.closeEntry()
                    }
                }
            } catch (failure: CharacterCardException) {
                throw failure
            } catch (failure: Exception) {
                throw CharacterCardException("CARD_INVALID_DATA", "CHARX 文件已损坏或无法解压", failure)
            }
            val cardFile = entries.entries.firstOrNull { it.key.equals("card.json", ignoreCase = true) }?.value
                ?: throw CharacterCardException("CARD_INVALID_DATA", "CHARX 文件缺少 card.json")
            if (cardFile.length() > CharacterCardCodec.MAX_CARD_BYTES) {
                throw CharacterCardException("CARD_TOO_LARGE", "角色卡超过安全限制")
            }
            val card = CharacterCardCodec.decodeBytes(cardFile.readBytes())
            val avatarFile = resolveAvatar(card, entries)
            if (avatarFile != null && avatarFile.length() > CharacterCardPng.MAX_FILE_BYTES) {
                throw CharacterCardException("CARD_TOO_LARGE", "角色头像超过安全限制")
            }
            return CharxImportResult(card, avatarFile?.readBytes())
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun resolveAvatar(card: CharacterCard, entries: Map<String, File>): File? {
        val assets = (card.data["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val preferredAssets = assets.filter { it.text("type").equals("icon", ignoreCase = true) }
            .sortedByDescending { it.text("name").equals("main", ignoreCase = true) }
        for (asset in preferredAssets) {
            val candidatePath = asset.text("uri")
                .removePrefix("embeded://")
                .removePrefix("embedded://")
                .removePrefix("./")
                .removePrefix("/")
            if (candidatePath.isNotBlank()) {
                val matched = entries.entries.firstOrNull { it.key.equals(candidatePath, ignoreCase = true) }?.value
                if (matched != null) return matched
            }
        }
        return entries.entries.firstOrNull { (path, _) ->
            path.lowercase().startsWith("assets/icon/") && hasImageExtension(path)
        }?.value ?: entries.entries.firstOrNull { (path, _) -> hasImageExtension(path) }?.value
    }

    private fun hasImageExtension(path: String): Boolean {
        val ext = path.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    private fun normalizeEntryPath(raw: String): String? {
        val cleaned = raw.replace('\\', '/').trimStart('/')
        if (cleaned.isEmpty()) return null
        val segments = cleaned.split('/')
        if (segments.any { it == ".." || it.isEmpty() }) return null
        return segments.joinToString("/")
    }
}
