package io.github.mangi.nexo.agent.accessibility

import android.app.Application
import android.content.Context
import android.provider.Settings
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.RootAccessState
import io.github.mangi.nexo.agent.device.RootAccessStatus
import io.github.mangi.nexo.hook.HookModuleControlStore
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AccessibilityRecoveryFixTest {
    private fun clearUserAuthorizedForTesting(context: Context) {
        context.getSharedPreferences("nexo_root_accessibility_recovery", Context.MODE_PRIVATE)
            .edit().remove("user_authorized_accessibility").commit()
        java.io.File(context.filesDir, "nexo_accessibility_user_authorized.flag").delete()
    }

    private val target = "io.github.zhh_lgtm.nexo/io.github.mangi.nexo.agent.accessibility.AgentAccessibilityService"

    @Test
    fun singleServiceRebindSucceedsAndReassertsMasterSwitch() {
        val settings = AospLikeSettings(services = target, enabled = true)
        var completed = false
        val outcome = AccessibilityRebindTransaction(
            settings = settings,
            target = target,
            allowed = { true },
            beginMutation = { true },
            completeMutation = { completed = true; true },
            pause = {
                // Verify AOSP derived master switch off when last service was removed.
                assertEquals("", settings.services)
                assertFalse(settings.enabled)
            },
        ).execute()

        assertEquals(AccessibilityRebindOutcome.REQUESTED, outcome)
        assertTrue(completed)
        assertTrue(settings.enabled)
        assertEquals(target, settings.services)
        assertEquals(listOf("", target), settings.serviceWrites)
        assertEquals(listOf(true), settings.masterWrites)
    }

    @Test
    fun colorOsStrippedServiceIsRestoredWhenUserAuthorized() {
        val settings = AospLikeSettings(services = "other.app/.Helper", enabled = false)
        var completed = false
        val outcome = AccessibilityRebindTransaction(
            settings = settings,
            target = target,
            allowed = { true },
            beginMutation = { true },
            completeMutation = { completed = true; true },
            pause = {},
            userAuthorized = { true },
        ).execute()

        assertEquals(AccessibilityRebindOutcome.REQUESTED, outcome)
        assertTrue(completed)
        assertTrue(settings.enabled)
        assertEquals("other.app/.Helper:$target", settings.services)
        assertEquals(listOf(true), settings.masterWrites)
    }

    @Test
    fun strippedServiceIsNeverEnabledWithoutUserAuthorization() {
        val settings = AospLikeSettings(services = "", enabled = false)
        val outcome = AccessibilityRebindTransaction(
            settings = settings,
            target = target,
            allowed = { true },
            beginMutation = { true },
            completeMutation = { true },
            pause = {},
            userAuthorized = { false },
        ).execute()

        assertEquals(AccessibilityRebindOutcome.NOT_CONFIGURED, outcome)
        assertTrue(settings.serviceWrites.isEmpty())
        assertTrue(settings.masterWrites.isEmpty())
    }

    @Test
    fun recoveryBudgetUsesBoundedCooldownInsteadOfPermanentExhaustion() {
        val budget = AccessibilityRecoveryBudget()
        var now = 1_700_000_000_000L
        assertEquals(0L, budget.acquire(now))
        now += 5_000L
        assertEquals(0L, budget.acquire(now))
        now += 20_000L
        assertEquals(0L, budget.acquire(now))

        // After 3 attempts, enters bounded 60s cooldown instead of permanent null EXHAUSTED lock.
        val wait4 = budget.acquire(now)
        assertNotNull(wait4)
        assertEquals(60_000L, wait4)
        now += 60_000L
        assertEquals(0L, budget.acquire(now))

        // Escalates to 180s and caps at 300s forever without permanent lock.
        assertEquals(180_000L, budget.acquire(now))
        now += 180_000L
        assertEquals(0L, budget.acquire(now))
        assertEquals(300_000L, budget.acquire(now))
        now += 300_000L
        assertEquals(0L, budget.acquire(now))
        assertEquals(300_000L, budget.acquire(now))

        // Reset (e.g. screen-on / foreground / pre-GUI) immediately clears backoff.
        assertTrue(budget.reset())
        assertEquals(0L, budget.acquire(now))
    }

    @Test
    fun rootRecoveryAutoEnablesWhenRootAndUserAuthorizedAndRespectsExplicitOptOut() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("nexo_root_accessibility_recovery", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        clearUserAuthorizedForTesting(context)
        Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")

        val stateField = ReflectionHelpers.getStaticField<MutableStateFlow<RootAccessState>>(RootAccess::class.java, "mutableState")
        val previousRoot = stateField.value
        try {
            stateField.value = RootAccessState(RootAccessStatus.GRANTED, suPresent = true)
            assertFalse(RootAccessibilityRecovery.isEnabled(context))

            // User connects accessibility once -> auto-enables Root recovery and allows recovery even if ColorOS strips it.
            RootAccessibilityRecovery.markUserAuthorized(context)
            assertTrue(RootAccessibilityRecovery.isUserAuthorized(context))
            assertTrue(RootAccessibilityRecovery.isEnabled(context))
            assertTrue(RootAccessibilityRecovery.canRecover(context))

            // Control bundle exposes user_authorized=true to Root helper.
            val token = "11111111-2222-3333-4444-555555555555"
            simulateRecoveryLease(token)
            val bundle = AgentAccessibilityHealthProvider().let { provider ->
                provider.attachInfo(context, android.content.pm.ProviderInfo().apply {
                    authority = AccessibilityProtectionProtocol.HEALTH_AUTHORITY
                })
                org.robolectric.shadows.ShadowBinder.setCallingUid(android.os.Process.ROOT_UID)
                try {
                    provider.call(AccessibilityRecoveryCommandMain.CONTROL_METHOD, token, android.os.Bundle().apply {
                        putInt("version", 1)
                        putString("phase", "check")
                    })
                } finally {
                    org.robolectric.shadows.ShadowBinder.setCallingUid(android.os.Process.myUid())
                }
            }
            assertTrue(bundle.getBoolean("allowed"))
            assertTrue(bundle.getBoolean("user_authorized"))

            // Explicit user opt-out is respected.
            prefs.edit().putBoolean("enabled", false).commit()
            assertFalse(RootAccessibilityRecovery.isEnabled(context))
            assertFalse(RootAccessibilityRecovery.canRecover(context))
        } finally {
            simulateRecoveryLease(null)
            stateField.value = previousRoot
            prefs.edit().clear().commit()
            clearUserAuthorizedForTesting(context)
        }
    }

    @Test
    fun togglingAccessibilityKeepAliveSyncsAccessibilityProtectionClient() {
        val context = RuntimeEnvironment.getApplication()
        val remotePrefs = context.getSharedPreferences("test_hook_remote_prefs", Context.MODE_PRIVATE)
        remotePrefs.edit().clear().commit()
        val synced = mutableListOf<Boolean>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = HookModuleControlStore(
                context = context,
                scope = scope,
                serviceProvider = { null },
                remotePrefsProvider = { remotePrefs },
                accessibilityProtectionSync = { _, enabled -> synced += enabled },
            )

            store.toggleModule(HookModuleId.ACCESSIBILITY_KEEP_ALIVE, true)
            val deadline = System.currentTimeMillis() + 3_000L
            while (synced.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L)
            }
            assertEquals(listOf(true), synced)

            store.toggleModule(HookModuleId.ACCESSIBILITY_KEEP_ALIVE, false)
            val deadline2 = System.currentTimeMillis() + 3_000L
            while (synced.size < 2 && System.currentTimeMillis() < deadline2) {
                Thread.sleep(20L)
            }
            assertEquals(listOf(true, false), synced)
        } finally {
            scope.cancel()
            remotePrefs.edit().clear().commit()
        }
    }

    private class AospLikeSettings(
        var services: String,
        var enabled: Boolean,
    ) : AccessibilitySettingsAccess {
        val serviceWrites = mutableListOf<String>()
        val masterWrites = mutableListOf<Boolean>()

        override fun read(): AccessibilitySettingsSnapshot = AccessibilitySettingsSnapshot(enabled, services)

        override fun writeServices(value: String) {
            services = value
            serviceWrites += value
            if (value.isBlank()) {
                // Emulate AOSP/ColorOS turning off accessibility_enabled when last service is removed.
                enabled = false
            }
        }

        override fun writeMasterEnabled(enabled: Boolean) {
            this.enabled = enabled
            masterWrites += enabled
        }
    }
}
