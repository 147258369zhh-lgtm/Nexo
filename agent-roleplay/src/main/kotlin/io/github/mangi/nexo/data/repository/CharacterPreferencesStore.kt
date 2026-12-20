package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.data.model.CharacterMemoryIsolationMode
import io.github.mangi.nexo.data.model.CharacterPreferences
import io.github.mangi.nexo.data.model.UserPersona
import io.github.mangi.nexo.data.model.UserPersonaProfile
import java.util.UUID
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 轻量级 SharedPreferences 角色扩展偏好与多人设存储（零 Room 迁移）。
 * 涵盖单角色专属朗读音色/语速、记忆隔离范围（单剧情隔离 / 跨剧情延续）、最近使用时间以及多用户人设。
 */
object CharacterPreferencesStore {
    private const val PREFS_NAME = "nexo_character_prefs"
    private const val KEY_CHAR_PREFIX = "char_pref_"
    private const val KEY_PERSONAS = "user_personas_v1"
    private const val KEY_ACTIVE_PERSONA_ID = "active_persona_id_v1"
    const val DEFAULT_PERSONA_ID = "default"
    const val MIN_VOICE_RATE = 0.5f
    const val MAX_VOICE_RATE = 2.0f

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun get(context: Context, characterId: String): CharacterPreferences {
        val raw = prefs(context).getString(KEY_CHAR_PREFIX + characterId, null) ?: return CharacterPreferences()
        return runCatching { json.decodeFromString<CharacterPreferences>(raw) }
            .getOrDefault(CharacterPreferences())
            .let { it.copy(voiceRate = it.voiceRate.coerceIn(MIN_VOICE_RATE, MAX_VOICE_RATE)) }
    }

    fun save(context: Context, characterId: String, value: CharacterPreferences): CharacterPreferences {
        val normalized = value.copy(
            voicePresetId = value.voicePresetId?.trim()?.takeIf { it.isNotEmpty() },
            voiceRate = value.voiceRate.coerceIn(MIN_VOICE_RATE, MAX_VOICE_RATE),
            boundPersonaId = value.boundPersonaId?.trim()?.takeIf { it.isNotEmpty() },
        )
        prefs(context).edit()
            .putString(KEY_CHAR_PREFIX + characterId, json.encodeToString(normalized))
            .apply()
        return normalized
    }

    fun update(
        context: Context,
        characterId: String,
        transform: (CharacterPreferences) -> CharacterPreferences,
    ): CharacterPreferences = save(context, characterId, transform(get(context, characterId)))

    fun markUsed(context: Context, characterId: String, timestamp: Long = System.currentTimeMillis()) {
        update(context, characterId) { it.copy(lastUsedAt = timestamp) }
    }

    fun remove(context: Context, characterId: String) {
        prefs(context).edit().remove(KEY_CHAR_PREFIX + characterId).apply()
    }

    fun allLastUsedAt(context: Context): Map<String, Long> {
        val result = mutableMapOf<String, Long>()
        prefs(context).all.forEach { (key, rawValue) ->
            if (!key.startsWith(KEY_CHAR_PREFIX)) return@forEach
            val raw = rawValue as? String ?: return@forEach
            val characterId = key.removePrefix(KEY_CHAR_PREFIX)
            val pref = runCatching { json.decodeFromString<CharacterPreferences>(raw) }.getOrNull() ?: return@forEach
            if (pref.lastUsedAt > 0L) result[characterId] = pref.lastUsedAt
        }
        return result
    }

    fun memoryMode(context: Context, characterId: String): CharacterMemoryIsolationMode =
        get(context, characterId).memoryIsolationMode

    fun listPersonas(context: Context, fallbackDefault: UserPersona): List<UserPersonaProfile> {
        val raw = prefs(context).getString(KEY_PERSONAS, null)
        val stored = raw?.let {
            runCatching { json.decodeFromString<List<UserPersonaProfile>>(it) }.getOrNull()
        }.orEmpty()
        if (stored.isNotEmpty()) return stored
        return listOf(
            UserPersonaProfile(
                id = DEFAULT_PERSONA_ID,
                name = fallbackDefault.name.ifBlank { "用户" },
                description = fallbackDefault.description,
            ),
        )
    }

    fun activePersonaId(context: Context, fallbackDefault: UserPersona): String {
        val profiles = listPersonas(context, fallbackDefault)
        val stored = prefs(context).getString(KEY_ACTIVE_PERSONA_ID, null)
        return profiles.firstOrNull { it.id == stored }?.id ?: profiles.first().id
    }

    fun setActivePersonaId(context: Context, personaId: String) {
        prefs(context).edit().putString(KEY_ACTIVE_PERSONA_ID, personaId).apply()
    }

    fun savePersonas(context: Context, profiles: List<UserPersonaProfile>) {
        val sanitized = profiles.ifEmpty {
            listOf(UserPersonaProfile(id = DEFAULT_PERSONA_ID, name = "用户", description = ""))
        }
        prefs(context).edit()
            .putString(KEY_PERSONAS, json.encodeToString(sanitized))
            .apply()
    }

    fun upsertPersona(
        context: Context,
        profile: UserPersonaProfile,
        fallbackDefault: UserPersona,
    ): List<UserPersonaProfile> {
        val normalized = profile.copy(
            id = profile.id.ifBlank { UUID.randomUUID().toString() },
            name = profile.name.trim().ifBlank { "用户" },
        )
        val existing = listPersonas(context, fallbackDefault)
        val updated = if (existing.any { it.id == normalized.id }) {
            existing.map { if (it.id == normalized.id) normalized else it }
        } else {
            existing + normalized
        }
        savePersonas(context, updated)
        return updated
    }

    fun deletePersona(
        context: Context,
        personaId: String,
        fallbackDefault: UserPersona,
    ): List<UserPersonaProfile> {
        val existing = listPersonas(context, fallbackDefault)
        if (existing.size <= 1) return existing
        val remaining = existing.filterNot { it.id == personaId }
        savePersonas(context, remaining)
        if (prefs(context).getString(KEY_ACTIVE_PERSONA_ID, null) == personaId) {
            setActivePersonaId(context, remaining.first().id)
        }
        return remaining
    }

    fun resolvePersonaForCharacter(
        context: Context,
        characterId: String,
        fallbackDefault: UserPersona,
    ): UserPersona {
        val boundId = get(context, characterId).boundPersonaId ?: return fallbackDefault
        val matched = listPersonas(context, fallbackDefault).firstOrNull { it.id == boundId } ?: return fallbackDefault
        return UserPersona(name = matched.name, description = matched.description)
    }
}
