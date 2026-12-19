package io.github.mangi.nexo.fork.learning

import android.content.Context

object LearningSettingsStore {
    private const val PREFS = "nexo_learning_settings"
    private const val ENABLED = "enabled"
    private const val AUTO_CAPTURE = "auto_capture"
    private const val AUTO_PROMOTE = "auto_promote"

    fun isEnabled(context: Context): Boolean = preferences(context).getBoolean(ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        if (LearningSettingLock.state(context).locked) {
            LearningSettingLock.request(context, "enabled", enabled)
            return
        }
        preferences(context).edit().putBoolean(ENABLED, enabled).apply()
    }

    fun automaticCaptureEnabled(context: Context): Boolean =
        isEnabled(context) && preferences(context).getBoolean(AUTO_CAPTURE, true)

    fun setAutomaticCaptureEnabled(context: Context, enabled: Boolean) {
        if (LearningSettingLock.state(context).locked) {
            LearningSettingLock.request(context, "automaticCaptureEnabled", enabled)
            return
        }
        preferences(context).edit().putBoolean(AUTO_CAPTURE, enabled).apply()
    }

    /** 首版固定关闭；任何规则仍需用户确认，避免静默污染长期记忆。 */
    fun automaticPromotionEnabled(context: Context): Boolean =
        isEnabled(context) && preferences(context).getBoolean(AUTO_PROMOTE, false)

    fun setAutomaticPromotionEnabled(context: Context, enabled: Boolean) {
        if (LearningSettingLock.state(context).locked) {
            LearningSettingLock.request(context, "automaticPromotionEnabled", enabled)
            return
        }
        preferences(context).edit().putBoolean(AUTO_PROMOTE, enabled).apply()
    }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
