package io.github.mangi.nexo.data.repository

import android.content.Context
import android.content.SharedPreferences

/** Persistent defaults for user-controlled data and link boundaries. */
object ToolBoundaryPreferencesStore {
    enum class ProcessingScope {
        ALLOW_REMOTE,
        LOCAL_ONLY,
    }

    enum class LinkOpenMode {
        IN_APP,
        EXTERNAL,
    }

    private const val PREFS_NAME = "nexo_tool_boundary_preferences"
    private const val KEY_PROCESSING_SCOPE = "processing_scope"
    private const val KEY_LINK_OPEN_MODE = "link_open_mode"
    private const val KEY_SILENT_AUDIO_EXPERIMENT = "silent_audio_experiment"

    fun processingScope(context: Context): ProcessingScope = enumPreference(
        prefs(context), KEY_PROCESSING_SCOPE, ProcessingScope.ALLOW_REMOTE,
    )

    fun setProcessingScope(context: Context, value: ProcessingScope): Boolean =
        prefs(context).edit().putString(KEY_PROCESSING_SCOPE, value.name).commit()

    fun linkOpenMode(context: Context): LinkOpenMode = enumPreference(
        prefs(context), KEY_LINK_OPEN_MODE, LinkOpenMode.IN_APP,
    )

    fun setLinkOpenMode(context: Context, value: LinkOpenMode): Boolean =
        prefs(context).edit().putString(KEY_LINK_OPEN_MODE, value.name).commit()

    fun silentAudioExperimentEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SILENT_AUDIO_EXPERIMENT, false)

    fun setSilentAudioExperimentEnabled(context: Context, enabled: Boolean): Boolean =
        prefs(context).edit().putBoolean(KEY_SILENT_AUDIO_EXPERIMENT, enabled).commit()

    private inline fun <reified T : Enum<T>> enumPreference(
        prefs: SharedPreferences,
        key: String,
        fallback: T,
    ): T = prefs.getString(key, null)?.let { raw ->
        runCatching { enumValueOf<T>(raw) }.getOrNull()
    } ?: fallback

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
