package io.github.mangi.nexo.agent.roleplay

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

data class CharacterBookDraft(
    val name: String = "",
    val scanDepth: Int? = null,
    val recursiveScanning: Boolean? = null,
    val tokenBudget: Int? = null,
    val entries: List<CharacterBookEntryDraft> = emptyList(),
    val raw: JsonObject = JsonObject(emptyMap()),
)

data class CharacterBookEntryDraft(
    val name: String = "",
    val content: String = "",
    val keys: List<String> = emptyList(),
    val secondaryKeys: List<String> = emptyList(),
    val enabled: Boolean = true,
    val constant: Boolean = false,
    val selective: Boolean = false,
    val position: String = "after_char",
    val depth: Int = 4,
    val role: String = "system",
    val insertionOrder: Int = 0,
    val caseSensitive: Boolean = false,
    val matchWholeWords: Boolean = false,
    val selectiveLogic: Int = 0,
    val probability: Int = 100,
    val raw: JsonObject = JsonObject(emptyMap()),
)

object CharacterWorldbookDraftCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun read(card: CharacterCard): CharacterBookDraft =
        card.characterBook?.let(::readBookObject) ?: CharacterBookDraft()

    fun decodeLorebookBytes(bytes: ByteArray): CharacterBookDraft {
        if (bytes.size > CharacterCardCodec.MAX_CARD_BYTES) {
            throw CharacterCardException("CARD_TOO_LARGE", "世界书文件超过 16 MiB 限制")
        }
        val source = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (failure: CharacterCodingException) {
            throw CharacterCardException("CARD_INVALID_UTF8", "世界书文件必须使用 UTF-8 编码", failure)
        }
        return decodeLorebookJson(source)
    }

    fun decodeLorebookJson(source: String): CharacterBookDraft {
        val element = try {
            json.parseToJsonElement(source.removePrefix("\uFEFF"))
        } catch (failure: IllegalArgumentException) {
            throw CharacterCardException("CARD_INVALID_JSON", "世界书 JSON 格式无效", failure)
        }
        val bookObject: JsonObject = when (element) {
            is JsonArray -> JsonObject(mapOf("entries" to element))
            is JsonObject -> {
                val dataBook = (element["data"] as? JsonObject)?.get("character_book") as? JsonObject
                val topBook = element["character_book"] as? JsonObject
                when {
                    dataBook != null -> dataBook
                    topBook != null -> topBook
                    element["entries"] is JsonArray || element["entries"] is JsonObject -> element
                    else -> throw CharacterCardException("CARD_INVALID_DATA", "未找到有效的世界书 entries 数据")
                }
            }
            else -> throw CharacterCardException("CARD_INVALID_JSON", "世界书必须是 JSON 对象或条目数组")
        }
        val draft = readBookObject(bookObject)
        if (draft.entries.isEmpty()) {
            throw CharacterCardException("CARD_INVALID_DATA", "世界书中没有可导入的条目")
        }
        return draft
    }

    fun mergeIntoCard(card: CharacterCard, imported: CharacterBookDraft): CharacterCard {
        val current = read(card)
        val mergedEntries = current.entries + imported.entries.mapIndexed { offset, entry ->
            entry.copy(insertionOrder = entry.insertionOrder.takeIf { it > 0 } ?: (current.entries.size + offset))
        }
        val merged = current.copy(
            name = current.name.ifBlank { imported.name },
            scanDepth = current.scanDepth ?: imported.scanDepth,
            recursiveScanning = current.recursiveScanning ?: imported.recursiveScanning,
            tokenBudget = current.tokenBudget ?: imported.tokenBudget,
            entries = mergedEntries,
        )
        return write(card, merged)
    }

    private fun readBookObject(book: JsonObject): CharacterBookDraft = CharacterBookDraft(
        name = book.text("name"),
        scanDepth = (book["scan_depth"] as? JsonPrimitive)?.intOrNull,
        recursiveScanning = (book["recursive_scanning"] as? JsonPrimitive)?.booleanOrNull,
        tokenBudget = (book["token_budget"] as? JsonPrimitive)?.intOrNull,
        entries = CharacterWorldbookSupport.rawEntries(book).mapIndexed { index, entry ->
            readEntry(index, entry)
        },
        raw = book,
    )

    private fun readEntry(index: Int, entry: JsonObject): CharacterBookEntryDraft {
        val extensions = entry["extensions"] as? JsonObject ?: JsonObject(emptyMap())
        val extPos = (extensions["position"] as? JsonPrimitive)?.intOrNull
        val rawPosInt = (entry["position"] as? JsonPrimitive)?.intOrNull
        val position = when (extPos ?: rawPosInt) {
            0 -> "before_char"
            1 -> "after_char"
            4 -> "at_depth"
            else -> entry.text("position").ifEmpty { "after_char" }
        }
        val depth = ((extensions["depth"] as? JsonPrimitive)?.intOrNull
            ?: (entry["depth"] as? JsonPrimitive)?.intOrNull
            ?: 4).coerceAtLeast(0)
        val roleElement = extensions["role"] ?: entry["role"]
        val role = when ((roleElement as? JsonPrimitive)?.intOrNull) {
            1 -> "user"
            2 -> "assistant"
            0 -> "system"
            else -> (roleElement as? JsonPrimitive)?.content?.lowercase()
                ?.takeIf { it in setOf("system", "user", "assistant") } ?: "system"
        }
        val enabled = (entry["enabled"] as? JsonPrimitive)?.booleanOrNull
            ?: (entry["disable"] as? JsonPrimitive)?.booleanOrNull?.not()
            ?: true
        val keys = entry.strings("keys").ifEmpty { entry.strings("key") }
        val secondaryKeys = entry.strings("secondary_keys").ifEmpty { entry.strings("keysecondary") }
        val caseSensitive = (entry["case_sensitive"] as? JsonPrimitive)?.booleanOrNull
            ?: (entry["caseSensitive"] as? JsonPrimitive)?.booleanOrNull
            ?: (extensions["case_sensitive"] as? JsonPrimitive)?.booleanOrNull
            ?: (extensions["caseSensitive"] as? JsonPrimitive)?.booleanOrNull
            ?: false
        val matchWholeWords = (entry["match_whole_words"] as? JsonPrimitive)?.booleanOrNull
            ?: (entry["matchWholeWords"] as? JsonPrimitive)?.booleanOrNull
            ?: (extensions["match_whole_words"] as? JsonPrimitive)?.booleanOrNull
            ?: (extensions["matchWholeWords"] as? JsonPrimitive)?.booleanOrNull
            ?: false
        val selectiveLogic = (extensions["selectiveLogic"] as? JsonPrimitive)?.intOrNull
            ?: (entry["selectiveLogic"] as? JsonPrimitive)?.intOrNull
            ?: 0
        val probability = ((extensions["probability"] as? JsonPrimitive)?.doubleOrNull
            ?: (entry["probability"] as? JsonPrimitive)?.doubleOrNull
            ?: 100.0).toInt().coerceIn(0, 100)
        return CharacterBookEntryDraft(
            name = entry.text("name").ifEmpty { entry.text("comment") },
            content = entry.text("content"),
            keys = keys,
            secondaryKeys = secondaryKeys,
            enabled = enabled,
            constant = (entry["constant"] as? JsonPrimitive)?.booleanOrNull ?: false,
            selective = (entry["selective"] as? JsonPrimitive)?.booleanOrNull ?: false,
            position = position,
            depth = depth,
            role = role,
            insertionOrder = (entry["insertion_order"] as? JsonPrimitive)?.intOrNull
                ?: (entry["order"] as? JsonPrimitive)?.intOrNull
                ?: index,
            caseSensitive = caseSensitive,
            matchWholeWords = matchWholeWords,
            selectiveLogic = selectiveLogic.coerceIn(0, 3),
            probability = probability,
            raw = entry,
        )
    }

    fun write(card: CharacterCard, draft: CharacterBookDraft): CharacterCard {
        require(draft.scanDepth == null || draft.scanDepth >= 0) { "扫描深度不能为负数" }
        require(draft.tokenBudget == null || draft.tokenBudget >= 0) { "世界书预算不能为负数" }
        val book = draft.raw.toMutableMap().apply {
            if (draft.name != draft.raw.text("name")) put("name", JsonPrimitive(draft.name))
            if (draft.scanDepth != (draft.raw["scan_depth"] as? JsonPrimitive)?.intOrNull) {
                if (draft.scanDepth == null) remove("scan_depth") else put("scan_depth", JsonPrimitive(draft.scanDepth))
            }
            if (draft.tokenBudget != (draft.raw["token_budget"] as? JsonPrimitive)?.intOrNull) {
                if (draft.tokenBudget == null) remove("token_budget") else put("token_budget", JsonPrimitive(draft.tokenBudget))
            }
            if (draft.recursiveScanning != (draft.raw["recursive_scanning"] as? JsonPrimitive)?.booleanOrNull) {
                if (draft.recursiveScanning == null) remove("recursive_scanning") else put("recursive_scanning", JsonPrimitive(draft.recursiveScanning))
            }
            if (draft.raw.isEmpty()) put("extensions", JsonObject(emptyMap()))
            if (draft.raw.isEmpty() || draft.raw.containsKey("entries") || draft.entries.isNotEmpty()) {
                put("entries", JsonArray(draft.entries.mapIndexed { idx, entry -> writeEntry(idx, entry) }))
            }
        }
        return CharacterCard(JsonObject(card.raw.toMutableMap().apply {
            put("data", JsonObject(card.data.toMutableMap().apply { put("character_book", JsonObject(book)) }))
        }))
    }

    private fun writeEntry(index: Int, entry: CharacterBookEntryDraft): JsonObject {
        require(entry.position in setOf("before_char", "after_char", "at_depth") || entry.position == entry.raw.text("position")) {
            "不支持的世界书插入位置"
        }
        val original = if (entry.raw.isEmpty()) null else readEntry(index, entry.raw)
        return JsonObject(entry.raw.toMutableMap().apply {
            val fresh = entry.raw.isEmpty()
            if (original == null || entry.name != original.name) {
                put("name", JsonPrimitive(entry.name))
                if (containsKey("comment")) put("comment", JsonPrimitive(entry.name))
            }
            if (fresh || original == null || entry.content != original.content) {
                put("content", JsonPrimitive(entry.content))
            }
            if (fresh || original == null || entry.keys != original.keys || !containsKey("keys")) {
                put("keys", JsonArray(entry.keys.map(::JsonPrimitive)))
            }
            if (original == null || entry.secondaryKeys != original.secondaryKeys || (entry.secondaryKeys.isNotEmpty() && !containsKey("secondary_keys"))) {
                put("secondary_keys", JsonArray(entry.secondaryKeys.map(::JsonPrimitive)))
            }
            if (fresh || original == null || entry.enabled != original.enabled || !containsKey("enabled")) {
                put("enabled", JsonPrimitive(entry.enabled))
                if (containsKey("disable")) put("disable", JsonPrimitive(!entry.enabled))
            }
            if (original == null || entry.constant != original.constant) {
                put("constant", JsonPrimitive(entry.constant))
            }
            if (original == null || entry.selective != original.selective) {
                put("selective", JsonPrimitive(entry.selective))
            }
            if (fresh || original == null || entry.insertionOrder != original.insertionOrder) {
                put("insertion_order", JsonPrimitive(entry.insertionOrder))
            }
            if (original != null && entry.caseSensitive != original.caseSensitive || (fresh && entry.caseSensitive)) {
                put("case_sensitive", JsonPrimitive(entry.caseSensitive))
            }
            val extensions = (get("extensions") as? JsonObject)?.toMutableMap() ?: mutableMapOf()
            if (fresh || original == null || entry.position != original.position) {
                put("position", JsonPrimitive(entry.position))
                val posCode = when (entry.position) {
                    "before_char" -> 0
                    "at_depth" -> 4
                    else -> 1
                }
                if (extensions.containsKey("position") || entry.position == "at_depth") {
                    extensions["position"] = JsonPrimitive(posCode)
                }
            }
            if (entry.position == "at_depth" && (fresh || original == null || entry.depth != original.depth || entry.role != original.role)) {
                extensions["depth"] = JsonPrimitive(entry.depth.coerceAtLeast(0))
                extensions["role"] = JsonPrimitive(
                    when (entry.role) {
                        "user" -> 1
                        "assistant" -> 2
                        else -> 0
                    },
                )
            }
            if (original != null && entry.matchWholeWords != original.matchWholeWords || (fresh && entry.matchWholeWords)) {
                extensions["match_whole_words"] = JsonPrimitive(entry.matchWholeWords)
            }
            if (original != null && entry.selectiveLogic != original.selectiveLogic || (fresh && entry.selectiveLogic != 0)) {
                extensions["selectiveLogic"] = JsonPrimitive(entry.selectiveLogic.coerceIn(0, 3))
            }
            if (original != null && entry.probability != original.probability || (fresh && entry.probability < 100)) {
                extensions["probability"] = JsonPrimitive(entry.probability.coerceIn(0, 100))
                extensions["useProbability"] = JsonPrimitive(true)
            }
            if (fresh || containsKey("extensions") || extensions.isNotEmpty()) {
                put("extensions", JsonObject(extensions))
            }
        })
    }
}
