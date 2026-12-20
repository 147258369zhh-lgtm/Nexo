package io.github.mangi.nexo.fork.tasks

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import org.json.JSONObject

enum class GeofencePermissionState {
    READY,
    MISSING_FINE_LOCATION,
    MISSING_BACKGROUND_LOCATION,
}

/**
 * Play-Services-free Android native OS proximity alert / geofence wrapper over
 * [LocationManager.addProximityAlert]. Works alongside existing polling in the automation monitor
 * and dispatches wake-ups via explicit non-exported system receiver intents.
 */
class AutomationGeofences(
    private val receiver: Class<out BroadcastReceiver>,
    private val storage: (Context) -> AutomationEventStore,
    private val dispatch: (Context, AutomationTrigger, String, JSONObject) -> Unit,
) {
    companion object {
        const val ACTION_PROXIMITY_ALERT = "io.github.zhh_lgtm.nexo.PROACTIVE_PROXIMITY_ALERT"
        const val EXTRA_TRIGGER_ID = "proactive_geofence_trigger_id"
        const val EXTRA_TRIGGER_TYPE = "proactive_geofence_trigger_type"

        private const val EXTRA_SOURCE_DIGEST = "proactive_geofence_source_digest"
        private const val REQUEST_CODE_SALT = 0x51A7
        private const val MAX_ACTIVE_GEOFENCES = 20
        private const val MIN_RADIUS_METERS = 50f
        private const val MAX_RADIUS_METERS = 50_000f
    }

    private data class RegisteredGeofence(
        val triggerId: String,
        val signature: String,
        val pendingIntent: PendingIntent,
    )

    private val lock = Any()
    private val active = linkedMapOf<String, RegisteredGeofence>()
    @Volatile
    private var lastPermissionState: GeofencePermissionState = GeofencePermissionState.MISSING_FINE_LOCATION

    fun permissionState(context: Context): GeofencePermissionState {
        val app = context.applicationContext ?: context
        val fine = ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (!fine) return GeofencePermissionState.MISSING_FINE_LOCATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val background = ContextCompat.checkSelfPermission(
                app,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
            if (!background) return GeofencePermissionState.MISSING_BACKGROUND_LOCATION
        }
        return GeofencePermissionState.READY
    }

    fun lastPermissionState(): GeofencePermissionState = lastPermissionState

    /**
     * `LocationManager.addProximityAlert` requires `ACCESS_FINE_LOCATION` (coarse-only is rejected)
     * plus `ACCESS_BACKGROUND_LOCATION` on API 29+ for background geofence delivery.
     */
    fun hasLocationPermission(context: Context): Boolean =
        permissionState(context) == GeofencePermissionState.READY

    fun activeCount(): Int = synchronized(lock) { active.size }

    /**
     * Reconciles OS proximity alerts against enabled `LOCATION_ENTER` / `LOCATION_EXIT` triggers.
     * Safe to call repeatedly; degrades silently when location permission is not granted.
     */
    @SuppressLint("MissingPermission")
    suspend fun syncGeofences(context: Context): Int {
        val app = context.applicationContext ?: context
        val permState = permissionState(app)
        lastPermissionState = permState
        if (permState != GeofencePermissionState.READY) {
            AndroidAgentLogger.warn("Proactive geofence sync blocked: permissionState=${permState.name}")
            removeAll(app)
            return 0
        }
        val locationManager = app.getSystemService(LocationManager::class.java) ?: return 0
        val db = storage(app)
        val enabledDefs = db.tasks.definitionsNow()
            .filter { it.enabled }
            .mapTo(hashSetOf()) { it.id }
        val locationTriggers = db.triggers.all()
            .filter { trigger ->
                trigger.enabled &&
                    trigger.definitionId in enabledDefs &&
                    (trigger.type == AutomationTrigger.LOCATION_ENTER.name ||
                        trigger.type == AutomationTrigger.LOCATION_EXIT.name)
            }
            .take(MAX_ACTIVE_GEOFENCES)

        return syncTriggerList(app, locationManager, locationTriggers)
    }

    @SuppressLint("MissingPermission")
    internal fun syncTriggerList(
        context: Context,
        locationManager: LocationManager,
        triggers: List<AutomationTriggerEntity>,
    ): Int {
        val app = context.applicationContext ?: context
        val permState = permissionState(app)
        lastPermissionState = permState
        if (permState != GeofencePermissionState.READY) {
            AndroidAgentLogger.warn("Proactive geofence registration skipped: permissionState=${permState.name}")
            removeAll(app, locationManager)
            return 0
        }
        val desiredById = linkedMapOf<String, Pair<AutomationTriggerEntity, LocationAutomationConfig>>()
        for (trigger in triggers.take(MAX_ACTIVE_GEOFENCES)) {
            val config = runCatching { LocationAutomationConfig.parse(trigger.source) }.getOrNull() ?: continue
            desiredById[trigger.id] = trigger to config
        }

        synchronized(lock) {
            val staleIds = active.keys.filterNot { it in desiredById }
            for (staleId in staleIds) {
                active.remove(staleId)?.let { entry ->
                    runCatching { locationManager.removeProximityAlert(entry.pendingIntent) }
                    runCatching { entry.pendingIntent.cancel() }
                }
            }

            for ((id, pair) in desiredById) {
                val (trigger, config) = pair
                val signature = "${trigger.type}:${config.encode()}"
                val current = active[id]
                if (current != null && current.signature == signature) continue

                if (current != null) {
                    runCatching { locationManager.removeProximityAlert(current.pendingIntent) }
                    runCatching { current.pendingIntent.cancel() }
                    active.remove(id)
                }

                val pendingIntent = buildPendingIntent(app, trigger)
                val radius = config.radiusMeters.toFloat().coerceIn(MIN_RADIUS_METERS, MAX_RADIUS_METERS)
                val registered = runCatching {
                    locationManager.addProximityAlert(
                        config.latitude,
                        config.longitude,
                        radius,
                        -1L,
                        pendingIntent,
                    )
                    true
                }.onFailure { err ->
                    runCatching { pendingIntent.cancel() }
                    AndroidAgentLogger.warn("Proximity alert registration skipped: type=${err.safeLogType()}")
                }.getOrDefault(false)

                if (registered) {
                    active[id] = RegisteredGeofence(id, signature, pendingIntent)
                }
            }
            return active.size
        }
    }

    fun removeAll(
        context: Context,
        locationManager: LocationManager? = context.applicationContext?.getSystemService(LocationManager::class.java),
    ) {
        synchronized(lock) {
            for (entry in active.values) {
                runCatching { locationManager?.removeProximityAlert(entry.pendingIntent) }
                runCatching { entry.pendingIntent.cancel() }
            }
            active.clear()
        }
    }

    /**
     * Handles an OS proximity alert broadcast received by system receiver.
     */
    fun handleProximityIntent(
        context: Context,
        intent: Intent,
        dispatcher: (Context, AutomationTrigger, String, JSONObject) -> Unit = dispatch,
    ): Boolean {
        if (intent.action != ACTION_PROXIMITY_ALERT) return false
        val triggerId = intent.getStringExtra(EXTRA_TRIGGER_ID)?.trim().orEmpty()
        if (triggerId.isEmpty()) return false
        @Suppress("DEPRECATION")
        val entering = intent.extras?.get(LocationManager.KEY_PROXIMITY_ENTERING) as? Boolean ?: return false
        val type = if (entering) AutomationTrigger.LOCATION_ENTER else AutomationTrigger.LOCATION_EXIT
        val expectedType = intent.getStringExtra(EXTRA_TRIGGER_TYPE)?.trim().orEmpty()
        if (expectedType.isNotEmpty() && expectedType != type.name) return false
        val now = System.currentTimeMillis()
        val payload = JSONObject()
            .put("triggerId", triggerId)
            .put("entering", entering)
            .put("proximityAlert", true)
            .put("observedAt", now)
            .put("sourceDigest", intent.getStringExtra(EXTRA_SOURCE_DIGEST))
        val key = "proximity:$triggerId:${type.name}:${now / 30_000L}"
        dispatcher(context.applicationContext ?: context, type, key, payload)
        return true
    }

    private fun buildPendingIntent(
        context: Context,
        trigger: AutomationTriggerEntity,
    ): PendingIntent {
        val triggerId = trigger.id
        val triggerType = trigger.type
        // Explicit internal component Intent satisfies Android 14+ PendingIntent.FLAG_MUTABLE rules.
        val intent = Intent(context, receiver)
            .setAction(ACTION_PROXIMITY_ALERT)
            .putExtra(EXTRA_TRIGGER_ID, triggerId)
            .putExtra(EXTRA_TRIGGER_TYPE, triggerType)
            .putExtra(EXTRA_SOURCE_DIGEST, automationSourceDigest(trigger))
            .setIdentifier(trigger.id)
        val requestCode = (triggerId.hashCode() xor REQUEST_CODE_SALT) and 0x7FFFFFFF
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
    }
}
