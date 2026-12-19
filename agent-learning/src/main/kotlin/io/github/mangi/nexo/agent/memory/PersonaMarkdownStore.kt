package io.github.mangi.nexo.agent.memory

import android.content.Context
import android.content.SharedPreferences
import io.github.zhh_lgtm.nexo.memory.PersonaMarkdownDocument
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

data class PersonaMarkdownSnapshot(
    val document: PersonaMarkdownDocument,
    val markdown: String,
    val revision: String,
    val path: String,
    val lastModifiedMs: Long,
)

/**
 * Layer 1 auditable `filesDir/memory/PERSONA.md` store with atomic write, SHA-256 revision,
 * seamless one-time migration from legacy `nexo_memory_persona` prefs, and backward mirror.
 */
object PersonaMarkdownStore {
    private const val PREFS_NAME = "nexo_memory_persona"
    private const val KEY_PROFILE_JSON = "profile_json"
    private const val KEY_DEFAULT_STYLE = "default_style"
    private const val DIR_MEMORY = "memory"

    private val lock = Any()

    fun personaFile(context: Context): File =
        File(File(context.applicationContext.filesDir, DIR_MEMORY), PersonaMarkdownDocument.FILE_NAME)

    fun readSnapshot(context: Context): PersonaMarkdownSnapshot = synchronized(lock) {
        val file = personaFile(context)
        val missing = Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        if (!missing) {
            val raw = try {
                readBounded(file)
            } catch (failure: IOException) {
                android.util.Log.w("PersonaStore", "Could not read persona: ${failure.javaClass.simpleName}")
                null
            }
            val parsed = raw?.let(PersonaMarkdownDocument::parse)
            if (raw != null && parsed != null) {
                return@synchronized PersonaMarkdownSnapshot(
                    document = parsed,
                    markdown = raw,
                    revision = sha256(raw),
                    path = file.absolutePath,
                    lastModifiedMs = file.lastModified(),
                )
            }
        }
        val legacyDoc = readLegacyDocument(context)
        val rendered = PersonaMarkdownDocument.render(legacyDoc)
        // An unreadable document is not a first run. Never replace it during a read.
        if (missing && !legacyDoc.isDefault) {
            try {
                atomicWrite(file, rendered)
            } catch (failure: IOException) {
                android.util.Log.w("PersonaStore", "Could not migrate persona: ${failure.javaClass.simpleName}")
            }
        }
        PersonaMarkdownSnapshot(
            document = legacyDoc,
            markdown = rendered,
            revision = sha256(rendered),
            path = file.absolutePath,
            lastModifiedMs = if (file.isFile) file.lastModified() else 0L,
        )
    }

    internal fun readDocument(context: Context): PersonaMarkdownDocument = readSnapshot(context).document

    internal fun writeDocument(
        context: Context,
        document: PersonaMarkdownDocument,
        compiledPrompt: String,
    ): Boolean = synchronized(lock) {
        if (PersonaMarkdownDocument.validate(document) != null) return@synchronized false
        val markdown = PersonaMarkdownDocument.render(document)
        val file = personaFile(context)
        val written = runCatching { atomicWrite(file, markdown) }.isSuccess
        if (!written) return@synchronized false
        mirrorToLegacyPrefs(context, document, compiledPrompt)
        true
    }

    internal fun writeRawMarkdown(
        context: Context,
        markdown: String,
        compilePrompt: (PersonaMarkdownDocument) -> String,
    ): Result<PersonaMarkdownSnapshot> = synchronized(lock) {
        val parsed = PersonaMarkdownDocument.parse(markdown)
            ?: return@synchronized Result.failure(IllegalArgumentException("PERSONA.md 格式无效或包含敏感、越权内容"))
        val compiled = compilePrompt(parsed)
        if (!PersonaMarkdownDocument.isSafeText(compiled, NexoMemoryWorkspace.MAX_COMPILED_PERSONA_CHARS)) {
            return@synchronized Result.failure(IllegalArgumentException("编译后的人格提示词超出长度限制或含非法内容"))
        }
        val canonical = PersonaMarkdownDocument.render(parsed)
        val file = personaFile(context)
        val writeResult = runCatching { atomicWrite(file, canonical) }
        if (writeResult.isFailure) {
            return@synchronized Result.failure(writeResult.exceptionOrNull() ?: IllegalStateException("写入 PERSONA.md 失败"))
        }
        mirrorToLegacyPrefs(context, parsed, compiled)
        Result.success(
            PersonaMarkdownSnapshot(
                document = parsed,
                markdown = canonical,
                revision = sha256(canonical),
                path = file.absolutePath,
                lastModifiedMs = file.lastModified(),
            ),
        )
    }

    private fun preferences(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun readLegacyDocument(context: Context): PersonaMarkdownDocument {
        val prefs = preferences(context)
        val rawJson = prefs.getString(KEY_PROFILE_JSON, "").orEmpty()
        if (rawJson.isNotBlank()) {
            runCatching {
                val j = JSONObject(rawJson)
                val extraArr = j.optJSONArray("extraRules")
                val extraRules = buildList {
                    if (extraArr != null) {
                        for (i in 0 until extraArr.length()) {
                            extraArr.optString(i).trim().takeIf(String::isNotEmpty)?.let(::add)
                        }
                    }
                }.take(PersonaMarkdownDocument.MAX_EXTRA_RULES)
                val doc = PersonaMarkdownDocument(
                    presetId = j.optString("presetId", "default").ifBlank { "default" },
                    styleText = j.optString("styleText", ""),
                    userCallName = j.optString("userCallName", ""),
                    assistantIdentity = j.optString("assistantIdentity", ""),
                    verbosityId = j.optString("verbosity", "default").ifBlank { "default" },
                    toneId = j.optString("tone", "default").ifBlank { "default" },
                    structurePreference = j.optString("structurePreference", ""),
                    emojiPolicyId = j.optString("emojiPolicy", "default").ifBlank { "default" },
                    proactiveFollowUp = j.optBoolean("proactiveFollowUp", false),
                    customNotes = j.optString("customNotes", ""),
                    extraRules = extraRules,
                    responseLanguage = j.optString("responseLanguage", "default").ifBlank { "default" },
                    critiqueStyleId = j.optString("critiqueStyle", "default").ifBlank { "default" },
                    userBackground = j.optString("userBackground", ""),
                )
                if (PersonaMarkdownDocument.validate(doc) == null) return doc
            }
        }
        val legacyStyle = prefs.getString(KEY_DEFAULT_STYLE, "").orEmpty().trim()
        if (legacyStyle.isBlank()) return PersonaMarkdownDocument()
        val matchingPreset = NexoMemoryWorkspace.PERSONA_PRESETS.firstOrNull { it.style == legacyStyle }
        val doc = PersonaMarkdownDocument(
            presetId = matchingPreset?.id ?: "custom",
            styleText = legacyStyle.take(PersonaMarkdownDocument.MAX_STYLE_CHARS),
        )
        return if (PersonaMarkdownDocument.validate(doc) == null) doc else PersonaMarkdownDocument()
    }

    private fun mirrorToLegacyPrefs(
        context: Context,
        document: PersonaMarkdownDocument,
        compiledPrompt: String,
    ) {
        val rulesJson = JSONArray()
        document.extraRules.take(PersonaMarkdownDocument.MAX_EXTRA_RULES).forEach { rule ->
            val clean = sanitizeMemoryForStorage(rule.trim(), PersonaMarkdownDocument.MAX_EXTRA_RULE_CHARS)
            if (clean.isNotEmpty()) rulesJson.put(clean)
        }
        val extendedDirectives = PersonaMarkdownDocument.compileExtendedDirectives(document)
        val mergedCompiled = buildList {
            if (compiledPrompt.isNotBlank()) add(compiledPrompt.trim())
            extendedDirectives.forEach { directive ->
                if (!compiledPrompt.contains(directive)) add(directive)
            }
        }.joinToString("\n")
        val json = JSONObject()
            .put("presetId", document.presetId.trim().ifBlank { "default" })
            .put("styleText", sanitizeMemoryForStorage(document.styleText.trim(), NexoMemoryWorkspace.MAX_LEGACY_PERSONA_CHARS))
            .put("userCallName", sanitizeMemoryForStorage(document.userCallName.trim(), NexoMemoryWorkspace.MAX_USER_CALL_NAME_CHARS))
            .put("assistantIdentity", sanitizeMemoryForStorage(document.assistantIdentity.trim(), NexoMemoryWorkspace.MAX_IDENTITY_CHARS))
            .put("verbosity", document.verbosityId)
            .put("tone", document.toneId)
            .put("structurePreference", sanitizeMemoryForStorage(document.structurePreference.trim(), NexoMemoryWorkspace.MAX_STRUCTURE_CHARS))
            .put("emojiPolicy", document.emojiPolicyId)
            .put("proactiveFollowUp", document.proactiveFollowUp)
            .put("customNotes", sanitizeMemoryForStorage(document.customNotes.trim(), NexoMemoryWorkspace.MAX_CUSTOM_NOTES_CHARS))
            .put("extraRules", rulesJson)
            .put("responseLanguage", document.responseLanguage)
            .put("critiqueStyle", document.critiqueStyleId)
            .put("userBackground", sanitizeMemoryForStorage(document.userBackground.trim(), PersonaMarkdownDocument.MAX_USER_BACKGROUND_CHARS))
        val mirrored = preferences(context).edit()
            .putString(KEY_PROFILE_JSON, json.toString())
            .putString(KEY_DEFAULT_STYLE, sanitizeMemoryForStorage(mergedCompiled, NexoMemoryWorkspace.MAX_COMPILED_PERSONA_CHARS))
            .commit()
        if (!mirrored) android.util.Log.w("PersonaStore", "Persona saved but legacy mirror failed")
    }

    private fun readBounded(file: File): String? {
        if (!Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null
        // The parser accepts up to twice MAX_DOCUMENT_CHARS UTF-16 units, at most 3 UTF-8 bytes each.
        val maxBytes = PersonaMarkdownDocument.MAX_DOCUMENT_CHARS * 6
        val bytes = file.inputStream().use { it.readNBytes(maxBytes + 1) }
        if (bytes.size > maxBytes) return null
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }

    private fun atomicWrite(target: File, content: String) {
        val parent = target.parentFile ?: throw IOException("Missing parent directory for PERSONA.md")
        Files.createDirectories(parent.toPath())
        val temp = File.createTempFile("persona-", ".tmp", parent)
        try {
            temp.outputStream().use { stream ->
                stream.write(content.encodeToByteArray(throwOnInvalidSequence = true))
                stream.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun sha256(content: String): String = MessageDigest.getInstance("SHA-256")
        .digest(content.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
