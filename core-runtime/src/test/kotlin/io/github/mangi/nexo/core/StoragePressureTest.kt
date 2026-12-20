package io.github.mangi.nexo.core

import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StoragePressureTest {
    @Test
    fun lowSpaceEmitsWarningWithoutBlockingTheWrite() = runBlocking {
        val directory = File(".")
        val warning = async(start = CoroutineStart.UNDISPATCHED) { StoragePressure.warnings.first() }
        StoragePressure.beforeWrite(directory, 123L) { StoragePressure.WARNING_THRESHOLD_BYTES - 1 }
        val event = withTimeout(1000) { warning.await() }
        assertEquals(directory, event.directory)
        assertEquals(StoragePressure.WARNING_THRESHOLD_BYTES - 1, event.availableBytes)
        assertEquals(123L, event.expectedBytes)
    }

    @Test
    fun thresholdDoesNotEmitWarning() = runBlocking {
        val warning = async(start = CoroutineStart.UNDISPATCHED) {
            kotlinx.coroutines.withTimeoutOrNull(100) { StoragePressure.warnings.first() }
        }
        StoragePressure.beforeWrite(File("."), null) { StoragePressure.WARNING_THRESHOLD_BYTES }
        assertNull(warning.await())
    }
}
