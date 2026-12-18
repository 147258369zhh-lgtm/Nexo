package io.github.zhh_lgtm.nexo.metrics

import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class CustomModelPriceRuleTest {
    @Test
    fun customPriceRuleHandlesFreeOverrideAndPeakOffPeakSchedule() {
        val freeRule = CustomModelPriceRule("p1", "m-free", isFree = true)
        val freePrice = requireNotNull(freeRule.resolvePrice())
        assertEquals("0", freePrice.input)
        assertEquals("0", freePrice.output)
        assertEquals(CustomModelPriceRule.FREE_REVISION, freePrice.revision)

        val deepSeekRule = CustomModelPriceRule.deepSeekPreset("deepseek", "deepseek-chat")
        val offPeakMs = ZonedDateTime.of(2026, 12, 7, 3, 30, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
        val peakMs = ZonedDateTime.of(2026, 12, 7, 14, 0, 0, 0, ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
        assertTrue(deepSeekRule.isDiscountWindow(offPeakMs))
        assertFalse(deepSeekRule.isDiscountWindow(peakMs))
        assertEquals("1", deepSeekRule.resolvePrice(offPeakMs)?.input)
        assertEquals("2", deepSeekRule.resolvePrice(peakMs)?.input)
    }
}
