package io.github.mangi.nexo.agent.voice

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Looper
import android.os.ResultReceiver
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AssistantScreenContextBridgeTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @After
    fun cleanBridgeDir() {
        AssistantScreenContextBridge.baseDir(context).deleteRecursively()
    }

    @Test
    fun atomicWritePersistsMetaAndWebpAndCleansUpOnReadWithEmptyStaticRam() {
        val id = "ctx-atomic-1"
        val bitmap = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        try {
            assertTrue(
                AssistantScreenContextBridge.write(
                    context = context,
                    id = id,
                    text = "Current page: Order #42",
                    screenshotBitmap = bitmap,
                    ready = true,
                    nowMs = 10_000L,
                ),
            )
        } finally {
            bitmap.recycle()
        }

        val entryDir = AssistantScreenContextBridge.entryDir(context, id)
        assertTrue(File(entryDir, AssistantScreenContextBridge.META_FILE).isFile)
        assertTrue(File(entryDir, AssistantScreenContextBridge.SHOT_FILE).isFile)
        assertTrue(entryDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        assertNull(NexoAssistantScreenContexts.find(id))

        val entry = AssistantScreenContextBridge.read(context, id, consume = true, nowMs = 10_500L)
        assertNotNull(entry)
        assertEquals("Current page: Order #42", entry!!.text)
        assertTrue(entry.ready)
        assertNotNull(entry.image)
        assertEquals("image/webp", entry.image!!.mimeType)
        assertTrue(entry.image!!.preserveOriginal)
        assertTrue(entry.image!!.reference.startsWith("data:image/webp;base64,"))
        assertFalse(entryDir.exists())
        assertNull(AssistantScreenContextBridge.read(context, id, consume = true, nowMs = 10_600L))
    }

    @Test
    fun expiredEntriesAreRejectedAndSweptAfterThirtySecondTtl() {
        assertTrue(AssistantScreenContextBridge.write(context, "stale-entry", "Old", nowMs = 1_000L))
        assertTrue(AssistantScreenContextBridge.write(context, "fresh-entry", "New", nowMs = 20_000L))

        assertNull(AssistantScreenContextBridge.read(context, "stale-entry", consume = true, nowMs = 31_001L))
        assertFalse(AssistantScreenContextBridge.entryDir(context, "stale-entry").exists())

        val fresh = AssistantScreenContextBridge.read(context, "fresh-entry", consume = true, nowMs = 31_001L)
        assertEquals("New", fresh?.text)

        assertTrue(AssistantScreenContextBridge.write(context, "sweep-me", "Sweep", nowMs = 1_000L))
        assertTrue(AssistantScreenContextBridge.cleanupExpired(context, nowMs = 31_001L) >= 1)
        assertFalse(AssistantScreenContextBridge.entryDir(context, "sweep-me").exists())
    }

    @Test
    fun messengerAndResultReceiverSignalWakesAwaitingConsumerAcrossProcessBoundary() = runBlocking {
        val id = "ctx-ipc-1"
        val channel = AssistantScreenContextBridge.ProducerChannel(id, Looper.getMainLooper())
        assertTrue(AssistantScreenContextBridge.write(context, id, "Pending", ready = false, nowMs = 5_000L))

        val consumer = async(Dispatchers.IO) {
            AssistantScreenContextBridge.awaitAndConsume(
                context = context,
                id = id,
                producerMessenger = channel.messenger,
                timeoutMs = 3_000L,
                nowMs = { 5_500L },
            )
        }

        // Wait for the consumer coroutine to post MSG_SUBSCRIBE_READY, then drain the producer looper.
        val subscribedDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        val receiversField = AssistantScreenContextBridge.ProducerChannel::class.java.getDeclaredField("receivers").apply { isAccessible = true }
        while (System.nanoTime() < subscribedDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if ((receiversField.get(channel) as List<*>).isNotEmpty()) break
            Thread.sleep(5)
        }
        assertFalse(consumer.isCompleted)

        val bitmap = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        try {
            assertTrue(
                AssistantScreenContextBridge.write(
                    context = context,
                    id = id,
                    text = "Async IPC ready text",
                    screenshotBitmap = bitmap,
                    ready = true,
                    nowMs = 5_100L,
                ),
            )
        } finally {
            bitmap.recycle()
        }
        channel.notifyReady()
        val finishDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (!consumer.isCompleted && System.nanoTime() < finishDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }

        val entry = withTimeout(3_000L) { consumer.await() }
        assertNotNull(entry)
        assertEquals("Async IPC ready text", entry!!.text)
        assertNotNull(entry.image)
        assertFalse(AssistantScreenContextBridge.entryDir(context, id).exists())
    }

    @Test
    fun completionReceiverNotifiesAndInvalidIdsAreRejected() {
        var receivedCode = -1
        var receivedId: String? = null
        val receiver = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                receivedCode = resultCode
                receivedId = resultData?.getString(AssistantScreenContextBridge.EXTRA_CONTEXT_ID)
            }
        }
        assertTrue(
            AssistantScreenContextBridge.write(
                context = context,
                id = "ctx-receiver",
                text = "Ready",
                ready = true,
                completionReceiver = receiver,
            ),
        )
        assertEquals(AssistantScreenContextBridge.RESULT_READY, receivedCode)
        assertEquals("ctx-receiver", receivedId)

        assertFalse(AssistantScreenContextBridge.write(context, "../escape", "bad"))
        assertNull(AssistantScreenContextBridge.read(context, "../escape"))
    }

    @Test
    fun releaseDeletesEntryAndUnblocksConsumerWithNull() = runBlocking {
        val id = "ctx-release-1"
        val channel = AssistantScreenContextBridge.ProducerChannel(id, Looper.getMainLooper())
        assertTrue(AssistantScreenContextBridge.write(context, id, "Pending", ready = false))

        val consumer = async(Dispatchers.IO) {
            AssistantScreenContextBridge.awaitAndConsume(context, id, channel.messenger, timeoutMs = 3_000L)
        }
        val subscribedDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        val receiversField = AssistantScreenContextBridge.ProducerChannel::class.java.getDeclaredField("receivers").apply { isAccessible = true }
        while (System.nanoTime() < subscribedDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if ((receiversField.get(channel) as List<*>).isNotEmpty()) break
            Thread.sleep(5)
        }

        AssistantScreenContextBridge.release(context, id)
        channel.notifyReleased()
        val finishDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
        while (!consumer.isCompleted && System.nanoTime() < finishDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }

        assertNull(withTimeout(3_000L) { consumer.await() })
        assertFalse(AssistantScreenContextBridge.entryDir(context, id).exists())
    }

    @Test fun rejectsMetadataFromAnotherEntryAndExactExpiry() {
        val bridge = AssistantScreenContextBridge
        bridge.write(context, "a", "sensitive", nowMs = 1000L)
        bridge.write(context, "b", "other", nowMs = 1000L)
        File(bridge.entryDir(context, "a"), bridge.META_FILE)
            .copyTo(File(bridge.entryDir(context, "b"), bridge.META_FILE), overwrite = true)
        assertNull(bridge.read(context, "b", nowMs = 1001L))
        assertNull(bridge.read(context, "a", nowMs = 1000L + bridge.TTL_MS))
    }

    @Test fun rejectsOversizedMetadataAndInvalidDirectory() {
        val bridge = AssistantScreenContextBridge
        assertTrue(runCatching { bridge.entryDir(context, "../unrelated") }.isFailure)
        bridge.write(context, "too-large", "sensitive", nowMs = 1000L)
        File(bridge.entryDir(context, "too-large"), bridge.META_FILE).appendText(" ".repeat(200_000))
        assertNull(bridge.read(context, "too-large", nowMs = 1001L))
    }
}
