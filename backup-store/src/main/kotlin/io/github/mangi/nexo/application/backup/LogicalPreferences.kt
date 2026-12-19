package io.github.mangi.nexo.application.backup

import android.content.Context
import io.github.mangi.nexo.data.repository.NexoBackupException
import kotlinx.serialization.Serializable
import org.json.JSONObject

@Serializable
data class LogicalPrefValue(
    val type: String,
    val stringValue: String? = null,
    val booleanValue: Boolean? = null,
    val intValue: Int? = null,
    val longValue: Long? = null,
    val floatValue: Float? = null,
    val stringSetValue: List<String>? = null,
)

@Serializable
data class LogicalPrefsSnapshot(
    val name: String,
    val entries: Map<String, LogicalPrefValue> = emptyMap(),
)

object LogicalPreferences {
    fun dumpSharedPreferences(
        context: Context,
        name: String,
        scrubKey: String? = null,
    ): LogicalPrefsSnapshot {
        val prefs = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)
        val out = linkedMapOf<String, LogicalPrefValue>()
        prefs.all.toSortedMap().forEach { (key, value) ->
            val converted = when (value) {
                is String -> {
                    val sanitized = if (key == scrubKey) {
                        scrubApiKeyFromJson(value)
                    } else value
                    LogicalPrefValue("string", stringValue = sanitized)
                }
                is Boolean -> LogicalPrefValue("boolean", booleanValue = value)
                is Int -> LogicalPrefValue("int", intValue = value)
                is Long -> LogicalPrefValue("long", longValue = value)
                is Float -> LogicalPrefValue("float", floatValue = value)
                is Set<*> -> LogicalPrefValue(
                    "string_set",
                    stringSetValue = value.filterIsInstance<String>().sorted(),
                )
                else -> null
            }
            if (converted != null) out[key] = converted
        }
        return LogicalPrefsSnapshot(name = name, entries = out)
    }

    /** Check the entire batch before replacing even the first preference file. */
    fun validate(snapshots: List<LogicalPrefsSnapshot>) {
        val names = hashSetOf<String>()
        for (snapshot in snapshots) {
            if (snapshot.name.isBlank() || !names.add(snapshot.name)) {
                throw NexoBackupException("备份中的偏好设置名称为空或重复")
            }
            for (entry in snapshot.entries.values) {
                val matches = when (entry.type) {
                    "string" -> entry.stringValue != null
                    "boolean" -> entry.booleanValue != null
                    "int" -> entry.intValue != null
                    "long" -> entry.longValue != null
                    "float" -> entry.floatValue?.isFinite() == true
                    "string_set" -> entry.stringSetValue != null
                    else -> false
                }
                val populated = listOfNotNull(
                    entry.stringValue, entry.booleanValue, entry.intValue,
                    entry.longValue, entry.floatValue, entry.stringSetValue,
                ).size
                if (!matches || populated != 1) throw NexoBackupException("备份中的偏好设置类型与值不匹配")
            }
        }
    }

    fun restoreSharedPreferences(context: Context, snapshot: LogicalPrefsSnapshot) {
        validate(listOf(snapshot))
        val prefs = context.applicationContext.getSharedPreferences(snapshot.name, Context.MODE_PRIVATE)
        val editor = prefs.edit().clear()
        snapshot.entries.forEach { (key, value) ->
            when (value.type) {
                "string" -> editor.putString(key, requireNotNull(value.stringValue))
                "boolean" -> editor.putBoolean(key, requireNotNull(value.booleanValue))
                "int" -> editor.putInt(key, requireNotNull(value.intValue))
                "long" -> editor.putLong(key, requireNotNull(value.longValue))
                "float" -> editor.putFloat(key, requireNotNull(value.floatValue))
                "string_set" -> editor.putStringSet(key, requireNotNull(value.stringSetValue).toSet())
            }
        }
        check(editor.commit()) { "无法写入偏好设置：${snapshot.name}" }
    }

    private fun scrubApiKeyFromJson(raw: String): String {
        if (raw.isBlank()) return raw
        return runCatching {
            val obj = JSONObject(raw)
            if (obj.has("apiKey")) obj.put("apiKey", "")
            obj.toString()
        }.getOrDefault("")
    }
}
