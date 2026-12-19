package io.github.mangi.nexo.fork.tasks

import io.github.mangi.nexo.fork.tasks.AgentTaskCoordinator.Companion.MATCH_WINDOW
import android.app.AppOpsManager
import android.app.KeyguardManager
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
import android.os.Looper
import android.os.Process
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID
import kotlin.coroutines.resume

class AutomationEventStore(
    internal val owner: androidx.room.RoomDatabase,
    internal val tasks: AgentTaskDao,
    internal val triggers: AutomationTriggerDao,
    internal val repository: () -> AutomationRepository,
) {
    // A delayed scan or I/O failure cannot restore a deleted rule or overwrite a newer observation.
    internal suspend fun saveIfCurrent(snapshot: AutomationTriggerEntity, update: AutomationTriggerEntity) {
        owner.withTransaction {
            if (triggers.get(snapshot.id) == snapshot) triggers.save(update)
        }
    }
}

open class AutomationTriggerEngine(
    internal val storage: (Context) -> AutomationEventStore,
    private val events: () -> AutomationEventRouter,
) {

    @Volatile private var cachedLocation: Location? = null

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

    suspend fun poll(context: Context, eventType: String? = null, eventKey: String = "", eventPayload: JSONObject = JSONObject(), eventAt: Long? = null) {
        val store = storage(context)
        val dao = store.tasks
        val triggers = store.triggers
        val state = state(context)
        val enabledTriggers = triggers.all().filter { it.enabled }
        val ingress = events()
        ingress.syncActiveTriggerHints(enabledTriggers)
        ingress.ensureHookTelemetryListenerRegistered()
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
                store.saveIfCurrent(trigger, trigger.copy(detail = listOfNotNull("触发检查失败，请检查目录授权或配置", reason).joinToString("：")))
            }
        }
        reconcileCombinations(context, enabledTriggers, state)
    }

    suspend fun pollTaskCompletion(context: Context, trigger: AutomationTriggerEntity, state: AutomationState) {
        val db = storage(context)
        val desired = if (trigger.type == AutomationTrigger.TASK_SUCCEEDED.name) AgentTaskState.SUCCEEDED else AgentTaskState.FAILED
        if (TaskDependencyConfig.isConfig(trigger.source)) {
            pollTaskDependencies(context, trigger, state, TaskDependencyConfig.parse(trigger.source), desired)
            return
        }
        val completed = db.tasks.runsForDefinition(trigger.source).filter { it.state == desired }
        val frontier = TaskCompletionCursor.parse(trigger.cursor)
            ?: completed.firstOrNull { it.id == trigger.cursor }?.let { TaskCompletionCursor.legacy(it, completed) }
            ?: if (trigger.cursor.isBlank()) TaskCompletionCursor(0, emptySet()) else {
                // A deleted legacy cursor cannot establish which surviving history was consumed.
                db.owner.withTransaction {
                    val current = db.triggers.get(trigger.id)
                    if (current != null && current == trigger) db.triggers.save(current.copy(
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
            db.owner.withTransaction {
                val current = db.triggers.get(trigger.id)
                if (current != null && current == trigger) db.triggers.save(current.copy(cursor = frontier.encode()))
            }
        }
    }

    /** Fast path used by the foreground monitor so app-open triggers do not wait for the minute scan. */
    suspend fun pollAppOpenTriggers(context: Context) {
        val db = storage(context)
        val triggers = db.triggers.all().filter { trigger ->
            trigger.enabled && trigger.type == AutomationTrigger.APP_OPENED.name
        }
        if (triggers.isEmpty()) return
        val state = state(context)
        triggers.forEach { trigger ->
            if (db.tasks.definition(trigger.definitionId)?.enabled != true) return@forEach
            try {
                pollAppOpened(context, trigger, state)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                db.saveIfCurrent(trigger,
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

    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        return appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
        ) == AppOpsManager.MODE_ALLOWED
    }

    suspend fun pollBattery(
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

    suspend fun pollLocation(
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
            if (alertTriggerId != trigger.id || eventPayload.opt("entering") !is Boolean) return
            if (eventPayload.has("sourceDigest") &&
                eventPayload.optString("sourceDigest") != automationSourceDigest(trigger)) return
            val entering = eventPayload.getBoolean("entering")
            val expectedMatches = (type == AutomationTrigger.LOCATION_ENTER && entering) ||
                (type == AutomationTrigger.LOCATION_EXIT && !entering)
            if (eventType == type.name && expectedMatches) {
                val key = eventKey.ifBlank { "proximity:${trigger.id}:${type.name}:${eventAt ?: System.currentTimeMillis()}" }
                val receipt = JSONObject(eventPayload.toString()).apply { remove("sourceDigest") }
                fireEdge(context, trigger, key, receipt, state, observedAt = eventAt)
            } else if (trigger.cursor.edgeState() == true) {
                val detail = if (entering) "已进入区域（地理围栏）" else "已离开区域（地理围栏）"
                saveEdgeObservation(context, trigger, false, detail)
            }
            return
        }
        val area = LocationAutomationConfig.parse(trigger.source)
        val location = currentLocation(context)
        if (location == null) {
            storage(context).saveIfCurrent(trigger,
                trigger.copy(detail = "等待定位；请开启位置权限与定位服务"),
            )
            return
        }
        val inside = AutomationLocationPolicy.isInside(location, area)
        if (inside == null) {
            storage(context).saveIfCurrent(trigger, trigger.copy(detail = "等待更准确的定位，区域边界未确认"))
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

    suspend fun currentLocation(context: Context): Location? {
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

    private fun String.edgeState(): Boolean? = when {
        startsWith("true:") -> true
        startsWith("false:") -> false
        else -> toBooleanStrictOrNull()
    }

    private suspend fun saveEdgeObservation(context: Context, snapshot: AutomationTriggerEntity, matched: Boolean, detail: String) {
        val db = storage(context)
        db.owner.withTransaction {
            val dao = db.triggers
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
        fire(context, snapshot, eventKey, payload, state, "true:${eventDigest(eventKey.toByteArray())}", observedAt = observedAt)

    suspend fun fire(context: Context, snapshot: AutomationTriggerEntity, eventKey: String, payload: JSONObject,
        state: AutomationState, nextCursor: String, observedAt: Long? = null): Boolean {
        val db = storage(context)
        val dao = db.tasks
        val definition = dao.definition(snapshot.definitionId) ?: return false
        val spec = AutomationSpec.parse(definition.policyJson)
        val nowBeforeEvaluation = System.currentTimeMillis()
        if (observedAt != null && nowBeforeEvaluation - observedAt !in 0..MATCH_WINDOW) return false
        val evaluated = conditionState(context, spec.condition, state)
        return db.owner.withTransaction {
            val trigger = db.triggers.get(snapshot.id) ?: return@withTransaction false
            val current = dao.definition(trigger.definitionId) ?: return@withTransaction false
            val now = System.currentTimeMillis()
            if (!trigger.enabled || !current.enabled || current != definition || !trigger.sameRule(snapshot) ||
                trigger.cursor != snapshot.cursor || trigger.cursor == nextCursor) return@withTransaction false
            if (observedAt != null && now - observedAt !in 0..MATCH_WINDOW) return@withTransaction false
            if (now - trigger.lastFiredAt < trigger.cooldownSeconds * 1000L) return@withTransaction false
            val siblings = db.triggers.forDefinition(current.id).filter { it.enabled }
            val schedule = dao.schedulesNow().firstOrNull { it.definitionId == current.id && !it.paused }
            val localPayload = if (payload.has(AutomationNotificationPrivacy.SENSITIVE)) {
                JSONObject(payload.toString()).apply { remove(AutomationNotificationPrivacy.SENSITIVE) }
            } else payload
            val eval = DeterministicConditionEvaluator.evaluate(spec.condition, evaluated, localPayload, now)
            if (!eval.matched && spec.condition.skipOnUnmet && siblings.size <= 1 && schedule == null) {
                db.triggers.save(trigger.copy(cursor = nextCursor, detail = "条件未满足，0 Token 跳过：${eval.reason.orEmpty()}"))
                return@withTransaction false
            }
            val receipt = AutomationNotificationPrivacy.forStorage(trigger.type, payload, spec)
            if (siblings.size > 1 || schedule != null || trigger.type != AutomationTrigger.STATE.name && !eval.matched) {
                val at = observedAt ?: now
                val matchedAt = at.takeIf { now - it in 0..MATCH_WINDOW }
                val changed = trigger.copy(cursor = nextCursor, matchedAt = matchedAt,
                    matchedPayload = receipt.toString().takeIf { matchedAt != null && it.length <= 8192 },
                    detail = "事件已匹配，等待其他条件")
                db.triggers.save(changed)
                tryCombined(db, current, schedule, siblings.map { if (it.id == changed.id) changed else it }, spec,
                    evaluated, now)
                return@withTransaction true
            }
            if (limitReached(db, current, spec, now)) {
                db.triggers.save(trigger.copy(detail = "已达到每日事件运行上限")); return@withTransaction false
            }
            val runId = UUID.randomUUID().toString()
            val inserted = dao.insertRunIfAbsent(AgentTaskRunEntity(id = runId, definitionId = current.id,
                scheduleId = null, scheduledFor = now, attempt = 1, idempotencyKey = "event:${trigger.id}:${eventDigest(eventKey.toByteArray())}",
                state = AgentTaskState.QUEUED, createdAt = now, updatedAt = now))
            db.triggers.save(trigger.copy(cursor = nextCursor, lastFiredAt = now, detail = "已触发"))
            if (inserted >= 0) dao.appendEvent(runId, "TRIGGER", receipt.put("type", trigger.type).toString(), now)
            true
        }
    }

    suspend fun reconcileCombinations(context: Context, enabled: List<AutomationTriggerEntity>, state: AutomationState) {
        if (enabled.isEmpty()) return
        val db = storage(context)
        val dao = db.tasks
        val now = System.currentTimeMillis()
        val candidates = db.triggers.all().filter { it.enabled && it.matchedAt != null }
        val due = dao.schedulesNow().filter { !it.paused && it.nextRunAt?.let { at -> at <= now } == true }
            .associateBy { it.definitionId }
        val pending = candidates.mapTo(mutableSetOf()) { it.definitionId }
        (pending + due.keys.intersect(enabled.mapTo(mutableSetOf()) { it.definitionId })).forEach { id ->
            val definition = dao.definition(id)?.takeIf { it.enabled } ?: return@forEach
            val spec = AutomationSpec.parse(definition.policyJson)
            val evaluated = if (candidates.any { it.definitionId == id && now - (it.matchedAt ?: 0) in 0..MATCH_WINDOW })
                conditionState(context, spec.condition, state) else state
            db.owner.withTransaction {
                val current = dao.definition(id)?.takeIf { it.enabled && it == definition }
                    ?: return@withTransaction
                val rows = db.triggers.forDefinition(id).filter { it.enabled }
                if (rows.isEmpty()) return@withTransaction
                val schedule = dao.schedulesNow().firstOrNull { it.definitionId == id && !it.paused }
                tryCombined(db, current, schedule, rows, spec, evaluated, System.currentTimeMillis())
            }
        }
    }
}

internal fun AutomationTriggerEntity.sameRule(other: AutomationTriggerEntity): Boolean =
    id == other.id && definitionId == other.definitionId && type == other.type && source == other.source &&
        extension == other.extension && enabled == other.enabled && cooldownSeconds == other.cooldownSeconds

internal fun eventDigest(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

fun automationSourceDigest(trigger: AutomationTriggerEntity): String =
    eventDigest("${trigger.type}:${trigger.source}".toByteArray())
