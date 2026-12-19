package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import java.text.Normalizer

/**
 * On-device PII / secret redactor applied BEFORE episodic capsule synthesis or storage.
 */
internal object EpisodicPiiRedactor {
    private const val MASK_SECRET = "[已脱敏]"
    private const val MASK_BANK_CARD = "[银行卡已脱敏]"
    private const val MASK_ID_CARD = "[证件号已脱敏]"
    private const val MASK_PHONE = "[手机号已脱敏]"
    private const val MASK_EMAIL = "[邮箱已脱敏]"

    private val privateKeyBlock = Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""")
    private val recoveryPhrase = Regex("""(?:助记词|恢复短语)\s*(?:为|是|:|：|=)?[^\n，,。;；!！?？]+""")
    private val otpZh = Regex("""(?:短信|登录|动态|交易|安全)?(?:验证码|校验码|动态码)(?:\s*(?:为|是|:|：|=))?\s*[A-Za-z0-9]{4,}""")
    private val otpEn = Regex("""\b(?:sms\s+)?(?:otp|verification\s+code|auth\s+code|passcode|one[- ]time\s+code)\s*(?:is|:|=)?\s*[A-Za-z0-9]{4,}\b""", RegexOption.IGNORE_CASE)
    private val passwordZh = Regex("""(?:登录|账户|支付|银行|锁屏|Wi-?Fi)?(?:密码|口令|私钥|助记词|恢复短语)\s*(?:为|是|:|：|=)?\s*[^\s，,。;；!！?？\n]+""", RegexOption.IGNORE_CASE)
    private val passwordEn = Regex("""(?<![A-Za-z0-9_])(?:password|passwd|pwd|secret|api[_ -]?key|access[_ -]?token|refresh[_ -]?token|client[_ -]?secret)\s*(?:is|:|=)\s*[^\s,;]+""", RegexOption.IGNORE_CASE)
    private val bearerOrToken = Regex("""(?<![A-Za-z0-9_])(?:Bearer\s+[^\s,;]+|sk-[A-Za-z0-9_-]{8,}|gh[pousr]_[A-Za-z0-9_-]{8,}|github_pat_[A-Za-z0-9_-]{8,}|xox[baprs]-[A-Za-z0-9_-]{8,}|(?:AKIA|ASIA)[A-Z0-9]{16})(?![A-Za-z0-9_-])""", RegexOption.IGNORE_CASE)
    private val bankCard = Regex("""(?<!\d)(?:\d{4}[ -]?){3}\d{4,7}(?!\d)""")
    private val chinaIdCard = Regex("""(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)""")
    private val phoneNumber = Regex("""(?<!\d)(?:\+?86[- ]?)?1[3-9]\d{9}(?!\d)""")
    private val emailAddress = Regex("""\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}\b""")
    private val residualSensitiveKeywords = Regex(
        """验证码|口令|密码|私钥|助记词|恢复短语|\b(?:api[_ -]?key|access[_ -]?token|refresh[_ -]?token|client[_ -]?secret|password|Bearer)\b""",
        RegexOption.IGNORE_CASE,
    )

    data class RedactionResult(val text: String, val redacted: Boolean)

    fun redact(raw: String): RedactionResult {
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        var current = normalized
        val rules = listOf(
            privateKeyBlock to MASK_SECRET,
            recoveryPhrase to MASK_SECRET,
            otpZh to MASK_SECRET,
            otpEn to MASK_SECRET,
            passwordZh to MASK_SECRET,
            bearerOrToken to MASK_SECRET,
            passwordEn to MASK_SECRET,
            chinaIdCard to MASK_ID_CARD,
            bankCard to MASK_BANK_CARD,
            phoneNumber to MASK_PHONE,
            emailAddress to MASK_EMAIL,
        )
        for ((pattern, mask) in rules) {
            current = pattern.replace(current, mask)
        }
        if (MemoryAutomationPolicy.sensitive(current)) {
            current = residualSensitiveKeywords.replace(current, MASK_SECRET)
        }
        val cleaned = current.replace(Regex("\\s+"), " ").trim()
        return RedactionResult(text = cleaned, redacted = cleaned != normalized.replace(Regex("\\s+"), " ").trim())
    }
}
