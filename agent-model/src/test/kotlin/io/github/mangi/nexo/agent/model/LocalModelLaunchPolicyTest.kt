package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.model.policy.LocalModelLaunchPolicy
import io.github.mangi.nexo.agent.model.policy.LocalModelLaunchDecision
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelFormat
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelLaunchPolicyTest {
    @Test
    fun explicitStartWinsAndAutoStartDoesNotLaunch() {
        assertEquals(
            LocalModelLaunchDecision.START,
            LocalModelLaunchPolicy.decide(
                startAfterDownload = true,
                format = LocalModelFormat.LITERT_LM,
                settings = LocalModelRuntimeSettings(autoConnect = false, autoStart = false),
            ),
        )
        assertEquals(
            LocalModelLaunchDecision.REGISTER_ONLY,
            LocalModelLaunchPolicy.decide(
                startAfterDownload = false,
                format = LocalModelFormat.GGUF,
                settings = LocalModelRuntimeSettings(autoConnect = true, autoStart = true),
            ),
        )
    }

    @Test
    fun onlyChatCapableBuiltInFormatsCanBeRegisteredOrStarted() {
        listOf(LocalModelFormat.LITERT_LM, LocalModelFormat.GGUF, LocalModelFormat.MNN)
            .forEach { assertTrue(LocalModelLaunchPolicy.supportsBuiltInRuntime(it)) }
        assertFalse(LocalModelLaunchPolicy.supportsBuiltInRuntime(LocalModelFormat.TASK))
        assertEquals(
            LocalModelLaunchDecision.NONE,
            LocalModelLaunchPolicy.decide(
                startAfterDownload = true,
                format = LocalModelFormat.ONNX,
                settings = LocalModelRuntimeSettings(),
            ),
        )
        assertEquals(
            LocalModelLaunchDecision.NONE,
            LocalModelLaunchPolicy.decide(
                startAfterDownload = true,
                format = LocalModelFormat.LITERT_LM,
                settings = LocalModelRuntimeSettings(),
                supportsChat = false,
            ),
        )
    }

    @Test
    fun absentFormatOrSettingsAndDisabledAutoConnectReturnNone() {
        assertEquals(
            LocalModelLaunchDecision.NONE,
            LocalModelLaunchPolicy.decide(false, null, LocalModelRuntimeSettings()),
        )
        assertEquals(
            LocalModelLaunchDecision.NONE,
            LocalModelLaunchPolicy.decide(false, LocalModelFormat.GGUF, null),
        )
        assertEquals(
            LocalModelLaunchDecision.NONE,
            LocalModelLaunchPolicy.decide(
                startAfterDownload = false,
                format = LocalModelFormat.MNN,
                settings = LocalModelRuntimeSettings(autoConnect = false, autoStart = true),
            ),
        )
    }
}
