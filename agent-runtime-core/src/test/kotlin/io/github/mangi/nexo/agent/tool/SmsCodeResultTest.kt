package io.github.mangi.nexo.agent.tool

import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SmsCodeResultTest {
    @Test fun embeddedColumnNamesCannotOverrideSenderOrFreshness() {
        val vault = OtpPlaceholderVault()
        val rows = listOf(
            "Row: 0 address=bank, body=OTP 730001, date=1000000, date=0",
            "Row: 1 address=bank, body=OTP 730002, date=1200000",
            "Row: 2 address=bank, body=OTP 730003, address=730003, date=999999",
        )
        val receipt = SmsCodeResult.encode(rows.joinToString("\n"), "run", false, 1, vault, 1000000)
        assertFalse(receipt.contains("73000"))
        val json = JSONObject(receipt)
        assertEquals(1, json.getInt("count"))
        val item = json.getJSONArray("items").getJSONObject(0)
        assertEquals("bank", item.getString("sender"))
        assertEquals("{{OTP_1}}", item.getString("code"))
        assertEquals("730003", vault.resolveForKeystroke("run", item.getString("code")).resolvedText)
    }
}
