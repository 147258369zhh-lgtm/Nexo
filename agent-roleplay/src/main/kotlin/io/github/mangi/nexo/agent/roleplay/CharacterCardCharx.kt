package io.github.mangi.nexo.agent.roleplay

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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
    private const val MAX_UNCOMPRESSED_BYTES = 32L * 1024 * 1024
    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")

    fun isZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()

    fun read(bytes: ByteArray): CharxImportResult {
        if (!isZip(bytes)) {
            throw CharacterCardException("CARD_INVALID_DATA", "不是有效的 CHARX 压缩文件")
        }
        val entries = linkedMapOf<String, ByteArray>()
        var totalBytes = 0L
        var count = 0
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    count++
                    if (count > MAX_ENTRIES) {
                        throw CharacterCardException("CARD_TOO_LARGE", "CHARX 文件条目数量超过安全限制")
                    }
                    val normalizedName = normalizeEntryPath(entry.name)
                    if (!entry.isDirectory && normalizedName != null) {
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        val out = ByteArrayOutputStream()
                        while (true) {
                            val read = zis.read(buffer)
                            if (read < 0) break
                            totalBytes += read
                            if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                                throw CharacterCardException("CARD_TOO_LARGE", "CHARX 解压内容超过 32 MiB 安全限制")
                            }
                            out.write(buffer, 0, read)
                        }
                        entries[normalizedName] = out.toByteArray()
                    }
                    zis.closeEntry()
                }
            }
        } catch (failure: CharacterCardException) {
            throw failure
        } catch (failure: Exception) {
            throw CharacterCardException("CARD_INVALID_DATA", "CHARX 文件已损坏或无法解压", failure)
        }

        val cardBytes = entries.entries.firstOrNull { it.key.equals("card.json", ignoreCase = true) }?.value
            ?: throw CharacterCardException("CARD_INVALID_DATA", "CHARX 文件缺少 card.json")
        val card = CharacterCardCodec.decodeBytes(cardBytes)
        val avatar = resolveAvatar(card, entries)
        return CharxImportResult(card = card, avatarBytes = avatar)
    }

    private fun resolveAvatar(card: CharacterCard, entries: Map<String, ByteArray>): ByteArray? {
        val assets = (card.data["assets"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val preferredAssets = assets.filter { it.text("type").equals("icon", ignoreCase = true) }
            .sortedByDescending { it.text("name").equals("main", ignoreCase = true) }
        for (asset in preferredAssets) {
            val uri = asset.text("uri")
            val candidatePath = uri
                .removePrefix("embeded://")
                .removePrefix("embedded://")
                .removePrefix("./")
                .removePrefix("/")
            if (candidatePath.isNotBlank()) {
                val matched = entries.entries.firstOrNull { it.key.equals(candidatePath, ignoreCase = true) }?.value
                if (matched != null) return matched
            }
        }
        val iconEntry = entries.entries.firstOrNull { (path, _) ->
            path.lowercase().startsWith("assets/icon/") && hasImageExtension(path)
        }?.value
        if (iconEntry != null) return iconEntry
        return entries.entries.firstOrNull { (path, _) -> hasImageExtension(path) }?.value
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
