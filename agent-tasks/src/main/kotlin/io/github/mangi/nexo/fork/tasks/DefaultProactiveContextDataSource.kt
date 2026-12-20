package io.github.mangi.nexo.fork.tasks

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import io.github.mangi.nexo.data.db.ConversationDao
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** Calendar takes precedence over the optional vendor source. Neither path writes user data. */
abstract class DefaultProactiveContextDataSource(
    context: Context,
    private val triggers: AutomationTriggerEngine,
    private val conversations: (Context) -> ConversationDao,
    private val digestConversationId: String,
) : ProactiveContextDataSource {
    protected val appContext: Context = context.applicationContext ?: context

    protected abstract fun queryDmpSource(sourceId: String, startMs: Long, endMs: Long, limit: Int = 10): JSONArray

    override suspend fun upcomingMeetings(nowMs: Long, horizonMs: Long): List<UpcomingMeetingItem> =
        withContext(Dispatchers.IO) {
            val native = queryAndroidCalendar(nowMs, nowMs + horizonMs)
            if (native.isNotEmpty()) return@withContext native
            ProactiveContextItems.meetings(queryDmpSource("calendar", nowMs, nowMs + horizonMs), nowMs)
        }

    override suspend fun upcomingTravels(nowMs: Long, horizonMs: Long): List<UpcomingTravelItem> =
        withContext(Dispatchers.IO) {
            ProactiveContextItems.travels(nowMs) { queryDmpSource(it, nowMs, nowMs + horizonMs) }
        }

    override suspend fun upcomingBills(nowMs: Long, lookbackMs: Long): List<UpcomingBillItem> =
        withContext(Dispatchers.IO) {
            ProactiveContextItems.bills(queryDmpSource("bills", nowMs - lookbackMs, nowMs, limit = 8))
        }

    override suspend fun activeTaskCount(): Int = withContext(Dispatchers.IO) {
        tryProactiveSource {
            triggers.storage(appContext).tasks.definitionsNow().count { it.enabled }
        }.getOrDefault(0)
    }

    override suspend fun todayCompletedRecap(nowMs: Long): List<String> = withContext(Dispatchers.IO) {
        val startOfDayMs = Instant.ofEpochMilli(nowMs)
            .atZone(ZoneId.systemDefault())
            .toLocalDate()
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        val lines = mutableListOf<String>()
        tryProactiveSource {
            val taskDao = triggers.storage(appContext).tasks
            val defs = taskDao.definitionsNow().associateBy { it.id }
            var completedCount = 0
            for (def in defs.values) {
                val todayDone = taskDao.runsForDefinition(def.id).filter {
                    it.updatedAt >= startOfDayMs && it.state.name in setOf("SUCCEEDED", "COMPLETED")
                }
                if (todayDone.isNotEmpty()) {
                    completedCount += todayDone.size
                    if (lines.size < 4) {
                        lines += "自动任务「${def.title.take(20)}」今日完成 ${todayDone.size} 次"
                    }
                }
            }
            if (completedCount > 4) {
                lines += "今日共完成 $completedCount 次自动任务"
            }
        }
        tryProactiveSource {
            val convDao = conversations(appContext)
            val todayConvs = convDao.conversationIndex()
                .filter { it.updatedAt >= startOfDayMs && it.id != digestConversationId }
                .take(4)
            todayConvs.forEach { conv ->
                val title = conv.title.trim().ifBlank { "未命名对话" }.take(24)
                lines += "今日推进对话：$title"
            }
        }
        lines.take(8)
    }

    private fun queryAndroidCalendar(startMs: Long, endMs: Long): List<UpcomingMeetingItem> {
        val granted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_CALENDAR,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return emptyList()
        return tryProactiveSource {
            val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
            ContentUris.appendId(builder, startMs)
            ContentUris.appendId(builder, endMs)
            val projection = arrayOf(
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.EVENT_LOCATION,
                CalendarContract.Instances.ALL_DAY,
            )
            val out = mutableListOf<UpcomingMeetingItem>()
            appContext.contentResolver.query(
                builder.build(),
                projection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC",
            )?.use { cursor ->
                while (cursor.moveToNext() && out.size < 20) {
                    val allDay = cursor.getInt(4) == 1
                    val title = cursor.getString(1)?.trim().orEmpty()
                    val begin = cursor.getLong(2)
                    if (allDay || title.isBlank() || begin <= startMs) continue
                    val eventId = cursor.getLong(0).toString()
                    val location = cursor.getString(3)?.trim().orEmpty()
                    out += UpcomingMeetingItem(
                        id = "cal:$eventId:$begin",
                        title = title,
                        startAtMs = begin,
                        location = location,
                    )
                }
            }
            out
        }.getOrDefault(emptyList())
    }
}
