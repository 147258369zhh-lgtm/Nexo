package io.github.mangi.nexo.fork.tasks

import android.content.Context
import io.github.mangi.nexo.storage.withTransaction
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
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.WebToolsRuntimeConfig
import io.github.mangi.nexo.data.repository.WebToolsSettingsRepository
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

internal fun digestTopicProvider(context: Context): DigestTopicBriefingProvider {
    val appContext = context.applicationContext ?: context
    return WebDigestTopicBriefingProvider<AgentWebTools>(
        openClient = {
            val client = AgentHttpClient.client.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .callTimeout(8, TimeUnit.SECONDS)
                .build()
            val resolvedConfig = tryProactiveSource {
                WebToolsSettingsRepository.resolveRuntimeConfig(appContext)
            }.getOrNull() ?: WebToolsRuntimeConfig()
            AgentWebTools(
                renderer = io.github.mangi.nexo.agent.web.UbuntuPageRenderer(appContext),
                transport = WebHttpTransport(client),
                runtimeConfig = { resolvedConfig },
            )
        },
        execute = AgentWebTools::execute,
    )
}

internal val proactiveNotifications = ProactiveNotifications(R.drawable.ic_notification) { context, conversationId ->
    if (conversationId != null) {
        NexoUiContract.launchIntent(context, NexoUiContract.ACTION_OPEN_CONVERSATION_ID)
            .putExtra(NexoUiContract.EXTRA_CONVERSATION_ID, conversationId)
    } else {
        NexoUiContract.launchIntent(context)
    }
}

internal fun digestDelivery(context: Context, automatic: Boolean = true) =
    DefaultProactiveDigestDelivery(context, automatic, proactiveNotifications) { app, write ->
        val db = NexoDatabase.get(app)
        db.withTransaction { write(db.conversationDao()) }
    }

internal fun productionDigestDelivery(context: Context, automatic: Boolean): ProactiveDigestDelivery {
    val notifications = ProactiveNotifications(R.drawable.ic_notification) { app, _ ->
        NexoUiContract.launchIntent(app, NexoUiContract.ACTION_OPEN_PROACTIVE_ASSISTANT)
    }
    val legacy = DefaultProactiveDigestDelivery(context, automatic, notifications) { app, write ->
        val db = NexoDatabase.get(app)
        db.withTransaction { write(db.conversationDao()) }
    }
    return object : ProactiveDigestDelivery by legacy {
        override val supportsDedicatedChat = false

        override suspend fun deliverToDedicatedChat(
            period: ProactiveDigestPeriod, title: String, markdownBody: String, nowMs: Long,
        ): Boolean = false

        override fun postDigestNotification(
            period: ProactiveDigestPeriod, title: String, summary: String, fullBody: String, openDigestChat: Boolean,
        ): Boolean = legacy.postDigestNotification(period, title, summary, fullBody, false)
    }
}

internal class DeviceProactiveContext(context: Context) : DefaultProactiveContextDataSource(
    context,
    triggers = AutomationTriggers,
    conversations = { NexoDatabase.get(it).conversationDao() },
    digestConversationId = DefaultProactiveDigestDelivery.DIGEST_CONVERSATION_ID,
) {
    override fun queryDmpSource(sourceId: String, startMs: Long, endMs: Long, limit: Int): JSONArray {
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
