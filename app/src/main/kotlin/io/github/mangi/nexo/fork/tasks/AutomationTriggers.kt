package io.github.mangi.nexo.fork.tasks

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.*
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import androidx.work.*
import io.github.mangi.nexo.agent.skill.skillRevision
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal object AutomationTriggers {
    internal const val MATCH_WINDOW = 5L * 60_000
    @Volatile private var cachedLocation: Location? = null
    private val clockChangeLock = Mutex()
    // This is the scheduler's disposable wake-up, not a task execution chain.
    private const val NEXT_DEADLINE_WORK_NAME = "nexo_agent_task_next_deadline"

    internal suspend fun rescheduleAfterClockChange(context: Context, wallClockChanged: Boolean): Unit =
        clockChangeLock.withLock {
            val dao = AgentTaskDatabase.get(context).agentTaskDao()
            if (dao.executingCount() > 0) {
                // A wall-clock jump can make a live lease look expired. Update the calendar
                // alarm, but don't accelerate a fallback wake that runs lease recovery.
                ExactTaskAlarm.sync(context, dao.earliestNextRunAt()?.takeIf { it > System.currentTimeMillis() })
                return@withLock
            }
            if (wallClockChanged) {
                val manager = WorkManager.getInstance(context)
                val pending = manager.getWorkInfosForUniqueWork(NEXT_DEADLINE_WORK_NAME)
                    .get(5, TimeUnit.SECONDS)
                // The epoch tag may still match, but the OS job's relative delay was armed
                // against the old clock. Invalidate only the pending deadline by ID.
                pending.filter { it.state == WorkInfo.State.ENQUEUED && AgentTaskDeadlineWorker::class.java.name in it.tags }
                    .forEach { manager.cancelWorkById(it.id).result.get(5, TimeUnit.SECONDS) }
            }
            // Calendar rules retain their stored zone and cursor; normal missed-run policy
            // still handles any due slots. Never run a recovery tick from this broadcast.
            AgentTaskWorkScheduler.refreshNextDeadline(context)
        }

    @Suppress("DEPRECATION")
    suspend fun conditionState(context: Context, condition: AutomationCondition, base: AutomationState = state(context)): AutomationState {
        if (!condition.usesLocation() && !condition.usesWifiName()) return base
        val ssid = if (condition.usesWifiName()) runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            if (cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) null
            else context.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                .connectionInfo?.ssid?.removeSurrounding("\"")?.takeUnless { it == "<unknown ssid>" || it.isBlank() }
        }.getOrNull() else base.wifiSsid
        val location = if (condition.usesLocation() && base.location?.let { AutomationLocationPolicy.isRecent(it) } != true) currentLocation(context) else base.location
        return base.copy(location = location, wifiSsid = ssid)
    }

    fun state(context: Context): AutomationState {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) ?: 0
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val cap = cm.getNetworkCapabilities(cm.activeNetwork)
        val audio = context.getSystemService(AudioManager::class.java)
        val headset = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
            device.type in setOf(
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_HEARING_AID,
            )
        }
        return AutomationState(status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL,
            cap?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            !context.getSystemService(KeyguardManager::class.java).isDeviceLocked,
            level * 100 / scale,
            headset = headset,
            airplaneMode = Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1,
        )
    }

    fun signal(context: Context, type: AutomationTrigger, key: String, payload: JSONObject = JSONObject()) {
        val work = OneTimeWorkRequestBuilder<AgentTaskWorker>()
            .setInputData(workDataOf(
                "eventType" to type.name,
                "eventAt" to System.currentTimeMillis(),
                "eventKey" to key.take(200),
                "eventPayload" to payload.toString().take(8_192),
            ))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("automation-event-${type.name}-${skillRevision(key.toByteArray()).take(20)}", ExistingWorkPolicy.KEEP, work)
    }

    suspend fun poll(context: Context, eventType: String? = null, eventKey: String = "", eventPayload: JSONObject = JSONObject(), eventAt: Long? = null) {
        val db = AgentTaskDatabase.get(context); val dao = db.agentTaskDao(); val triggers = db.triggerDao()
        val state = state(context)
        val enabledTriggers = triggers.all().filter { it.enabled }
        AutomationEventIngress.syncActiveTriggerHints(enabledTriggers)
        AutomationEventIngress.ensureHookTelemetryListenerRegistered()
        for (trigger in enabledTriggers) {
            val definition = dao.definition(trigger.definitionId) ?: continue
            if (!definition.enabled) continue
            val type = runCatching { AutomationTrigger.valueOf(trigger.type) }.getOrNull() ?: continue
            try {
                when (type) {
                    AutomationTrigger.FILE_CREATED, AutomationTrigger.FILE_CHANGED -> pollFiles(context, trigger, type, state)
                    AutomationTrigger.TASK_SUCCEEDED, AutomationTrigger.TASK_FAILED -> pollTaskCompletion(context, trigger, state)
                    AutomationTrigger.STATE -> {
                        val condition = AutomationSpec.parse(definition.policyJson).condition
                        val stateForRule = conditionState(context, condition, state)
                        val eval = DeterministicConditionEvaluator.evaluate(condition, stateForRule, eventPayload)
                        val mismatch = if (eval.matched) null else eval.reason ?: "设备条件未满足"
                        if (mismatch != null && (trigger.cursor.edgeState() != false || trigger.detail != mismatch))
                            saveEdgeObservation(context, trigger, false, mismatch)
                        else if (mismatch == null && trigger.cursor.edgeState() != true)
                            fireEdge(context, trigger, UUID.randomUUID().toString(), JSONObject(), stateForRule)
                    }
                    AutomationTrigger.BATTERY_ABOVE, AutomationTrigger.BATTERY_BELOW ->
                        pollBattery(trigger, type, state, context)
                    AutomationTrigger.LOCATION_ENTER, AutomationTrigger.LOCATION_EXIT ->
                        pollLocation(trigger, type, state, context, eventType, eventKey, eventPayload, eventAt)
                    AutomationTrigger.APP_OPENED -> pollAppOpened(context, trigger, state)
                    AutomationTrigger.CHARGING, AutomationTrigger.CHARGING_STOPPED,
                    AutomationTrigger.NETWORK, AutomationTrigger.UNLOCKED,
                    AutomationTrigger.HEADSET_CONNECTED, AutomationTrigger.HEADSET_DISCONNECTED,
                    AutomationTrigger.AIRPLANE_MODE_ON, AutomationTrigger.AIRPLANE_MODE_OFF,
                    -> pollEdgeState(context, trigger, type, state, eventKey)
                    else -> if (eventType == type.name && eventKey.isNotBlank() &&
                        AutomationEventMatcher.matches(trigger, type, eventPayload)
                    ) fire(context, trigger, eventKey, JSONObject(eventPayload.toString()), state, eventKey, eventAt)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                val reason = failure.message?.replace(Regex("\\s+"), " ")?.take(160)
                triggers.save(trigger.copy(detail = listOfNotNull("触发检查失败，请检查目录授权或配置", reason).joinToString("：")))
            }
        }
        reconcileCombinations(context, enabledTriggers, state)
    }

    internal suspend fun pollTaskCompletion(context: Context, trigger: AutomationTriggerEntity, state: AutomationState) {
        val db = AgentTaskDatabase.get(context)
        val desired = if (trigger.type == AutomationTrigger.TASK_SUCCEEDED.name) AgentTaskState.SUCCEEDED else AgentTaskState.FAILED
        if (TaskDependencyConfig.isConfig(trigger.source)) {
            pollTaskDependencies(context, trigger, state, TaskDependencyConfig.parse(trigger.source), desired)
            return
        }
        val completed = db.agentTaskDao().runsForDefinition(trigger.source).filter { it.state == desired }
        val frontier = TaskCompletionCursor.parse(trigger.cursor)
            ?: completed.firstOrNull { it.id == trigger.cursor }?.let { TaskCompletionCursor.legacy(it, completed) }
            ?: if (trigger.cursor.isBlank()) TaskCompletionCursor(0, emptySet()) else {
                // A deleted legacy cursor cannot establish which surviving history was consumed.
                db.withTransaction {
                    val current = db.triggerDao().get(trigger.id)
                    if (current?.cursor == trigger.cursor) db.triggerDao().save(current.copy(
                        cursor = TaskCompletionCursor.baseline(completed, System.currentTimeMillis()).encode(),
                        detail = "已重建任务链基线，等待新的完成事件",
                    ))
                }
                return
            }
        val next = completed.filter(frontier::accepts)
            .minWithOrNull(compareBy<AgentTaskRunEntity> { it.finishedAt }.thenBy { it.id })
        if (next != null) {
            fire(context, trigger, next.id,
                JSONObject().put("sourceTask", trigger.source).put("sourceRun", next.id), state, frontier.advance(next).encode())
        } else if (trigger.cursor != frontier.encode()) {
            db.withTransaction {
                val current = db.triggerDao().get(trigger.id)
                if (current?.cursor == trigger.cursor) db.triggerDao().save(current.copy(cursor = frontier.encode()))
            }
        }
    }

    private suspend fun pollTaskDependencies(
        context: Context,
        trigger: AutomationTriggerEntity,
        state: AutomationState,
        config: TaskDependencyConfig,
        desired: AgentTaskState,
    ) {
        val db = AgentTaskDatabase.get(context)
        val dao = db.agentTaskDao()
        val currentConfig = runCatching { JSONObject(trigger.cursor).optString("config") }.getOrNull()
        val cursors = runCatching { JSONObject(trigger.cursor).optJSONObject("sources") }.getOrNull()
        // If a configuration was changed outside the repository, establish a safe baseline first.
        if (currentConfig != config.encode() || cursors == null) {
            val sources = JSONObject()
            config.taskIds.forEach { id ->
                val completed = dao.runsForDefinition(id).filter { it.state == desired }
                sources.put(id, TaskCompletionCursor.baseline(completed, System.currentTimeMillis()).encode())
            }
            val baselineCursor = JSONObject().put("config", config.encode()).put("sources", sources).toString()
            db.withTransaction {
                val live = db.triggerDao().get(trigger.id)
                if (live?.cursor == trigger.cursor) db.triggerDao().save(live.copy(cursor = baselineCursor,
                    detail = "已建立任务依赖基线，等待新的完成事件"))
            }
            return
        }
        val frontiers = linkedMapOf<String, TaskCompletionCursor>()
        val candidates = linkedMapOf<String, AgentTaskRunEntity>()
        for (sourceId in config.taskIds) {
            val completed = dao.runsForDefinition(sourceId).filter { it.state == desired }
            val raw = cursors.optString(sourceId)
            val frontier = TaskCompletionCursor.parse(raw)
                ?: completed.firstOrNull { it.id == raw }?.let { TaskCompletionCursor.legacy(it, completed) }
                ?: run {
                    val reset = JSONObject().put("config", config.encode()).put("sources", JSONObject().apply {
                        config.taskIds.forEach { id -> put(id, TaskCompletionCursor.baseline(
                            dao.runsForDefinition(id).filter { it.state == desired }, System.currentTimeMillis()).encode()) }
                    }).toString()
                    db.withTransaction {
                        val live = db.triggerDao().get(trigger.id)
                        if (live?.cursor == trigger.cursor) db.triggerDao().save(live.copy(cursor = reset, detail = "已重建任务链基线，等待新的完成事件"))
                    }
                    return
                }
            frontiers[sourceId] = frontier
            completed.filter(frontier::accepts).minWithOrNull(compareBy<AgentTaskRunEntity> { it.finishedAt }.thenBy { it.id })
                ?.let { candidates[sourceId] = it }
        }
        val consumed = TaskDependencyConfig.selectCompletions(config.taskIds, candidates, config.mode)
        if (consumed != null) {
            val runIds = consumed.entries.associate { it.key to it.value.id }
            val advanced = JSONObject(cursors.toString()).apply {
                consumed.forEach { (sourceId, run) -> put(sourceId, frontiers.getValue(sourceId).advance(run).encode()) }
            }
            val next = JSONObject().put("config", config.encode()).put("sources", advanced).toString()
            val eventKey = runIds.toSortedMap().entries.joinToString("|") { "${it.key}:${it.value}" }
            val payload = JSONObject().put("sourceRuns", JSONObject(runIds)).put("mode", config.mode.name)
            fire(context, trigger, eventKey, payload, state, next)
        } else {
            val encoded = JSONObject().put("config", config.encode()).put("sources", JSONObject().apply {
                frontiers.forEach { (id, cursor) -> put(id, cursor.encode()) }
            }).toString()
            if (encoded != trigger.cursor) db.withTransaction {
                val live = db.triggerDao().get(trigger.id)
                if (live?.cursor == trigger.cursor) db.triggerDao().save(live.copy(cursor = encoded))
            }
        }
    }

    /** Fast path used by the foreground monitor so app-open triggers do not wait for the minute scan. */
    suspend fun pollAppOpenTriggers(context: Context) {
        val db = AgentTaskDatabase.get(context)
        val triggers = db.triggerDao().all().filter { trigger ->
            trigger.enabled && trigger.type == AutomationTrigger.APP_OPENED.name
        }
        if (triggers.isEmpty()) return
        val state = state(context)
        triggers.forEach { trigger ->
            if (db.agentTaskDao().definition(trigger.definitionId)?.enabled != true) return@forEach
            try {
                pollAppOpened(context, trigger, state)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                db.triggerDao().save(
                    trigger.copy(detail = "应用活动读取失败：${failure.message?.take(120) ?: failure.javaClass.simpleName}"),
                )
            }
        }
    }

    private suspend fun pollEdgeState(
        context: Context,
        trigger: AutomationTriggerEntity,
        type: AutomationTrigger,
        state: AutomationState,
        eventKey: String,
    ) {
        val desired = when (type) {
            AutomationTrigger.CHARGING -> true
            AutomationTrigger.CHARGING_STOPPED -> false
            AutomationTrigger.NETWORK -> true
            AutomationTrigger.UNLOCKED -> true
            AutomationTrigger.HEADSET_CONNECTED -> true
            AutomationTrigger.HEADSET_DISCONNECTED -> false
            AutomationTrigger.AIRPLANE_MODE_ON -> true
            AutomationTrigger.AIRPLANE_MODE_OFF -> false
            else -> return
        }
        val current = when (type) {
            AutomationTrigger.CHARGING, AutomationTrigger.CHARGING_STOPPED -> state.charging
            AutomationTrigger.NETWORK -> state.network
            AutomationTrigger.UNLOCKED -> state.unlocked
            AutomationTrigger.HEADSET_CONNECTED, AutomationTrigger.HEADSET_DISCONNECTED -> state.headset
            AutomationTrigger.AIRPLANE_MODE_ON, AutomationTrigger.AIRPLANE_MODE_OFF -> state.airplaneMode
            else -> false
        }
        val matches = current == desired
        val previous = trigger.cursor.edgeState()
        if (previous == null) {
            saveEdgeObservation(context, trigger, matches, "监听就绪")
        } else if (matches && !previous) {
            fireEdge(
                context,
                trigger,
                eventKey.ifBlank { UUID.randomUUID().toString() },
                JSONObject()
                    .put("headset", state.headset)
                    .put("airplaneMode", state.airplaneMode),
                state,
            )
        } else if (!matches && previous) {
            saveEdgeObservation(context, trigger, false, "等待状态变化")
        }
    }

    private suspend fun pollAppOpened(
        context: Context,
        trigger: AutomationTriggerEntity,
        state: AutomationState,
    ) {
        val dao = AgentTaskDatabase.get(context).triggerDao()
        if (!hasUsageAccess(context)) {
            dao.save(trigger.copy(detail = "等待授予使用情况访问权限"))
            return
        }
        val now = System.currentTimeMillis()
        val cursor = trigger.cursor.toLongOrNull()
        if (cursor == null) {
            dao.save(trigger.copy(cursor = now.toString(), detail = "已建立应用活动基线"))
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
                val latest = dao.get(trigger.id) ?: return
                dao.save(latest.copy(detail = "已记录应用打开事件"))
            }
            return
        }
        dao.save(trigger.copy(cursor = now.toString(), detail = "等待打开指定应用"))
    }

    internal fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        return appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
        ) == AppOpsManager.MODE_ALLOWED
    }

    internal suspend fun pollBattery(
        trigger: AutomationTriggerEntity,
        type: AutomationTrigger,
        state: AutomationState,
        context: Context,
    ) {
        val threshold = AutomationTriggerConfig.batteryThreshold(trigger.source)
        val matches = when (type) {
            AutomationTrigger.BATTERY_ABOVE -> state.battery >= threshold
            AutomationTrigger.BATTERY_BELOW -> state.battery <= threshold
            else -> false
        }
        val previous = trigger.cursor.edgeState()
        if (previous == null) {
            saveEdgeObservation(context, trigger, matches, "基线电量 ${state.battery}% · 阈值 ${threshold}%")
        } else if (matches && !previous) {
            fireEdge(
                context,
                trigger,
                UUID.randomUUID().toString(),
                JSONObject().put("battery", state.battery).put("threshold", threshold),
                state,
            )
        } else if (!matches && previous) {
            saveEdgeObservation(context, trigger, false, "等待电量跨过 ${threshold}%（当前 ${state.battery}%）")
        }
    }

    internal suspend fun pollLocation(
        trigger: AutomationTriggerEntity,
        type: AutomationTrigger,
        state: AutomationState,
        context: Context,
        eventType: String? = null,
        eventKey: String = "",
        eventPayload: JSONObject = JSONObject(),
        eventAt: Long? = null,
    ) {
        if (eventPayload.optBoolean("proximityAlert", false)) {
            val alertTriggerId = eventPayload.optString("triggerId").trim()
            if (alertTriggerId.isNotEmpty() && alertTriggerId != trigger.id) return
            val entering = eventPayload.optBoolean("entering", type == AutomationTrigger.LOCATION_ENTER)
            val expectedMatches = (type == AutomationTrigger.LOCATION_ENTER && entering) ||
                (type == AutomationTrigger.LOCATION_EXIT && !entering)
            if (eventType == type.name && expectedMatches) {
                val key = eventKey.ifBlank { "proximity:${trigger.id}:${type.name}:${eventAt ?: System.currentTimeMillis()}" }
                fireEdge(context, trigger, key, JSONObject(eventPayload.toString()), state, observedAt = eventAt)
            } else if (trigger.cursor.edgeState() == true) {
                val detail = if (entering) "已进入区域（地理围栏）" else "已离开区域（地理围栏）"
                saveEdgeObservation(context, trigger, false, detail)
            }
            return
        }
        val area = LocationAutomationConfig.parse(trigger.source)
        val location = currentLocation(context)
        if (location == null) {
            AgentTaskDatabase.get(context).triggerDao().save(
                trigger.copy(detail = "等待定位；请开启位置权限与定位服务"),
            )
            return
        }
        val inside = AutomationLocationPolicy.isInside(location, area)
        if (inside == null) {
            AgentTaskDatabase.get(context).triggerDao().save(trigger.copy(detail = "等待更准确的定位，区域边界未确认"))
            return
        }
        val distance = FloatArray(1)
        Location.distanceBetween(location.latitude, location.longitude, area.latitude, area.longitude, distance)
        val matches = when (type) {
            AutomationTrigger.LOCATION_ENTER -> inside
            AutomationTrigger.LOCATION_EXIT -> !inside
            else -> false
        }
        val previous = trigger.cursor.edgeState()
        val detail = "距区域 ${distance[0].toInt()} 米 · 半径 ${area.radiusMeters} 米"
        if (previous == null) {
            saveEdgeObservation(context, trigger, matches, detail)
        } else if (matches && !previous) {
            fireEdge(
                context,
                trigger,
                "location:${type.name}:${location.time}:${location.accuracy.toInt()}",
                JSONObject().put("latitude", location.latitude).put("longitude", location.longitude)
                    .put("distanceMeters", distance[0].toInt()),
                state,
            )
        } else if (!matches && previous) {
            saveEdgeObservation(context, trigger, false, detail)
        }
    }

    internal suspend fun currentLocation(context: Context): Location? {
        val fine = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        val manager = context.getSystemService(LocationManager::class.java)
        val providers = buildList {
            if (manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
            if (manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) add(LocationManager.NETWORK_PROVIDER)
            if (isEmpty()) manager.getProviders(true).firstOrNull()?.let(::add)
        }
        if (providers.isEmpty()) return null
        cachedLocation?.takeIf { AutomationLocationPolicy.isRecent(it) }?.let { return it }
        for (provider in providers) {
            val fresh = withTimeoutOrNull(6_000L) {
                suspendCancellableCoroutine<Location?> { continuation ->
                    val listener = LocationListener { location ->
                        if (continuation.isActive) continuation.resume(location)
                    }
                    try {
                        manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                        continuation.invokeOnCancellation { manager.removeUpdates(listener) }
                    } catch (failure: SecurityException) {
                        continuation.resume(null)
                    } catch (failure: IllegalArgumentException) {
                        continuation.resume(null)
                    }
                }
            }
            if (fresh != null && AutomationLocationPolicy.isRecent(fresh)) {
                cachedLocation = fresh
                return fresh
            }
        }
        return manager.getProviders(true).mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        }.filter { AutomationLocationPolicy.isRecent(it) }.maxByOrNull { it.elapsedRealtimeNanos }?.also {
            cachedLocation = it
        }
    }

    private suspend fun pollFiles(context: Context, trigger: AutomationTriggerEntity, type: AutomationTrigger, state: AutomationState) {
        val db = AgentTaskDatabase.get(context); val dao = db.triggerDao()
        val tree = Uri.parse(trigger.source)
        val current = JSONObject()
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_SIZE)
        val pending = ArrayDeque<String>().apply { add(DocumentsContract.getTreeDocumentId(tree)) }
        val visited = hashSetOf<String>()
        var count = 0
        while (pending.isNotEmpty()) {
            val documentId = pending.removeFirst()
            if (!visited.add(documentId)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
            context.contentResolver.query(children, columns, Bundle.EMPTY, null).use { cursor ->
                requireNotNull(cursor) { "目录不可读" }
                while (cursor.moveToNext()) {
                    require(++count <= 2000) { "目录超过 2000 项" }
                    val childId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1).orEmpty()
                    if (cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        pending.add(childId)
                        continue
                    }
                    if (trigger.extension.isNotBlank() && !name.endsWith(".${trigger.extension}", true)) continue
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, childId)
                    current.put(uri.toString(), "${cursor.getLong(3)}:${cursor.getLong(4)}:$name")
                }
            }
        }
        if (trigger.cursor.isEmpty()) { dao.save(trigger.copy(cursor = current.toString(), detail = "已建立目录基线")); return }
        val previous = JSONObject(trigger.cursor)
        // Advance each successfully queued file separately; busy/conditions never discard a pending file.
        for (uri in current.keys().asSequence().toList()) {
            val signature = current.getString(uri)
            if (previous.has(uri) && (type == AutomationTrigger.FILE_CREATED || previous.optString(uri) == signature)) continue
            if (!fire(context, trigger.copy(cursor = previous.toString()), "$uri:$signature", JSONObject().put("fileUri", uri), state,
                    JSONObject(previous.toString()).put(uri, signature).toString())) return
            previous.put(uri, signature)
        }
        previous.keys().asSequence().toList().filterNot(current::has).forEach(previous::remove)
        val latest = dao.get(trigger.id) ?: return
        dao.save(latest.copy(cursor = previous.toString()))
    }

    private fun String.edgeState(): Boolean? = when {
        startsWith("true:") -> true
        startsWith("false:") -> false
        else -> toBooleanStrictOrNull()
    }

    private suspend fun saveEdgeObservation(context: Context, snapshot: AutomationTriggerEntity, matched: Boolean, detail: String) {
        val db = AgentTaskDatabase.get(context)
        db.withTransaction {
            val dao = db.triggerDao()
            val current = dao.get(snapshot.id) ?: return@withTransaction
            if (current != snapshot) return@withTransaction
            val previous = current.cursor.edgeState()
            val cursor = when {
                previous == matched -> current.cursor
                // Distinguish re-arming from an older false snapshot in fire's cursor CAS.
                previous == true && !matched -> "false:${UUID.randomUUID()}"
                else -> matched.toString()
            }
            dao.save(current.copy(cursor = cursor, detail = detail))
        }
    }

    // A boolean cursor says whether the detector is armed, not which occurrence the
    // AND rule consumed. Keep old true/false baselines readable and persist the new edge ID.
    private suspend fun fireEdge(context: Context, snapshot: AutomationTriggerEntity, eventKey: String,
        payload: JSONObject, state: AutomationState, observedAt: Long? = null): Boolean =
        fire(context, snapshot, eventKey, payload, state, "true:${skillRevision(eventKey.toByteArray())}", observedAt = observedAt)

    suspend fun fire(context: Context, snapshot: AutomationTriggerEntity, eventKey: String, payload: JSONObject,
        state: AutomationState, nextCursor: String, observedAt: Long? = null): Boolean {
        val db = AgentTaskDatabase.get(context)
        val dao = db.agentTaskDao()
        val definition = dao.definition(snapshot.definitionId) ?: return false
        val spec = AutomationSpec.parse(definition.policyJson)
        val nowBeforeEvaluation = System.currentTimeMillis()
        if (observedAt != null && nowBeforeEvaluation - observedAt !in 0..MATCH_WINDOW) return false
        val evaluated = conditionState(context, spec.condition, state)
        return db.withTransaction {
            val trigger = db.triggerDao().get(snapshot.id) ?: return@withTransaction false
            val current = dao.definition(trigger.definitionId) ?: return@withTransaction false
            val now = System.currentTimeMillis()
            if (!trigger.enabled || !current.enabled || current.updatedAt != definition.updatedAt ||
                trigger.cursor != snapshot.cursor || trigger.cursor == nextCursor) return@withTransaction false
            if (now - trigger.lastFiredAt < trigger.cooldownSeconds * 1000L) return@withTransaction false
            val siblings = db.triggerDao().forDefinition(current.id).filter { it.enabled }
            val schedule = dao.schedulesNow().firstOrNull { it.definitionId == current.id && !it.paused }
            val eval = DeterministicConditionEvaluator.evaluate(spec.condition, evaluated, payload, now)
            if (!eval.matched && spec.condition.skipOnUnmet && siblings.size <= 1 && schedule == null) {
                db.triggerDao().save(trigger.copy(cursor = nextCursor, detail = "条件未满足，0 Token 跳过：${eval.reason.orEmpty()}"))
                return@withTransaction false
            }
            if (siblings.size > 1 || schedule != null || trigger.type != AutomationTrigger.STATE.name && !eval.matched) {
                val at = observedAt ?: now
                val matchedAt = at.takeIf { now - it in 0..MATCH_WINDOW }
                val changed = trigger.copy(cursor = nextCursor, matchedAt = matchedAt,
                    matchedPayload = payload.toString().takeIf { matchedAt != null && it.length <= 8192 },
                    detail = "事件已匹配，等待其他条件")
                db.triggerDao().save(changed)
                tryCombined(db, current, schedule, siblings.map { if (it.id == changed.id) changed else it }, spec,
                    evaluated, now)
                return@withTransaction true
            }
            if (limitReached(db, current, spec, now)) {
                db.triggerDao().save(trigger.copy(detail = "已达到每日事件运行上限")); return@withTransaction false
            }
            val runId = UUID.randomUUID().toString()
            val inserted = dao.insertRunIfAbsent(AgentTaskRunEntity(id = runId, definitionId = current.id,
                scheduleId = null, scheduledFor = now, attempt = 1, idempotencyKey = "event:${trigger.id}:${skillRevision(eventKey.toByteArray())}",
                state = AgentTaskState.QUEUED, createdAt = now, updatedAt = now))
            db.triggerDao().save(trigger.copy(cursor = nextCursor, lastFiredAt = now, detail = "已触发"))
            if (inserted >= 0) dao.appendEvent(runId, "TRIGGER", payload.put("type", trigger.type).toString(), now)
            true
        }
    }

    private suspend fun limitReached(db: AgentTaskDatabase, definition: AgentTaskDefinitionEntity, spec: AutomationSpec, now: Long) =
        db.agentTaskDao().runsForDefinition(definition.id).count { it.createdAt > now - 86400000 &&
            (it.idempotencyKey.startsWith("event:") || it.idempotencyKey.startsWith("and:")) } >= spec.maxEventRunsPerDay

    internal suspend fun reconcileCombinations(context: Context, enabled: List<AutomationTriggerEntity>, state: AutomationState) {
        if (enabled.isEmpty()) return
        val db = AgentTaskDatabase.get(context)
        val dao = db.agentTaskDao()
        val now = System.currentTimeMillis()
        val candidates = db.triggerDao().all().filter { it.enabled && it.matchedAt != null }
        val due = dao.schedulesNow().filter { !it.paused && it.nextRunAt?.let { at -> at <= now } == true }
            .associateBy { it.definitionId }
        val pending = candidates.mapTo(mutableSetOf()) { it.definitionId }
        (pending + due.keys.intersect(enabled.mapTo(mutableSetOf()) { it.definitionId })).forEach { id ->
            val definition = dao.definition(id)?.takeIf { it.enabled } ?: return@forEach
            val spec = AutomationSpec.parse(definition.policyJson)
            val evaluated = if (candidates.any { it.definitionId == id && now - (it.matchedAt ?: 0) in 0..MATCH_WINDOW })
                conditionState(context, spec.condition, state) else state
            db.withTransaction {
                val current = dao.definition(id)?.takeIf { it.enabled && it.updatedAt == definition.updatedAt }
                    ?: return@withTransaction
                val rows = db.triggerDao().forDefinition(id).filter { it.enabled }
                if (rows.isEmpty()) return@withTransaction
                val schedule = dao.schedulesNow().firstOrNull { it.definitionId == id && !it.paused }
                tryCombined(db, current, schedule, rows, spec, evaluated, System.currentTimeMillis())
            }
        }
    }

    /** Only AND; persist and consume one occurrence of each event in the same transaction as enqueue. */
    private suspend fun tryCombined(db: AgentTaskDatabase, definition: AgentTaskDefinitionEntity,
        schedule: AgentTaskScheduleEntity?, rows: List<AutomationTriggerEntity>, spec: AutomationSpec,
        state: AutomationState, now: Long) {
        val dao = db.agentTaskDao()
        val rule = schedule?.toRule()
        val slot = rule?.let { TaskScheduleCalculator.nextOccurrence(it, now - MATCH_WINDOW - 1) }
            ?.takeIf { it <= now }
        if (schedule?.nextRunAt?.let { it <= now } == true && rule != null) {
            dao.updateSchedule(schedule.copy(nextRunAt = TaskScheduleCalculator.nextOccurrence(rule, now), updatedAt = now))
        }
        val reason = when {
            rows.any { it.matchedAt?.let { at -> now - at in 0..MATCH_WINDOW } != true } -> "等待全部所选事件在 5 分钟内发生"
            schedule != null && (slot == null || rows.any { kotlin.math.abs(it.matchedAt!! - slot) > MATCH_WINDOW }) -> "等待匹配的计划时间"
            else -> spec.condition.mismatch(state)
        }
        if (reason != null) {
            for (row in rows) {
                val at = row.matchedAt?.takeIf { now - it in 0..MATCH_WINDOW }
                if (row.detail != reason || row.matchedAt != at) db.triggerDao().save(row.copy(matchedAt = at, matchedPayload = row.matchedPayload.takeIf { at != null }, detail = reason))
            }
            return
        }
        if (limitReached(db, definition, spec, now)) {
            rows.forEach { db.triggerDao().save(it.copy(matchedAt = null, matchedPayload = null, detail = "已达到每日事件运行上限")) }
            return
        }
        val runId = UUID.randomUUID().toString()
        val key = if (schedule != null) "and:${schedule.id}:$slot" else "and:${definition.id}:" + skillRevision(
            org.json.JSONArray(rows.sortedBy { it.id }.map { org.json.JSONArray().put(it.id).put(it.cursor) }).toString().toByteArray(),
        )
        val inserted = dao.insertRunIfAbsent(AgentTaskRunEntity(id = runId, definitionId = definition.id,
            scheduleId = schedule?.id, scheduledFor = slot ?: now, attempt = 1, idempotencyKey = key,
            state = AgentTaskState.QUEUED, createdAt = now, updatedAt = now))
        if (inserted >= 0) {
            val byTime = rows.sortedByDescending { it.matchedAt }
            val data = byTime.map { row -> JSONObject(row.matchedPayload ?: "{}").put("type", row.type) }
            // Keep the newest file event as the primary file input for the existing one-file importer.
            val primary = data.firstOrNull { it.has("fileUri") } ?: data.first()
            val receipt = JSONObject(primary.toString()).put("matchedEvents", org.json.JSONArray(rows.map { it.type }))
            if (data.size > 1) receipt.put("eventData", org.json.JSONArray(data))
            dao.appendEvent(runId, "TRIGGER", receipt.toString(), now)
        }
        rows.forEach { db.triggerDao().save(it.copy(matchedAt = null, matchedPayload = null, lastFiredAt = now, detail = "全部条件已匹配")) }
    }


}

internal open class AutomationSystemReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        when (action) {
            ProactiveGeofenceHelper.ACTION_PROXIMITY_ALERT -> {
                ProactiveGeofenceHelper.handleProximityIntent(context, intent)
                return
            }
            ProactiveDigestScheduler.ACTION_DIGEST_ALARM -> {
                ProactiveDigestScheduler.triggerImmediateScan(context, manual = false)
                ProactiveDigestScheduler.sync(context)
                return
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                AgentTaskWorkScheduler.ensureScheduled(context)
                ProactiveDigestScheduler.sync(context)
                AutomationMonitorService.restoreIfEnabled(context)
                AutomationTriggers.signal(context, AutomationTrigger.BOOT, "boot:${android.provider.Settings.Global.getInt(context.contentResolver, "boot_count", 0)}")
            }
            Intent.ACTION_MY_PACKAGE_REPLACED,
            android.app.AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                ProactiveDigestScheduler.sync(context)
            }
            else -> return
        }
        val appContext = context.applicationContext
        val pending = goAsync()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            try {
                if (action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED) {
                    AutomationTriggers.rescheduleAfterClockChange(appContext, wallClockChanged = action == Intent.ACTION_TIME_CHANGED)
                } else {
                    AgentTaskWorkScheduler.refreshNextDeadline(appContext)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                io.github.mangi.nexo.core.AndroidAgentLogger.warn("Task deadline restore failed: type=${failure.javaClass.simpleName}")
            } finally { pending.finish() }
        }
    }
}
