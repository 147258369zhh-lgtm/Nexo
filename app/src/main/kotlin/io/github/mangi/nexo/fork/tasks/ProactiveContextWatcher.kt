package io.github.mangi.nexo.fork.tasks

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.context.PersonalContextQueryService
import io.github.mangi.nexo.agent.context.PersonalContextSources
import io.github.mangi.nexo.agent.context.RootDmpQueryTransport
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.DeviceToolContract
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.web.AgentWebTools
import io.github.mangi.nexo.agent.web.WebHttpTransport
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.NexoUiContract
import io.github.mangi.nexo.data.db.ConversationEntity
import io.github.mangi.nexo.data.db.ConversationMessageEntity
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.WebToolsRuntimeConfig
import io.github.mangi.nexo.data.repository.WebToolsSettingsRepository
import io.github.mangi.nexo.storage.NexoAutomationDatabase
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal class WebDigestTopicBriefingProvider(
    context: Context? = null,
) : DigestTopicBriefingProvider {
    private val appContext = context?.applicationContext ?: context

    override suspend fun fetchBriefings(topics: List<String>, nowMs: Long): List<DigestTopicBriefing> =
        withContext(Dispatchers.IO) {
            val cleanTopics = ProactiveGovernanceSettings.sanitizeCustomTopics(topics)
            if (cleanTopics.isEmpty()) return@withContext emptyList()
            val client = AgentHttpClient.client.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .callTimeout(8, TimeUnit.SECONDS)
                .build()
            val resolvedConfig = appContext?.let { ctx ->
                tryProactiveSource { WebToolsSettingsRepository.resolveRuntimeConfig(ctx) }.getOrNull()
            } ?: WebToolsRuntimeConfig()
            AgentWebTools(
                transport = WebHttpTransport(client),
                runtimeConfig = { resolvedConfig },
            ).use { webTools ->
                coroutineScope {
                    cleanTopics.map { topic ->
                        async { fetchSingleTopic(webTools, topic) }
                    }.awaitAll()
                }
            }
        }

    private suspend fun fetchSingleTopic(webTools: AgentWebTools, topic: String): DigestTopicBriefing {
        val raw = tryProactiveSource {
            withTimeoutOrNull(PER_TOPIC_TIMEOUT_MS) {
                webTools.execute(
                    "web_search",
                    JSONObject().put("query", topic).put("max_results", 3),
                )
            }
        }.getOrNull() ?: return DigestTopicBriefing.offlineFallback(topic)

        val highlights = tryProactiveSource {
            val root = JSONObject(raw)
            if (!root.optBoolean("ok", false)) return@tryProactiveSource emptyList()
            val arr = root.optJSONArray("results") ?: return@tryProactiveSource emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val title = item.optString("title").trim().take(80)
                    if (title.isBlank()) continue
                    val snippet = item.optString("snippet").trim().take(120)
                    val url = item.optString("url").trim().take(240)
                    add(DigestTopicHighlight(title = title, snippet = snippet, url = url))
                    if (size >= 3) break
                }
            }
        }.getOrDefault(emptyList())

        return if (highlights.isNotEmpty()) {
            DigestTopicBriefing(topic = topic, highlights = highlights)
        } else {
            DigestTopicBriefing.offlineFallback(topic)
        }
    }

    companion object {
        private const val PER_TOPIC_TIMEOUT_MS = 6_500L
        const val OFFLINE_FALLBACK_NOTE = DigestTopicBriefing.OFFLINE_FALLBACK_NOTE
    }
}

internal class DefaultProactiveDigestDelivery(
    context: Context,
    private val automatic: Boolean = true,
) : ProactiveDigestDelivery {
    private val appContext = context.applicationContext ?: context

    override suspend fun deliverToDedicatedChat(
        period: ProactiveDigestPeriod,
        title: String,
        markdownBody: String,
        nowMs: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        tryProactiveSource {
            val db = NexoDatabase.get(appContext)
            db.withTransaction {
                val dao = db.conversationDao()
                val prefix = "digest-${period.name.lowercase()}-$nowMs"
                val messageId = if (automatic) prefix else "$prefix-${UUID.randomUUID().toString().take(8)}"
                if (automatic && dao.hasMessage(DIGEST_CONVERSATION_ID, messageId)) return@withTransaction
                val existing = dao.conversationMetadataRow(DIGEST_CONVERSATION_ID)
                if (existing == null) {
                    dao.insertConversations(
                        listOf(
                            ConversationEntity(
                                id = DIGEST_CONVERSATION_ID,
                                title = DIGEST_CONVERSATION_TITLE,
                                thinkingEnabled = false,
                                createdAt = nowMs,
                                updatedAt = nowMs,
                                isPinned = false,
                            ),
                        ),
                    )
                } else {
                    dao.updateConversationTitle(
                        conversationId = DIGEST_CONVERSATION_ID,
                        title = existing.title.ifBlank { DIGEST_CONVERSATION_TITLE },
                        updatedAt = maxOf(existing.updatedAt, nowMs),
                        isPinned = existing.isPinned,
                    )
                }
                val nextIndex = dao.nextMessageIndex(DIGEST_CONVERSATION_ID)
                val message = ConversationMessageEntity(
                    id = messageId,
                    conversationId = DIGEST_CONVERSATION_ID,
                    sortIndex = nextIndex,
                    type = "assistant",
                    content = markdownBody,
                    renderMarkdown = true,
                )
                dao.insertMessages(listOf(message))
            }
            true
        }.getOrDefault(false)
    }

    override fun postDigestNotification(
        period: ProactiveDigestPeriod,
        title: String,
        summary: String,
        fullBody: String,
        openDigestChat: Boolean,
    ): Boolean = tryProactiveSource {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(
            NotificationChannel(
                DIGEST_NOTIFICATION_CHANNEL_ID,
                DIGEST_CONVERSATION_TITLE,
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        val launchIntent = if (openDigestChat) {
            NexoUiContract.launchIntent(appContext, NexoUiContract.ACTION_OPEN_CONVERSATION_ID)
                .putExtra(NexoUiContract.EXTRA_CONVERSATION_ID, DIGEST_CONVERSATION_ID)
        } else {
            NexoUiContract.launchIntent(appContext)
        }
        val requestCode = ("digest-notif:${period.name}").hashCode()
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            requestCode,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(appContext, DIGEST_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title.take(100))
            .setContentText(summary.ifBlank { title }.take(200))
            .setStyle(NotificationCompat.BigTextStyle().bigText(fullBody.take(3_500)))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(requestCode, notification)
        true
    }.getOrDefault(false)

    companion object {
        const val DIGEST_CONVERSATION_ID = "nexo_proactive_digest_feed"
        const val DIGEST_CONVERSATION_TITLE = "晨晚报简报"
        const val DIGEST_NOTIFICATION_CHANNEL_ID = "nexo-proactive-digest"
    }
}

/**
 * Read-only context adapter reusing Android [CalendarContract.Instances],
 * [PersonalContextQueryService] / [PersonalContextSources] (when Root + ColorOS DMP are available),
 * and local [NexoAutomationDatabase] tasks. Never performs writes or external egress.
 */
internal class DefaultProactiveContextDataSource(context: Context) : ProactiveContextDataSource {
    private val appContext = context.applicationContext ?: context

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
            NexoAutomationDatabase.get(appContext).agentTaskDao().definitionsNow().count { it.enabled }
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
            val taskDao = NexoAutomationDatabase.get(appContext).agentTaskDao()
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
            val convDao = NexoDatabase.get(appContext).conversationDao()
            val todayConvs = convDao.conversationIndex()
                .filter { it.updatedAt >= startOfDayMs && it.id != DefaultProactiveDigestDelivery.DIGEST_CONVERSATION_ID }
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

    private fun queryDmpSource(sourceId: String, startMs: Long, endMs: Long, limit: Int = 10): JSONArray {
        if (!RootAccess.isGranted || !AgentToolCapabilities.isColorOsDevice()) return JSONArray()
        if (PersonalContextSources.find(sourceId) == null) return JSONArray()
        return tryProactiveSource {
            BoundedRootCommandExecutor(AndroidAgentLogger).use { root ->
                val service = PersonalContextQueryService(
                    RootDmpQueryTransport(root, DeviceToolContract.appUserId(appContext)),
                )
                val args = JSONObject()
                    .put("action", "search")
                    .put("source", sourceId)
                    .put("start_time", isoUtc(startMs))
                    .put("end_time", isoUtc(endMs))
                    .put("sort", "oldest")
                    .put("limit", limit)
                val result = service.execute(args)
                if (result.optBoolean("ok")) result.optJSONArray("items") ?: JSONArray() else JSONArray()
            }
        }.getOrDefault(JSONArray())
    }

    private fun isoUtc(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
}
