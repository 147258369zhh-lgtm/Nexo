package io.github.mangi.nexo.fork.tasks

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import org.json.JSONObject

internal suspend fun AutomationTriggerEngine.pollAppOpened(
    context: Context,
    trigger: AutomationTriggerEntity,
    state: AutomationState,
) {
    val db = storage(context)
    if (!hasUsageAccess(context)) {
        db.saveIfCurrent(trigger, trigger.copy(detail = "等待授予使用情况访问权限"))
        return
    }
    val now = System.currentTimeMillis()
    val cursor = trigger.cursor.toLongOrNull()
    if (cursor == null) {
        db.saveIfCurrent(trigger, trigger.copy(cursor = now.toString(), detail = "已建立应用活动基线"))
        return
    }
    val events = context.getSystemService(UsageStatsManager::class.java).queryEvents(cursor + 1, now)
    val event = UsageEvents.Event()
    while (events.hasNextEvent()) {
        events.getNextEvent(event)
        if (event.eventType != UsageEvents.Event.ACTIVITY_RESUMED || event.packageName != trigger.source) continue
        val queued = fire(
            context,
            trigger,
            "usage:${event.packageName}:${event.timeStamp}:${event.className}",
            JSONObject()
                .put("packageName", event.packageName)
                .put("activity", event.className)
                .put("openedAt", event.timeStamp),
            state,
            event.timeStamp.toString(),
        )
        if (queued) {
            val latest = db.triggers.get(trigger.id) ?: return
            if (latest.sameRule(trigger) && latest.cursor == event.timeStamp.toString()) {
                db.saveIfCurrent(latest, latest.copy(detail = "已记录应用打开事件"))
            }
        }
        return
    }
    db.saveIfCurrent(trigger, trigger.copy(cursor = now.toString(), detail = "等待打开指定应用"))
}
