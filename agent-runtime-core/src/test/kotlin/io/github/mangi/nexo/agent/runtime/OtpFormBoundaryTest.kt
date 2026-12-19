package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OtpFormBoundaryTest {
    @Test fun onlyLocalPlaceholderOnlyInputIsExempt() {
        val policy = RunDataBoundary()
        policy.recordResult("read_sms_code", "secret", sensitive = true)
        for (name in listOf("input_text", "type_text", "paste_text", "replace_text", "browser_use")) {
            fun checkFill(text: String, host: HostKind = HostKind.NATIVE_ANDROID, submit: Boolean = false) =
                policy.requiredAuthorization(
                    name, JSONObject().put("action", "type").put("text", text).put("submit", submit),
                    EffectClass.GUI_ACTION, host, false,
                )
            assertNull(checkFill("{{OTP_1}}"))
            val gated = RunDataBoundary.Reason.SENSITIVE_EGRESS
            assertEquals(gated, checkFill("private data {{OTP_1}}"))
            assertEquals(gated, checkFill("{{OTP_1}}", submit = true))
            for (host in HostKind.entries.filter { it != HostKind.NATIVE_ANDROID }) {
                assertEquals(gated, checkFill("{{OTP_1}}", host))
            }
        }
    }
}
