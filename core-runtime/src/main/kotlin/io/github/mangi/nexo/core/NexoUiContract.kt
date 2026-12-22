package io.github.mangi.nexo.core

import android.content.Context
import android.content.Intent

/** UI launch names shared by runtime services without importing a concrete Activity. */
object NexoUiContract {
    const val ACTION_OPEN_TERMINAL = "io.github.zhh_lgtm.nexo.action.OPEN_TERMINAL"
    const val ACTION_OPEN_PROACTIVE_ASSISTANT = "io.github.zhh_lgtm.nexo.action.OPEN_PROACTIVE_ASSISTANT"
    const val ACTION_OPEN_CONVERSATION_ID = "io.github.zhh_lgtm.nexo.action.OPEN_CONVERSATION_ID"
    const val EXTRA_CONVERSATION_ID = "io.github.zhh_lgtm.nexo.extra.CONVERSATION_ID"
    const val ACTION_OPEN_ARCHIVED_CONVERSATION = "io.github.zhh_lgtm.nexo.action.OPEN_ARCHIVED_CONVERSATION"
    const val EXTRA_HANDOFF_SOURCE = "io.github.zhh_lgtm.nexo.extra.HANDOFF_SOURCE"
    const val EXTRA_CONVERSATION_KEY = "io.github.zhh_lgtm.nexo.extra.CONVERSATION_KEY"
    const val ACTION_OPEN_SCHEDULED_TASK_DETAIL = "io.github.zhh_lgtm.nexo.action.OPEN_SCHEDULED_TASK_DETAIL"
    const val EXTRA_SCHEDULED_TASK_ID = "io.github.zhh_lgtm.nexo.extra.SCHEDULED_TASK_ID"

    fun launchIntent(context: Context, action: String? = null): Intent {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(Intent.ACTION_MAIN).setPackage(context.packageName)
        return intent.apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (action != null) this.action = action
        }
    }
}

/** Process-local foreground signal used by runtime overlays and notifications. */
object NexoUiPresence {
    @Volatile
    var isForeground: Boolean = false
        private set

    fun setForeground(value: Boolean) {
        isForeground = value
    }
}
