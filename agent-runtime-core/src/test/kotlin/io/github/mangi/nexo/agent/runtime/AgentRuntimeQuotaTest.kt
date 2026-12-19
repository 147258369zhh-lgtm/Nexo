package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Base64
import io.github.mangi.nexo.agent.model.ModelConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentRuntimeQuotaTest {
    @get:Rule val temp = TemporaryFolder()
    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    private val raw get() = Base64.decode(png, Base64.DEFAULT)
    private val request = AgentRuntimeWire.RunRequest(
        "quota", "", ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "test", systemPrompt = ""),
        images = emptyList(),
    )

    @Test fun legacyResultCannotTurnCorruptBoundaryIntoExplicitPermission() {
        val result = Bundle()
        assertNull(AgentRuntimeWire.runResultFromBundle(result).onDeviceOnly)
        result.putString("on_device_only", "false")
        assertNull(AgentRuntimeWire.runResultFromBundle(result).onDeviceOnly)
        for (setting in listOf(true, false)) {
            result.putBoolean("on_device_only", setting)
            assertEquals(setting, AgentRuntimeWire.runResultFromBundle(result).onDeviceOnly)
        }
    }

    @Test fun corruptedDrainHeaderHasUnknownBoundary() {
        val run = AgentRuntimeWire.CompletedRun(
            AgentRuntimeWire.EntryHandoff("id", "owner", "payload"),
            AgentRuntimeWire.RunResult("id", true, "ok", onDeviceOnly = true), 1L,
        )
        val page = AgentRuntimeWire.completedRunsToBundle(listOf(run))
        val header = checkNotNull(page.getParcelableArrayList("results", Bundle::class.java)).single()
        checkNotNull(header.getBundle("result")).putInt("on_device_only", 0)
        assertNull(AgentRuntimeWire.completedRunsFromBundle(page).single().result.onDeviceOnly)
    }

    private fun inline(encoded: String, original: Boolean = true) = AgentRuntimeWire.WireImage(
        remoteUrl = encoded, mimeType = "image/png", bytes = 0, preserveOriginal = original,
    )

    @Test fun rawBase64AndDataUrlsShareOneDecodedInputBudget() {
        val images = listOf(inline(png), inline("data:image/png;base64,$png"))
        val limit = raw.size * 2L
        val exact = AgentRuntimeImageTransfer.materialize(AgentRuntimeWire.IncomingRunRequest(request, images), limit)
        assertEquals(2, exact.images.size)
        assertThrows(AgentRuntimeImageTransfer.ImageTransferException::class.java) {
            AgentRuntimeImageTransfer.materialize(AgentRuntimeWire.IncomingRunRequest(request, images), limit - 1)
        }
    }

    @Test fun mixedLegacyAndDescriptorImagesAreBilledBeforeResizing() {
        val file = temp.newFile().apply { writeBytes(raw) }
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val images = listOf(
            AgentRuntimeWire.WireImage(fileDescriptor = descriptor, mimeType = "image/png", bytes = 1, preserveOriginal = true),
            inline("data:image/png;base64,$png", original = false),
        )
        val incoming = AgentRuntimeWire.IncomingRunRequest(request, images)
        val failure = assertThrows(AgentRuntimeImageTransfer.ImageTransferException::class.java) {
            AgentRuntimeImageTransfer.materialize(incoming, raw.size * 2L - 1)
        }
        assertTrue(failure.message.orEmpty().contains("图片总大小"))
        assertThrows(IllegalStateException::class.java) { incoming.materializeText() }
    }
}
