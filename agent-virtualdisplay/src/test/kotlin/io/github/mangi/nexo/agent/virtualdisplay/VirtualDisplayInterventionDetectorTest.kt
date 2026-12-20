package io.github.mangi.nexo.agent.virtualdisplay

import io.github.zhh_lgtm.nexo.kernel.api.VirtualDisplayInterventionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VirtualDisplayInterventionDetectorTest {
    @Test fun detectsExplicitPromptsInEitherSource() {
        assertEquals(VirtualDisplayInterventionReason.CAPTCHA, VirtualDisplayInterventionDetector.detect("请输入验证码", "", false))
        assertEquals(VirtualDisplayInterventionReason.PAYMENT, VirtualDisplayInterventionDetector.detect("", "确认支付", false))
        assertEquals(VirtualDisplayInterventionReason.LOGIN, VirtualDisplayInterventionDetector.detect("请登录", "", false))
        assertEquals(VirtualDisplayInterventionReason.OTHER, VirtualDisplayInterventionDetector.detect("", "", true))
    }

    @Test fun ordinaryMentionsDoNotTriggerIntervention() {
        assertNull(VirtualDisplayInterventionDetector.detect("支付方式 价格 账号 设置", "", false))
        assertNull(VirtualDisplayInterventionDetector.detect("", "首页", false))
    }
}
