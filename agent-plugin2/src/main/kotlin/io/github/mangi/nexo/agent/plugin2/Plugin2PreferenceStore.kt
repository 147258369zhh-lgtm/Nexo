package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import org.json.JSONObject

class Plugin2PreferenceStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("nexo_plugin2_prefs", Context.MODE_PRIVATE)

    fun get(pluginId: String, manifest: Plugin2Manifest, key: String): String? {
        val stored = prefs.getString("${pluginId}::$key", null)
        if (stored != null) return stored
        return manifest.contributes.preferences.firstOrNull { it.key == key }?.defaultValue
    }

    fun getAll(pluginId: String, manifest: Plugin2Manifest): JSONObject {
        val obj = JSONObject()
        manifest.contributes.preferences.forEach { def ->
            val v = get(pluginId, manifest, def.key)
            if (v != null) {
                when (def.type) {
                    "boolean" -> obj.put(def.key, v.toBooleanStrictOrNull() ?: false)
                    "number" -> obj.put(def.key, v.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0)
                    else -> obj.put(def.key, v)
                }
            }
        }
        // Include extra dynamic keys written directly if any
        val prefix = "${pluginId}::"
        prefs.all.forEach { (k, v) ->
            if (k.startsWith(prefix)) {
                val shortKey = k.removePrefix(prefix)
                if (!obj.has(shortKey)) obj.put(shortKey, v ?: JSONObject.NULL)
            }
        }
        return obj
    }

    fun set(pluginId: String, key: String, value: String?) {
        val editor = prefs.edit()
        if (value == null) editor.remove("${pluginId}::$key")
        else editor.putString("${pluginId}::$key", value)
        editor.apply()
    }
}
