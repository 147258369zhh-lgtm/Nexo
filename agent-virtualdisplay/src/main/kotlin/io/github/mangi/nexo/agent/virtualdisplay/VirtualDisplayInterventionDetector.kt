package io.github.mangi.nexo.agent.virtualdisplay

import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason

/** Recognizes explicit intervention prompts from the current screen's text. */
object VirtualDisplayInterventionDetector {
    fun detect(ocrText: String, uiText: String, stuck: Boolean): VirtualDisplayInterventionReason? {
        val text = "$ocrText\n$uiText".lowercase()
        return when {
            captchaPrompts.any(text::contains) -> VirtualDisplayInterventionReason.CAPTCHA
            paymentPrompts.any(text::contains) -> VirtualDisplayInterventionReason.PAYMENT
            loginPrompts.any(text::contains) -> VirtualDisplayInterventionReason.LOGIN
            stuck -> VirtualDisplayInterventionReason.OTHER
            else -> null
        }
    }

    private val captchaPrompts = listOf(
        "验证码", "人机验证", "滑块验证", "拖动滑块", "安全验证", "captcha", "verification code", "verify you are human",
    )
    private val paymentPrompts = listOf(
        "确认支付", "立即支付", "输入支付密码", "确认付款", "确认转账", "confirm payment", "pay now", "confirm transfer",
    )
    private val loginPrompts = listOf(
        "请登录", "登录账号", "账号登录", "密码登录", "手机号登录", "sign in to continue", "log in to continue",
    )
}
