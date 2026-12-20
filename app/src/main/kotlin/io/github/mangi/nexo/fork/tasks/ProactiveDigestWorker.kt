package io.github.mangi.nexo.fork.tasks

import android.content.Context
import androidx.work.WorkerParameters
import io.github.mangi.nexo.agent.memory.MemoryAutomationCapture
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore
import io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntime
import io.github.mangi.nexo.agent.workflow.NotebookRecording
import io.github.mangi.nexo.core.AndroidAgentLogger

internal class ProactiveDigestWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : ProactiveDigestWork(
    appContext,
    workerParams,
    logger = AndroidAgentLogger,
    repository = { ctx, governance -> ProactiveProposalRepository(ctx, governance = governance) },
    dataSource = ::DeviceProactiveContext,
    topics = ::digestTopicProvider,
    delivery = ::digestDelivery,
    engagement = ::proactiveEngagementSource,
    scanRoutines = { ctx, at ->
        ProactiveRoutineInference.analyzeAndSubmitIfDue(
            ctx, AutomationTriggers, ProactiveProposalRepository.Companion::forContext, nowMs = at,
        ).size
    },
) {
    override suspend fun runWatchers(ctx: Context, force: Boolean) {
        val testRunner = plugin2WatcherRunnerForTests
        if (testRunner != null) {
            testRunner(ctx, force)
        } else {
            io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager.get(ctx)
                .watcherEngine
                .runDueWatchers(force = force)
        }
    }

    override fun ineligibilityReason(context: Context): String? {
        val testEligibility = deviceEligibilityReasonForTests
        return if (testEligibility != null) testEligibility(context) else device.ineligibilityReason(context)
    }

    companion object {
        private val device = DigestDeviceEligibility(
            memoryBusy = { MemoryAutomationCapture.activeRuns.get() > 0 },
            recording = { NotebookRecording.state.value.active },
            audioActive = { LocalSpeechRuntime.hasActiveAudio() },
            inferenceBusy = { LocalInferenceScheduling.foregroundBusy() },
        )

        @Volatile
        internal var plugin2WatcherRunnerForTests: (suspend (Context, Boolean) -> Unit)? = null

        @Volatile
        internal var deviceEligibilityReasonForTests: ((Context) -> String?)? = null
    }
}

internal val ProactiveDigestScheduler = DigestWorkScheduler(
    worker = ProactiveDigestWorker::class.java,
    receiver = AutomationSystemReceiver::class.java,
    logger = AndroidAgentLogger,
)

internal fun proactiveEngagementSource(context: Context) =
    DefaultProactiveEngagementDataSource(context, AutomationTriggers, MemoryAutomationSettingsStore::lastActivity)
