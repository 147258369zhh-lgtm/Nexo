package io.github.mangi.nexo.data.repository

import android.content.Context
import android.content.SharedPreferences
import io.github.mangi.nexo.data.model.Model
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class ProviderHealthState { HEALTHY, CATALOG_AVAILABLE, FAILED }

data class ProviderHealthRecord(
    val state: ProviderHealthState,
    val modelId: String,
    val checkedAt: Long,
    val message: String = "",
)

data class ModelHealthKey(val providerId: String, val modelId: String) {
    internal fun storageKey() = "model.${providerId.length}:$providerId$modelId"
}

data class ModelHealthRecord(
    val wireModelId: String,
    val verified: Boolean,
    val checkedAt: Long,
    val message: String,
)

/** Catalog and model evidence are independent; fetching a catalog cannot verify a model. */
object ProviderConnectionHealthStore {
    private const val PREFS = "provider_connection_health"
    @Volatile var openStorage: (Context) -> SharedPreferences = {
        it.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }
    private const val PREFIX = "health."
    private val lock = Any()
    private var appContext: Context? = null
    private val mutableRecords = MutableStateFlow<Map<String, ProviderHealthRecord>>(emptyMap())
    val records: StateFlow<Map<String, ProviderHealthRecord>> = mutableRecords.asStateFlow()
    private val mutableModelRecords = MutableStateFlow<Map<ModelHealthKey, ModelHealthRecord>>(emptyMap())
    val modelRecords: StateFlow<Map<ModelHealthKey, ModelHealthRecord>> = mutableModelRecords.asStateFlow()

    fun observe(context: Context): StateFlow<Map<String, ProviderHealthRecord>> {
        val app = context.applicationContext
        synchronized(lock) { loadLocked(app) }
        return records
    }

    fun recordCatalogSuccess(context: Context, providerId: String) = recordCatalog(
        context, providerId, ProviderHealthState.CATALOG_AVAILABLE, "模型目录可访问",
    )

    fun recordCatalogFailure(context: Context, providerId: String, message: String = "模型目录检测失败") = recordCatalog(
        context, providerId, ProviderHealthState.FAILED, message,
    )

    fun clear(context: Context, providerId: String) = synchronized(lock) {
        val app = context.applicationContext
        loadLocked(app)
        val editor = prefs(app).edit().remove(PREFIX + providerId)
        val remaining = mutableModelRecords.value.filterKeys { key ->
            (key.providerId != providerId).also { keep -> if (!keep) editor.remove(key.storageKey()) }
        }
        editor.apply()
        mutableRecords.value = mutableRecords.value - providerId
        mutableModelRecords.value = remaining
    }

    fun clearModel(context: Context, providerId: String, modelId: String) = synchronized(lock) {
        val app = context.applicationContext
        loadLocked(app)
        val key = ModelHealthKey(providerId, modelId)
        prefs(app).edit().remove(key.storageKey()).apply()
        mutableModelRecords.value = mutableModelRecords.value - key
    }

    /** Only callers with a completed explicit probe (or real invocation) may write model evidence. */
    fun recordModel(context: Context, providerId: String, model: Model, verified: Boolean, message: String) {
        if (providerId.isBlank() || model.id.isBlank()) return
        synchronized(lock) {
            val app = context.applicationContext
            loadLocked(app)
            val key = ModelHealthKey(providerId, model.id)
            val value = ModelHealthRecord(model.modelId, verified, System.currentTimeMillis(), message)
            val json = JSONObject().put("providerId", providerId).put("id", model.id)
                .put("wireModelId", model.modelId).put("verified", verified)
                .put("checkedAt", value.checkedAt).put("message", message)
            prefs(app).edit().putString(key.storageKey(), json.toString()).apply()
            mutableModelRecords.value = mutableModelRecords.value + (key to value)
        }
    }

    private fun recordCatalog(context: Context, providerId: String, state: ProviderHealthState, message: String) {
        if (providerId.isBlank()) return
        synchronized(lock) {
            val app = context.applicationContext
            loadLocked(app)
            val value = ProviderHealthRecord(state, "", System.currentTimeMillis(), message)
            val json = JSONObject().put("state", state.name).put("modelId", "")
                .put("checkedAt", value.checkedAt).put("message", message)
            prefs(app).edit().putString(PREFIX + providerId, json.toString()).apply()
            mutableRecords.value = mutableRecords.value + (providerId to value)
        }
    }

    private fun loadLocked(app: Context) {
        if (appContext === app) return
        val catalog = mutableMapOf<String, ProviderHealthRecord>()
        val models = mutableMapOf<ModelHealthKey, ModelHealthRecord>()
        prefs(app).all.forEach { (key, raw) ->
            if (raw !is String || (!key.startsWith(PREFIX) && !key.startsWith("model."))) return@forEach
            runCatching {
                val json = JSONObject(raw)
                val checkedAt = json.getLong("checkedAt")
                if (checkedAt <= 0) return@runCatching
                if (key.startsWith(PREFIX)) {
                    // Older records could contain a raw upstream error and were not catalog evidence.
                    if (json.optString("modelId").isNotBlank()) return@runCatching
                    val state = ProviderHealthState.valueOf(json.getString("state"))
                    if (state == ProviderHealthState.HEALTHY) return@runCatching
                    catalog[key.removePrefix(PREFIX)] = ProviderHealthRecord(state, "", checkedAt, json.optString("message"))
                } else {
                    val modelKey = ModelHealthKey(json.getString("providerId"), json.getString("id"))
                    if (key != modelKey.storageKey()) return@runCatching
                    models[modelKey] = ModelHealthRecord(json.getString("wireModelId"), json.getBoolean("verified"),
                        checkedAt, json.optString("message"))
                }
            }
        }
        appContext = app
        mutableRecords.value = catalog
        mutableModelRecords.value = models
    }

    private fun prefs(context: Context): SharedPreferences = openStorage(context)
}
