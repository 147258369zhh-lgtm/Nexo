package io.github.mangi.nexo.agent.runtime

import android.app.Application
import android.os.Bundle
import android.os.Message
import android.os.ParcelFileDescriptor
import java.io.File
import java.lang.ref.WeakReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RuntimeServiceHandlerTest {
    private val owner = Any()

    @Test
    fun rejectedMessageClosesUntransferredDescriptor() {
        val file = File.createTempFile("runtime-handler-", ".txt", RuntimeEnvironment.getApplication().cacheDir)
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            val handler = RuntimeServiceHandler(
                owner = owner, onInvalid = { throw it }, dispatch = { _, _ -> false }, isStopped = { false },
            )
            handler.handleMessage(Message.obtain().apply {
                data = Bundle().apply { putParcelable("payload_nexo_text_fd", descriptor) }
            })
            assertFalse(descriptor.fileDescriptor.valid())
        } finally {
            runCatching { descriptor.close() }
            file.delete()
        }
    }

    @Test
    fun stoppedOwnerDoesNotDispatchOrTransfer() {
        var dispatched = false
        val handler = RuntimeServiceHandler(
            owner = owner, onInvalid = { throw it }, dispatch = { _, _ -> dispatched = true; true }, isStopped = { true },
        )
        handler.handleMessage(Message.obtain())
        assertFalse(dispatched)
    }

    @Test
    fun acceptedMessageLeavesDescriptorOwnershipWithDispatcher() {
        val file = File.createTempFile("runtime-handler-", ".txt", RuntimeEnvironment.getApplication().cacheDir)
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            val handler = RuntimeServiceHandler(
                owner = owner, onInvalid = { throw it }, dispatch = { _, _ -> true }, isStopped = { false },
            )
            handler.handleMessage(Message.obtain().apply {
                data = Bundle().apply { putParcelable("payload_nexo_text_fd", descriptor) }
            })
            assertTrue(descriptor.fileDescriptor.valid())
        } finally {
            descriptor.close()
            file.delete()
        }
    }

    @Test
    fun lostOwnerAndExceptionalDispatchBothReleaseDescriptors() {
        val file = File.createTempFile("runtime-handler-", ".txt", RuntimeEnvironment.getApplication().cacheDir)
        try {
            var failures = 0
            val handler = RuntimeServiceHandler(
                owner = owner,
                dispatch = { _, _ -> error("malformed") },
                isStopped = { false },
                onInvalid = { failures++ },
            )
            fun deliver() {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    handler.handleMessage(Message.obtain().apply {
                        data = Bundle().apply { putParcelable("payload_nexo_text_fd", fd) }
                    })
                    assertFalse(fd.fileDescriptor.valid())
                }
            }
            deliver()
            assertEquals(1, failures)
            val reference = handler.javaClass.getDeclaredField("ownerRef").apply { isAccessible = true }
            (reference.get(handler) as WeakReference<*>).clear()
            deliver()
            assertEquals(1, failures)
        } finally {
            file.delete()
        }
    }
}
