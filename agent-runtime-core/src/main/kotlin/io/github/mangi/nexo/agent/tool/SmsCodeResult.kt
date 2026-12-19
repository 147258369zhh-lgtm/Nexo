package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.runtime.LegacyRunIds
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import org.json.JSONArray
import org.json.JSONObject

/** Only projection metadata is trusted. SMS text may itself contain "address=" or "date=". */
object SmsCodeResult {
    private val SMS_ROW = Regex("""(?:Row:\s*\d+\s+)?address=([^,]*),\s*body=(.*),\s*date=(\d+)\s*""")
    private val OTP = Regex("""(?<!\d)(\d{4,8})(?!\d)""")
    private val OTP_CONTEXT =
        Regex(
            """验证码|校验码|动态码|确认码|一次性密码|verification\s*code|one[- ]time\s*(?:code|password)|\botp\b""",
            RegexOption.IGNORE_CASE,
        )

    fun runKey(rawRunId: String?): String {
        val trimmed = rawRunId?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed == OtpPlaceholderVault.DEFAULT_RUN_ID) {
            return OtpPlaceholderVault.DEFAULT_RUN_ID
        }
        return LegacyRunIds.runId(trimmed).value
    }

    fun encode(
        stdout: String,
        runId: String,
        displayToUser: Boolean,
        maxAgeMinutes: Int,
        otpVault: OtpPlaceholderVault,
        now: Long = System.currentTimeMillis(),
    ): String {
        val cutoff = now - maxAgeMinutes.coerceIn(1, 1_440) * 60_000L
        val items = JSONArray()
        for (line in stdout.lineSequence()) {
            if (items.length() >= 10) break
            val row = SMS_ROW.matchEntire(line) ?: continue
            val date = row.groupValues[3].toLongOrNull() ?: continue
            if (date !in cutoff..now) continue
            val body = row.groupValues[2]
            val contextMatch = OTP_CONTEXT.find(body) ?: continue
            val code =
                OTP.findAll(body)
                    .minByOrNull { match ->
                        kotlin.math.abs(match.range.first - contextMatch.range.first)
                    }
                    ?.groupValues
                    ?.get(1) ?: continue
            val exposedCode = if (displayToUser) {
                otpVault.registerDisplaySecret(runId, code)
                code
            } else {
                otpVault.mintPlaceholder(runId, code)
            }
            items.put(
                JSONObject()
                    .put("code", exposedCode)
                    .put("is_placeholder", !displayToUser)
                    .put("display_to_user", displayToUser)
                    .put("sender", if (displayToUser) row.groupValues[1] else otpVault.redactForPersistence(row.groupValues[1], runId))
                    .put("timestamp_ms", date)
            )
        }
        return JSONObject().put("ok", true).put("tool", "read_sms_code")
            .put("display_to_user", displayToUser)
            .put("placeholder_mode", !displayToUser)
            .put("items", items)
            .put("count", items.length())
            .toString()
    }
}
