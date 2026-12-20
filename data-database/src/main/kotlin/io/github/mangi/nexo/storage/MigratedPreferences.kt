package io.github.mangi.nexo.storage

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/** Migrates a complete legacy file once in the same transaction as its completion marker. */
object MigratedPreferences {
    private const val MARKERS = "__preference_migrations__"

    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "migrated-preferences").apply { isDaemon = true }
    }
    private val states = WeakHashMap<NexoCoreDatabase, MutableMap<String, State>>()

    private class State {
        @Volatile var values: Map<String, Any>? = null
    }

    private fun <T> onDatabaseThread(block: () -> T): T {
        val future = executor.submit<T> { block() }
        var interrupted = false
        try {
            while (true) {
                try {
                    return future.get()
                } catch (error: InterruptedException) {
                    interrupted = true
                } catch (error: ExecutionException) {
                    throw error.cause ?: error
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    fun open(context: Context, name: String): SharedPreferences {
        val app = context.applicationContext ?: context
        val database = NexoCoreDatabase.get(app)
        val state = synchronized(states) {
            states.getOrPut(database) { mutableMapOf() }.getOrPut(name) { State() }
        }
        return RoomPreferences(app, name, database, state)
    }

    fun migrateAll(context: Context) {
        listOf("nexo_execution_approval_v1", "nexo_semantic_archive_cache_v1", "provider_connection_health")
            .forEach { open(context, it).all }
    }

    private class RoomPreferences(
        private val context: Context,
        private val name: String,
        private val database: NexoCoreDatabase,
        private val state: State,
    ) : SharedPreferences {
        private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

        private fun load(): Map<String, Any> = state.values ?: synchronized(state) {
            state.values ?: onDatabaseThread {
                database.runInTransaction<Map<String, Any>> {
                    val dao = database.legacyPreferenceDao()
                    if (dao.row(MARKERS, name) == null) {
                        val original = context.getSharedPreferences(name, Context.MODE_PRIVATE).all
                        original.forEach { (key, value) ->
                            if (value != null) dao.put(encode(key, value))
                        }
                        val restored = dao.rows(name).associate { it.key to decode(it) }
                        check(original == restored) { "Preference migration verification failed for $name" }
                        dao.put(LegacyPreferenceEntity(MARKERS, name, "boolean", "true"))
                    }
                    dao.rows(name).associate { it.key to decode(it) }
                }
            }.also { state.values = it }
        }

        private fun encode(key: String, value: Any): LegacyPreferenceEntity {
            val (type, text) = when (value) {
                is String -> "string" to value
                is Boolean -> "boolean" to value.toString()
                is Int -> "int" to value.toString()
                is Long -> "long" to value.toString()
                is Float -> "float" to value.toString()
                is Set<*> -> "set" to JSONArray(value.toList()).toString()
                else -> error("Unsupported preference value for $key")
            }
            return LegacyPreferenceEntity(name, key, type, text)
        }

        private fun decode(row: LegacyPreferenceEntity): Any = when (row.type) {
            "string" -> row.value
            "boolean" -> row.value.toBooleanStrict()
            "int" -> row.value.toInt()
            "long" -> row.value.toLong()
            "float" -> row.value.toFloat()
            "set" -> JSONArray(row.value).let { array -> (0 until array.length()).map { array.getString(it) }.toSet() }
            else -> error("Unsupported preference type ${row.type}")
        }

        override fun getAll(): Map<String, *> = load().mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value }
        private fun value(key: String): Any? = load()[key]
        override fun getString(key: String, defValue: String?): String? = value(key)?.let { it as String } ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
            value(key)?.let { (it as Set<String>).toSet() } ?: defValues
        override fun getInt(key: String, defValue: Int): Int = value(key)?.let { it as Int } ?: defValue
        override fun getLong(key: String, defValue: Long): Long = value(key)?.let { it as Long } ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = value(key)?.let { it as Float } ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = value(key)?.let { it as Boolean } ?: defValue
        override fun contains(key: String): Boolean = value(key) != null
        override fun edit(): SharedPreferences.Editor = Editor()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) { listeners.add(listener) }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) { listeners.remove(listener) }

        private inner class Editor : SharedPreferences.Editor {
            private val changes = linkedMapOf<String, Any?>()
            private var clear = false
            override fun putString(key: String, value: String?): SharedPreferences.Editor = change(key, value)
            override fun putStringSet(key: String, values: Set<String>?): SharedPreferences.Editor = change(key, values?.toSet())
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = change(key, value)
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = change(key, value)
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = change(key, value)
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = change(key, value)
            override fun remove(key: String): SharedPreferences.Editor = change(key, null)
            private fun change(key: String, value: Any?): SharedPreferences.Editor = apply { changes[key] = value }
            override fun clear(): SharedPreferences.Editor = apply { clear = true }
            override fun commit(): Boolean {
                val changed = synchronized(state) {
                    val current = load()
                    val updated = current.toMutableMap()
                    val keys = if (clear) current.keys.toMutableSet() else mutableSetOf()
                    if (clear) updated.clear()
                    changes.forEach { (key, value) ->
                        if (value == null) updated.remove(key) else updated[key] = value
                        keys.add(key)
                    }
                    onDatabaseThread {
                        database.runInTransaction {
                            val dao = database.legacyPreferenceDao()
                            if (clear) dao.clear(name)
                            changes.forEach { (key, value) ->
                                if (value == null) dao.remove(name, key) else dao.put(encode(key, value))
                            }
                        }
                    }
                    state.values = updated
                    keys
                }
                changed.forEach { key -> listeners.forEach { it.onSharedPreferenceChanged(this@RoomPreferences, key) } }
                return true
            }
            override fun apply() { commit() }
        }
    }
}
