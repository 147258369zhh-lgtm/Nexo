package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.ParcelFileDescriptor
import android.os.Process
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentWireTextSecurityTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun forgedCleanupPathCannotDeleteHostFileDuringReadOrRejection() {
        val protected = File(context.filesDir, "nexo-context-private.json").apply { writeText("private data") }
        try {
            for (read in listOf(false, true)) {
                val input = File.createTempFile("wire-input-", ".txt", context.cacheDir).apply { writeText("hello") }
                val fd = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)
                val bundle = Bundle().apply {
                    putParcelable("payload_nexo_text_fd", fd)
                    putLong("payload_nexo_text_bytes", input.length())
                    putString("payload_nexo_text_cleanup_path", protected.absolutePath)
                }
                try {
                    if (read) assertEquals("hello", AgentWireText.read(bundle, "payload"))
                    else AgentRuntimeWire.closeImageDescriptors(bundle)
                    assertEquals("private data", protected.readText())
                    assertNull(bundle.getParcelable("payload_nexo_text_fd", ParcelFileDescriptor::class.java))
                } finally {
                    runCatching { fd.close() }
                    input.delete()
                }
            }
        } finally { protected.delete() }
    }

    @Test
    fun rejectedStartMessageDoesNotDeleteFilesOrCreateARun() {
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        val serviceController = Robolectric.buildService(AgentRuntimeService::class.java).create()
        val protected = File(context.filesDir, "nexo-context-private.json").apply { writeText("keep") }
        val input = File.createTempFile("wire-input-", ".txt", context.cacheDir).apply { writeText("hello") }
        val fd = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            val type = Class.forName("io.github.mangi.nexo.agent.runtime.AgentRuntimeService\$IncomingHandler")
            val handler = type.getDeclaredConstructor(AgentRuntimeService::class.java)
                .apply { isAccessible = true }.newInstance(serviceController.get()) as Handler
            handler.handleMessage(Message.obtain().apply {
                what = AgentRuntimeWire.MSG_START_RUN
                sendingUid = Process.myUid() + 1234
                data = Bundle().apply {
                    putParcelable("payload_nexo_text_fd", fd)
                    putLong("payload_nexo_text_bytes", 5)
                    putString("payload_nexo_text_cleanup_path", protected.absolutePath)
                }
            })
            assertEquals("keep", protected.readText())
            assertFalse(fd.fileDescriptor.valid())
        } finally {
            runCatching { fd.close() }
            input.delete()
            protected.delete()
            serviceController.destroy()
        }
    }

    @Test
    fun malformedDescriptorDoesNotPreventClosingOtherDescriptors() {
        val input = File.createTempFile("wire-input-", ".txt", context.cacheDir)
        val fd = ParcelFileDescriptor.open(input, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            AgentWireText.close(Bundle().apply {
                putString("malformed_nexo_text_fd", "not a descriptor")
                putParcelable("valid_nexo_text_fd", fd)
            })
            assertFalse(fd.fileDescriptor.valid())
        } finally {
            runCatching { fd.close() }
            input.delete()
        }
    }

    @Test
    fun locallyCreatedLargeTextStillRoundTripsAndCleansUp() {
        val directory = File(context.cacheDir, "wire-security-roundtrip").apply { mkdirs() }
        val text = "文本".repeat(12_000)
        val bundle = Bundle()
        try {
            AgentWireText.put(bundle, "payload", text, directory)
            assertEquals(text, AgentWireText.read(bundle, "payload"))
            assertTrue(directory.listFiles().orEmpty().isEmpty())
        } finally {
            AgentWireText.close(bundle)
            directory.listFiles().orEmpty().forEach { it.delete() }
            directory.delete()
        }
    }

    @Test fun unexpectedDescriptorsCloseOnValidIgnoredAndIncompleteCommandPaths() {
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        val controller = Robolectric.buildService(AgentRuntimeService::class.java).create()
        val file = File.createTempFile("wire-extra-", ".txt", context.cacheDir)
        try {
            val type = Class.forName("io.github.mangi.nexo.agent.runtime.AgentRuntimeService\$IncomingHandler")
            val handler = type.getDeclaredConstructor(AgentRuntimeService::class.java)
                .apply { isAccessible = true }.newInstance(controller.get()) as Handler
            for (code in listOf(
                AgentRuntimeWire.MSG_QUERY_ACTIVE_RUN,
                AgentRuntimeWire.MSG_QUERY_ACTIVE_RUNS,
                AgentRuntimeWire.MSG_RUN_CONTROL,
                AgentRuntimeWire.MSG_SAVE_OWNER_GOAL,
                -1,
            )) {
                val command = AgentRuntimeWire.ackBundle("missing")
                AgentWireText.put(command, "extra", "x".repeat(20_000), context.cacheDir)
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    command.putParcelableArrayList("images", arrayListOf(Bundle().apply {
                        putParcelable("image_fd", fd)
                    }))
                    handler.handleMessage(Message.obtain().apply {
                        what = code
                        sendingUid = Process.myUid()
                        data = command
                    })
                    assertFalse("Unexpected text descriptor on command $code", AgentWireText.hasDescriptor(command, "extra"))
                    assertFalse("Unexpected image descriptor on command $code", fd.fileDescriptor.valid())
                }
            }
        } finally {
            file.delete()
            controller.destroy()
        }
    }
}
