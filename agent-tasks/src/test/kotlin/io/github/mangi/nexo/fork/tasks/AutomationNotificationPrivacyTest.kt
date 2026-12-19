package io.github.mangi.nexo.fork.tasks

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AutomationNotificationPrivacyTest {
    private val type = AutomationTrigger.NOTIFICATION_RECEIVED.name
    private val spec = AutomationSpec(
        condition = AutomationCondition(groups = listOf(AutomationCondition(payloadContains = "社保"))),
        steps = listOf(WorkflowStep("check", WorkflowStepKind.CONDITION, "检查",
            conditions = AutomationCondition(payloadContains = "登录"))),
    )
    private fun payload() = JSONObject().put("packageName", "com.test.sms").put("postedAt", 5678L)
        .put("title", "社保登录").put("text", "验证码 192843").put("subText", "号码 192843")

    @Test fun retainLocalConditionOutcomesWithoutExposingBodyOrMatchMetadata() {
        val body = payload()
        val stored = AutomationNotificationPrivacy.forStorage(type, body, spec).put("type", type)
        assertTrue(body.getString("text").contains("192843"))
        assertFalse(stored.toString().contains("192843"))
        assertFalse(stored.toString().contains("社保"))
        val result = AutomationNotificationPrivacy.read(stored.toString(), spec)
        assertEquals(setOf("社保", "登录"), result.localMatches)
        val state = AutomationState(true, true, true, 90)
        for (condition in listOf(spec.condition, spec.steps.single().conditions)) {
            assertTrue(DeterministicConditionEvaluator.evaluate(
                condition, state, result.payload, localPayloadMatches = result.localMatches,
            ).matched)
        }
        assertEquals(3, result.payload.length())
        val changed = spec.copy(condition = AutomationCondition(payloadContains = "缴费"))
        assertTrue(AutomationNotificationPrivacy.read(stored.toString(), changed).localMatches.isEmpty())
    }

    @Test fun historicalCombinedReceiptsAreScrubbedAtEveryLevelAndOtherEventsStayIntact() {
        val normal = JSONObject().put("type", type).put("title", "快递取件码").put("text", "118821")
        val data = JSONArray().put(payload().put("type", type)).put(normal)
        val file = JSONObject().put("type", "FILE_CHANGED").put("fileUri", "content://test/document/1")
            .put("eventData", data)
        val receipt = payload().put("type", type).put("eventData", JSONArray().put(file))
        val legacy = AutomationNotificationPrivacy.read(receipt.toString(), spec)
        val clean = legacy.payload.toString()
        assertFalse(clean.contains("192843"))
        assertTrue(clean.contains("118821"))
        val nested = JSONObject(clean).getJSONArray("eventData").getJSONObject(0)
        assertEquals(file.getString("fileUri"), nested.getString("fileUri"))
        assertTrue("社保" in legacy.localMatches)
    }

    @Test fun malformedReceiptsRejectTrailingInputWithoutExposingLegacyText() {
        for (bad in listOf("{}{}", "{}\u0000{}", "{invalid 192843")) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                AutomationNotificationPrivacy.read(bad, spec)
            }
            assertFalse(failure.message.orEmpty().contains("192843"))
        }
    }

    @Test fun notificationPayloadMustCarryItsSourceAndCannotHaveTrailingData() {
        assertNull(AutomationEventRouter.decodePayload(type, null))
        assertNull(AutomationEventRouter.decodePayload(type, "{}"))
        assertNull(AutomationEventRouter.decodePayload(type, payload().toString() + " {}"))
        assertNull(AutomationEventRouter.decodePayload(type, payload().toString() + "\u0000{}"))
        assertEquals("com.test.sms", AutomationEventRouter.decodePayload(type, payload().toString())?.optString("packageName"))
        assertNotNull(AutomationEventRouter.decodePayload("BOOT", "{}"))
    }
}
