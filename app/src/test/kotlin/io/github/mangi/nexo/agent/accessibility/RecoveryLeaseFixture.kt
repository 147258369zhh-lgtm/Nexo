package io.github.mangi.nexo.agent.accessibility

import android.os.SystemClock
import org.robolectric.util.ReflectionHelpers

internal fun simulateRecoveryLease(token: String?) {
    val helper = ReflectionHelpers.getField<Any>(RootAccessibilityRecovery, "helper")
    val lease = token?.let {
        Class.forName("io.github.mangi.nexo.agent.accessibility.AccessibilityRecoveryLease")
            .getDeclaredConstructor(String::class.java, Long::class.javaPrimitiveType)
            .newInstance(it, SystemClock.elapsedRealtime())
    }
    ReflectionHelpers.setField(helper, "lease", lease)
}
