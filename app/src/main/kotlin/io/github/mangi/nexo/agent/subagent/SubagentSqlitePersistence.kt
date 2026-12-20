package io.github.mangi.nexo.agent.subagent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Private, bounded storage for resumable child contexts. */
internal class SubagentSqlitePersistence internal constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "subagent-sessions.db", null, 1),
    SubagentSessionStore.Persistence {

    private val json = Json { ignoreUnknownKeys = true }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE sessions (conversation TEXT NOT NULL, id TEXT NOT NULL, profile TEXT NOT NULL, history TEXT NOT NULL, updated INTEGER NOT NULL, PRIMARY KEY (conversation, id))")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported subagent session database upgrade: $oldVersion to $newVersion")
    }

    override fun load(conversationKey: String, subagentId: String): SubagentSessionStore.Entry? {
        readableDatabase.query(
            "sessions", arrayOf("profile", "history"), "conversation = ? AND id = ?",
            arrayOf(conversationKey, subagentId), null, null, null,
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return SubagentSessionStore.Entry(
                subagentId,
                json.decodeFromString(SubagentProfile.serializer(), cursor.getString(0)),
                AgentConversationCodec.decodeTranscript(cursor.getString(1)),
            )
        }
    }

    override fun save(conversationKey: String, entry: SubagentSessionStore.Entry) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("conversation", conversationKey)
                put("id", entry.subagentId)
                put("profile", redactProfile(entry.profile))
                put("history", AgentConversationCodec.encodeTranscriptForStorage(entry.history))
                put("updated", System.currentTimeMillis())
            }
            db.insertWithOnConflict("sessions", null, values, SQLiteDatabase.CONFLICT_REPLACE).also {
                check(it != -1L) { "Could not persist subagent session" }
            }
            db.execSQL("DELETE FROM sessions WHERE conversation = ? AND id NOT IN (SELECT id FROM sessions WHERE conversation = ? ORDER BY updated DESC, rowid DESC LIMIT 16)", arrayOf(conversationKey, conversationKey))
            db.execSQL("DELETE FROM sessions WHERE conversation NOT IN (SELECT conversation FROM sessions GROUP BY conversation ORDER BY MAX(updated) DESC, MAX(rowid) DESC LIMIT 16)")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun redactProfile(profile: SubagentProfile): String {
        fun redact(value: JsonElement): JsonElement = when (value) {
            is JsonObject -> JsonObject(value.mapValues { redact(it.value) })
            is JsonArray -> JsonArray(value.map { redact(it) })
            is JsonPrimitive -> if (value.isString) {
                JsonPrimitive(OtpPlaceholderVault.Default.redactForPersistence(value.content))
            } else value
        }
        return redact(json.encodeToJsonElement(SubagentProfile.serializer(), profile)).toString()
    }

    companion object {
        @Volatile private var instance: SubagentSqlitePersistence? = null

        fun get(context: Context): SubagentSqlitePersistence = instance ?: synchronized(this) {
            instance ?: SubagentSqlitePersistence(context).also { instance = it }
        }
    }
}
