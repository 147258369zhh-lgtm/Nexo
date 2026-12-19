package io.github.mangi.nexo.agent.runtime

import android.app.Application
import io.github.mangi.nexo.agent.model.ModelConfig
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentRuntimeWirePauseTest {

    @Test
    fun `pause summary survives the result bundle`() {
        val result = AgentRuntimeWire.RunResult(
            runId = "task-1",
            ok = false,
            content = "",
            error = "需要补充输入后才能继续本次任务",
            failureCode = "A2A_INPUT_REQUIRED",
            pause = AgentRuntimeWire.RunPause(
                kind = AgentRuntimeWire.RunPause.KIND_INPUT_REQUIRED,
                question = "Which report should I open?",
                options = listOf("weekly", "monthly"),
                allowFreeText = true,
            ),
        )

        val decoded = AgentRuntimeWire.runResultFromBundle(AgentRuntimeWire.toBundle(result))

        assertEquals(result.failureCode, decoded.failureCode)
        assertEquals(result.pause, decoded.pause)
    }

    @Test
    fun `results without a pause keep a null pause`() {
        val decoded = AgentRuntimeWire.runResultFromBundle(
            AgentRuntimeWire.toBundle(AgentRuntimeWire.RunResult("task-2", true, "answer")),
        )

        assertNull(decoded.pause)
    }

    private fun request() = AgentRuntimeWire.RunRequest(
        "run", "prompt", ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "test", systemPrompt = ""),
        images = emptyList(),
    )

    @Test fun damagedToolRestrictionsAndLocalOnlyFlagCannotFallBackToLegacyDefaults() {
        for (key in listOf("tool_allowlist", "tool_denylist", "on_device_only")) {
            val bundle = AgentRuntimeWire.toLegacyBundle(request())
            bundle.putString(key, "malformed")
            assertThrows(IllegalArgumentException::class.java) { AgentRuntimeWire.runRequestFromBundle(bundle) }
        }
        val mixed = AgentRuntimeWire.toLegacyBundle(request())
        mixed.putIntegerArrayList("tool_allowlist", arrayListOf(1))
        assertThrows(IllegalArgumentException::class.java) { AgentRuntimeWire.runRequestFromBundle(mixed) }
        val empty = AgentRuntimeWire.toLegacyBundle(request())
        empty.putStringArrayList("tool_allowlist", arrayListOf<String>())
        assertEquals(false, AgentRuntimeWire.runRequestFromBundle(empty).toolPolicy.isAllowed("write_file"))
    }

    @Test fun invalidMediaMetadataReleasesAlreadyOffloadedText() {
        val directory = java.nio.file.Files.createTempDirectory("request-cleanup").toFile()
        try {
            val invalid = request().copy(prompt = "x".repeat(24_000), directMediaArguments = "{}")
            assertThrows(IllegalArgumentException::class.java) {
                AgentRuntimeWire.toBundle(invalid, emptyList(), directory)
            }
            assertEquals(emptyList<String>(), directory.list()?.toList())
        } finally {
            directory.delete()
        }
    }
}
