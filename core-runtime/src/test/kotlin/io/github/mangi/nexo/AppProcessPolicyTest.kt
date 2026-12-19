package io.github.mangi.nexo

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppProcessPolicyTest {
    @Test fun pluginLoginUsesOnlyItsDedicatedProcess() {
        val app = "io.github.zhh_lgtm.nexo"
        assertTrue(AppProcessPolicy.isPluginLoginProcess("$app:plugin_login", app))
        assertTrue(AppProcessPolicy.isLightweightIsolatedProcess("$app:plugin_login", app))
        assertFalse(AppProcessPolicy.shouldInitializeFullRuntime("$app:plugin_login", app))
        assertFalse(AppProcessPolicy.isPluginLoginProcess(app, app))
        assertFalse(AppProcessPolicy.isPluginLoginProcess("$app:plugin_login_extra", app))
    }

    @Test fun ggufHostSkipsMainProcessInitialization() {
        val app = "io.github.zhh_lgtm.nexo"
        assertTrue(AppProcessPolicy.isLightweightIsolatedProcess("$app:gguf", app))
        assertFalse(AppProcessPolicy.shouldInitializeFullRuntime("$app:gguf", app))
        assertFalse(AppProcessPolicy.isLightweightIsolatedProcess(app, app))
    }
    @Test fun mnnHostSkipsMainProcessInitialization() {
        val app = "io.github.zhh_lgtm.nexo"
        assertTrue(AppProcessPolicy.isLightweightIsolatedProcess("$app:mnn", app))
        assertFalse(AppProcessPolicy.shouldInitializeFullRuntime("$app:mnn", app))
    }
    @Test fun embeddingHostSkipsMainProcessInitialization() {
        val app = "io.github.zhh_lgtm.nexo"
        assertTrue(AppProcessPolicy.isLightweightIsolatedProcess("$app:embedding", app))
        assertFalse(AppProcessPolicy.shouldInitializeFullRuntime("$app:embedding", app))
    }
    @Test fun plugin2SandboxDoesNotInitializeStorageOrAudioOwners() {
        val app = "io.github.zhh_lgtm.nexo"
        assertTrue(AppProcessPolicy.isPlugin2Sandbox("$app:plugin2_sandbox", app))
        assertTrue(AppProcessPolicy.isPlugin2Sandbox("$app:plugin2_sandbox:instance_1", app))
        assertTrue(AppProcessPolicy.isLightweightIsolatedProcess("$app:plugin2_sandbox:instance_1", app))
        assertFalse(AppProcessPolicy.isPlugin2Sandbox(app, app))
        assertFalse(AppProcessPolicy.isPlugin2Sandbox("$app:voice", app))
        assertFalse(AppProcessPolicy.shouldInitializeFullRuntime("$app:plugin2_sandbox:instance_1", app))
    }
    @Test fun restoreProcessSkipsMainProcessInitialization() {
        val app = "io.github.zhh_lgtm.nexo"
        assertTrue(AppProcessPolicy.isRestoreProcess("$app:restore", app))
        assertTrue(AppProcessPolicy.isLightweightIsolatedProcess("$app:restore", app))
        assertFalse(AppProcessPolicy.shouldInitializeFullRuntime("$app:restore", app))
        assertFalse(AppProcessPolicy.isRestoreProcess(app, app))
        assertFalse(AppProcessPolicy.isRestoreProcess("$app:restore_extra", app))
    }

    @Test fun secondaryProcessDetectsIsolatedColonProcessesOnly() {
        val app = "io.github.zhh_lgtm.nexo"
        assertFalse(AppProcessPolicy.isSecondaryProcess(null))
        assertFalse(AppProcessPolicy.isSecondaryProcess(""))
        assertFalse(AppProcessPolicy.isSecondaryProcess("   "))
        assertFalse(AppProcessPolicy.isSecondaryProcess(app))
        assertTrue(AppProcessPolicy.isSecondaryProcess("$app:a2a"))
        assertTrue(AppProcessPolicy.isSecondaryProcess("$app:restore"))
        assertTrue(AppProcessPolicy.isSecondaryProcess("$app:voice"))
        assertTrue(AppProcessPolicy.isSecondaryProcess("$app:plugin2_sandbox:0"))
    }

    @Test
    fun `仅主进程初始化完整 Runtime 依赖`() {
        assertTrue(AppProcessPolicy.shouldInitializeFullRuntime("io.github.zhh_lgtm.nexo", "io.github.zhh_lgtm.nexo"))
        assertFalse(AppProcessPolicy.shouldInitializeFullRuntime("io.github.zhh_lgtm.nexo:voice", "io.github.zhh_lgtm.nexo"))
        assertFalse(AppProcessPolicy.shouldInitializeFullRuntime("io.github.zhh_lgtm.nexo:a2a", "io.github.zhh_lgtm.nexo"))
    }
}
