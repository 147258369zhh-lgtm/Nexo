package io.github.mangi.nexo.data.repository

import android.app.Application
import io.github.zhh_lgtm.nexo.kernel.api.*
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class CustomExportArtifactsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun recordsManualExportWithoutSession() {
        val id = CustomExportArtifacts.record(context, "content://media/images/42", "reward.png",
            "reward-export", "content", "image/png", 12)
        val record = requireNotNull(NexoArtifactLedger(context).find(id))
        assertNull(record.subjectId)
        assertEquals("content://media/images/42", record.path)
        assertEquals("reward-export", record.kind)
    }

    @Test fun recordsRealRunAndSession() {
        val request = RunRequest(RunId("export-run"), RunSource.CHAT, RunMode.CHAT,
            HostId("native-android"), SessionId("chat-export"), projectId = "export-project")
        val scope = object : RunExecutionScope() {
            override val executionIdentity = request
            override fun registerCancel(cancel: () -> Unit): AutoCloseable? = null
            override fun throwIfCancelled() = Unit
            override fun recordDeviceExecution(channel: DeviceExecutionChannel, stage: DeviceExecutionStage) = Unit
        }
        val id = scope.withSyncScope {
            CustomExportArtifacts.record(context, "/data/user/0/test/export.nexusapp", "export.nexusapp",
                "plugin-export", "device", "application/zip", 99)
        }
        val record = requireNotNull(NexoArtifactLedger(context).find(id))
        assertEquals("export-run", record.runId)
        assertEquals("conversation", record.subjectType)
        assertEquals("chat-export", record.subjectId)
        assertEquals("export-project", record.projectId)
    }
}
