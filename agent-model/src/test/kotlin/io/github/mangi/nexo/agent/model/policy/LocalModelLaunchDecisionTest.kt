package io.github.mangi.nexo.agent.model.policy

import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelFormat
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelLaunchDecisionTest {
    @Test
    fun explicitDownloadAndStartWinsOverDisabledAutoStart() {
        assertEquals(
            LocalModelLaunchDecision.START,
            LocalModelLaunchPolicy.decide(
                startAfterDownload = true,
                format = LocalModelFormat.LITERT_LM,
                settings = LocalModelRuntimeSettings(autoConnect = false, autoStart = false),
            ),
        )
    }

    @Test
    fun automaticSettingsNeverStartTheTextModel() {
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
    fun autoConnectOnlyAddsTheModelToThePicker() {
        assertEquals(
            LocalModelLaunchDecision.REGISTER_ONLY,
            LocalModelLaunchPolicy.decide(
                startAfterDownload = false,
                format = LocalModelFormat.MNN,
                settings = LocalModelRuntimeSettings(autoConnect = true, autoStart = false),
            ),
        )
    }

    @Test
    fun autoStartWithoutAutoConnectDoesNotStartTheTextModel() {
        assertEquals(
            LocalModelLaunchDecision.NONE,
            LocalModelLaunchPolicy.decide(
                startAfterDownload = false,
                format = LocalModelFormat.LITERT_LM,
                settings = LocalModelRuntimeSettings(autoConnect = false, autoStart = true),
            ),
        )
    }

    @Test
    fun formatsWithoutAnInProcessRuntimeAreNeverAutoStarted() {
        assertEquals(
            LocalModelLaunchDecision.NONE,
            LocalModelLaunchPolicy.decide(
                startAfterDownload = true,
                format = LocalModelFormat.ONNX,
                settings = LocalModelRuntimeSettings(autoConnect = true, autoStart = true),
            ),
        )
        assertTrue(LocalModelLaunchPolicy.supportsBuiltInRuntime(LocalModelFormat.LITERT_LM))
        assertTrue(LocalModelLaunchPolicy.supportsBuiltInRuntime(LocalModelFormat.GGUF))
        assertTrue(LocalModelLaunchPolicy.supportsBuiltInRuntime(LocalModelFormat.MNN))
        assertFalse(LocalModelLaunchPolicy.supportsBuiltInRuntime(LocalModelFormat.TASK))
    }

    @Test
    fun embeddingArtifactIsNeverRegisteredOrStartedAsChatModel() {
        assertEquals(
            LocalModelLaunchDecision.NONE,
            LocalModelLaunchPolicy.decide(
                startAfterDownload = true,
                format = LocalModelFormat.LITERT_LM,
                settings = LocalModelRuntimeSettings(autoConnect = true, autoStart = true),
                supportsChat = false,
            ),
        )
        assertEquals(
            LocalModelLaunchDecision.NONE,
            LocalModelLaunchPolicy.decide(
                startAfterDownload = false,
                format = LocalModelFormat.LITERT_LM,
                settings = LocalModelRuntimeSettings(autoConnect = true, autoStart = true),
                supportsChat = false,
            ),
        )
    }
}
