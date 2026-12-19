package io.github.mangi.nexo.agent.accessibility

import android.content.ComponentName
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

enum class AccessibilityConnectionStatus { CONNECTED, DISCONNECTED, DISABLED, UNKNOWN }

class AccessibilityHealthMonitor(
    private val serviceClass: Class<out android.accessibilityservice.AccessibilityService>,
    private val changesUri: (Context) -> android.net.Uri,
) {
    fun configured(context: Context): Boolean? = try {
        val resolver = context.contentResolver
        val enabled = Settings.Secure.getInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        enabled && containsService(
            Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            ComponentName(context, serviceClass),
        )
    } catch (_: RuntimeException) {
        null
    }

    fun containsService(services: String?, expected: ComponentName): Boolean =
        services.orEmpty().split(':').any { ComponentName.unflattenFromString(it.trim()) == expected }

    fun classify(connected: Boolean, configured: Boolean?): AccessibilityConnectionStatus = when {
        connected -> AccessibilityConnectionStatus.CONNECTED
        configured == true -> AccessibilityConnectionStatus.DISCONNECTED
        configured == false -> AccessibilityConnectionStatus.DISABLED
        else -> AccessibilityConnectionStatus.UNKNOWN
    }

    fun observeChanges(context: Context, history: Flow<*>) = callbackFlow {
        val resolver = context.applicationContext.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { trySend(Unit) }
        }
        // 某些 ROM 拒绝订阅时仍保留生命周期和页面 ON_RESUME 刷新。
        try {
            listOf(Settings.Secure.ACCESSIBILITY_ENABLED, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .forEach { resolver.registerContentObserver(Settings.Secure.getUriFor(it), false, observer) }
            resolver.registerContentObserver(changesUri(context), false, observer)
        } catch (_: RuntimeException) {
            runCatching { resolver.unregisterContentObserver(observer) }
        }
        val historyJob = launch { history.collect { trySend(Unit) } }
        trySend(Unit)
        awaitClose {
            historyJob.cancel()
            runCatching { resolver.unregisterContentObserver(observer) }
        }
    }.conflate().flowOn(Dispatchers.IO)
}
