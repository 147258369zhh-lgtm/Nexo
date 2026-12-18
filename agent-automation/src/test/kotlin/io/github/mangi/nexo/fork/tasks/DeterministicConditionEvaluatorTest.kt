package io.github.mangi.nexo.fork.tasks

import java.time.ZoneId
import java.time.ZonedDateTime
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeterministicConditionEvaluatorTest {
    private val utc = ZoneId.of("UTC")
    private val readyState = AutomationState(
        charging = true,
        network = true,
        unlocked = true,
        battery = 85,
        headset = false,
        airplaneMode = false,
        wifiSsid = "OfficeWifi",
    )

    @Test
    fun unmetConditionShortCircuitsUnder10MsWithZeroTokens() {
        val condition = AutomationCondition(
            charging = true,
            minimumBattery = 90,
            wifiSsid = "HomeWifi",
            skipOnUnmet = true,
        )
        // Warm up JIT once, then measure deterministic evaluation latency.
        DeterministicConditionEvaluator.evaluate(condition, readyState)

        val result = DeterministicConditionEvaluator.evaluate(
            condition = condition,
            state = readyState,
            nowEpochMs = ZonedDateTime.of(2026, 12, 5, 10, 0, 0, 0, utc).toInstant().toEpochMilli(),
            zoneId = utc,
        )
        assertFalse(result.matched)
        assertEquals(0, result.tokensUsed)
        assertTrue(result.skipOnUnmet)
        assertTrue("Expected <10ms fast exit, got ${result.elapsedMs}ms", result.elapsedMs < 10L)
        assertTrue(result.reasons.isNotEmpty())
        assertEquals(0, result.toTraceJson().getInt("tokensUsed"))
    }

    @Test
    fun evaluatesTimeWindowWeekdayPayloadAndDeviceStateCombinations() {
        // 2026-12-07 is Monday (dayOfWeek=1 -> bit 0 = 1).
        val mondayMorning = ZonedDateTime.of(2026, 12, 7, 9, 30, 0, 0, utc).toInstant().toEpochMilli()
        val mondayLateNight = ZonedDateTime.of(2026, 12, 7, 23, 15, 0, 0, utc).toInstant().toEpochMilli()
        val sundayMorning = ZonedDateTime.of(2026, 12, 6, 9, 30, 0, 0, utc).toInstant().toEpochMilli()

        val weekdayWindow = AutomationCondition(
            network = true,
            minimumBattery = 50,
            wifiSsid = "OfficeWifi",
            timeWindowStart = "09:00",
            timeWindowEnd = "18:00",
            weekdaysMask = 0b0011111, // Mon..Fri
            payloadContains = "invoice",
        )
        val matchingPayload = JSONObject().put("title", "New Invoice Ready").put("packageName", "com.mail.app")
        val nonMatchingPayload = JSONObject().put("title", "Weekly Digest")

        val matched = DeterministicConditionEvaluator.evaluate(
            weekdayWindow, readyState, matchingPayload, mondayMorning, utc,
        )
        assertTrue(matched.matched)
        assertEquals(0, matched.tokensUsed)

        // Wrong payload keyword fails.
        assertFalse(
            DeterministicConditionEvaluator.evaluate(
                weekdayWindow, readyState, nonMatchingPayload, mondayMorning, utc,
            ).matched,
        )
        // Sunday outside Mon..Fri mask fails.
        assertFalse(
            DeterministicConditionEvaluator.evaluate(
                weekdayWindow, readyState, matchingPayload, sundayMorning, utc,
            ).matched,
        )
        // Overnight window (22:00..06:00) matches 23:15 and rejects 09:30.
        val overnight = AutomationCondition(timeWindowStart = "22:00", timeWindowEnd = "06:00")
        assertTrue(
            DeterministicConditionEvaluator.evaluate(overnight, readyState, JSONObject(), mondayLateNight, utc).matched,
        )
        assertFalse(
            DeterministicConditionEvaluator.evaluate(overnight, readyState, JSONObject(), mondayMorning, utc).matched,
        )

        // Round-trip JSON serialization preserves new deterministic condition fields.
        val roundTripped = AutomationCondition.parse(weekdayWindow.json())
        assertEquals("09:00", roundTripped.timeWindowStart)
        assertEquals("18:00", roundTripped.timeWindowEnd)
        assertEquals(0b0011111, roundTripped.weekdaysMask)
        assertEquals("invoice", roundTripped.payloadContains)
    }

    @Test
    fun notificationAndHookEventMatchersEvaluateDeterministically() {
        val jsonRule = JSONObject()
            .put("packageName", "com.bank.alerts")
            .put("titleContains", "入账")
            .put("textContains", "已完成")
            .toString()
        val notifTrigger = AutomationTriggerEntity(
            id = "t-notif",
            definitionId = "def-1",
            type = AutomationTrigger.NOTIFICATION_RECEIVED.name,
            source = jsonRule,
            extension = "RMB",
            cooldownSeconds = 60,
        )
        AutomationTriggerConfig.validate(AutomationTrigger.NOTIFICATION_RECEIVED, jsonRule)

        val goodNotif = JSONObject()
            .put("packageName", "com.bank.alerts")
            .put("title", "银行入账提醒")
            .put("text", "交易已完成 100 RMB")
        val wrongPkg = JSONObject(goodNotif.toString()).put("packageName", "com.other.app")
        val missingKeyword = JSONObject(goodNotif.toString()).put("text", "交易已完成 100 USD")

        assertTrue(AutomationEventMatcher.matches(notifTrigger, AutomationTrigger.NOTIFICATION_RECEIVED, goodNotif))
        assertFalse(AutomationEventMatcher.matches(notifTrigger, AutomationTrigger.NOTIFICATION_RECEIVED, wrongPkg))
        assertFalse(AutomationEventMatcher.matches(notifTrigger, AutomationTrigger.NOTIFICATION_RECEIVED, missingKeyword))

        val hookTrigger = AutomationTriggerEntity(
            id = "t-hook",
            definitionId = "def-2",
            type = AutomationTrigger.HOOK_EVENT.name,
            source = "accessibility_keep_alive:circuit_open",
            extension = "",
            cooldownSeconds = 60,
        )
        AutomationTriggerConfig.validate(AutomationTrigger.HOOK_EVENT, hookTrigger.source)
        val matchingHook = JSONObject()
            .put("moduleId", "accessibility_keep_alive")
            .put("eventType", "circuit_open")
        val otherEventHook = JSONObject()
            .put("moduleId", "accessibility_keep_alive")
            .put("eventType", "active")

        assertTrue(AutomationEventMatcher.matches(hookTrigger, AutomationTrigger.HOOK_EVENT, matchingHook))
        assertFalse(AutomationEventMatcher.matches(hookTrigger, AutomationTrigger.HOOK_EVENT, otherEventHook))
    }
}
