package io.github.mangi.nexo.hook.hyperos

import android.content.Context
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.core.ModuleLogger
import io.github.mangi.nexo.hook.system.NexoAssistantGestureInvoker

internal object HyperOsSearchTrigger {
    fun isEnabled(): Boolean = Prefs.isEnabled(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH)

    fun trigger(context: Context?, logger: ModuleLogger): Boolean {
        if (!isEnabled()) return false
        if (context == null) {
            logger.warnThrottled("hyperos_search_context_missing") { "HyperOS: 搜索入口缺少 Context，保留系统行为" }
            return false
        }
        return try {
            NexoAssistantGestureInvoker.trigger(context, logger, "HyperOS")
        } catch (exception: Exception) {
            logger.warnThrottled("hyperos_search_failed") {
                "HyperOS: 搜索触发失败，type=${exception.safeLogType()}"
            }
            false
        }
    }
}
