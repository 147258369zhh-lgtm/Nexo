package io.github.mangi.nexo.agent.prompt

import android.app.Application
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.SimpleModelCallControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PromptLabIsolationTest {
    @Test fun cancelledRunDoesNotCreateProviderOrBuildMessages() {
        val runner = PromptBehaviorLabRunner<SimpleModelCallControl>(
            buildConfig = { _, _ -> error("No routing expected") },
            provider = { error("Cancelled before provider creation") },
            thresholdPercent = { error("No request expected") },
            initialMessages = { _, _, _ -> error("No prompt expected") },
        )
        val control = SimpleModelCallControl().apply { cancel() }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                runner.runEvaluation(
                    models = listOf(ModelConfig(baseUrl = "", apiKey = "", model = "test", systemPrompt = "")),
                    suites = emptyList(),
                    config = PromptInjectionConfig(),
                    moduleMode = BehaviorLabModuleMode.BASELINE_NONE,
                    controller = control,
                )
            }
        }
    }

    @Test fun reportsUseOriginalKeyDeduplicateAndKeepSixAfterReopening() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("lab-test", 0)
        prefs.edit().clear().commit()
        val store = PromptBehaviorLabStore { prefs }
        for (i in (0..6).toList() + 3) store.save(BehaviorLabRunReport("run-$i", i.toLong(), "", emptyList()))
        assertEquals(true, prefs.contains("nexo_prompt_behavior_lab_reports_v1"))
        val restored = PromptBehaviorLabStore { prefs }
        assertEquals(listOf(3, 6, 5, 4, 2, 1).map { "run-$it" }, restored.recent().map { it.id })
    }
}
