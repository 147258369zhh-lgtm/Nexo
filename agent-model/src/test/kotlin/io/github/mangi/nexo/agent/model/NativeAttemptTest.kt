package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeAttemptTest {
    @Test
    fun signatureSeparatesModelEngineRuntimeAndBackend() {
        val base = attempt()
        assertNotEquals(base.signature(), base.copy(backend = "cpu-4").signature())
        assertNotEquals(base.signature(), base.copy(engine = NativeModelEngine.MNN).signature())
        assertNotEquals(base.signature(), base.copy(runtimeId = "new-runtime").signature())
        assertNotEquals(base.signature(), base.copy(modelSha256 = "sha-b").signature())
    }

    @Test
    fun backendLabelsAndHostPairKeepExistingProjection() {
        assertEquals("GPU", attempt(backend = "gpu").backendLabel())
        assertEquals("NPU", attempt(backend = "npu-qnn").backendLabel())
        assertEquals("CPU", attempt(backend = "cpu-6").backendLabel())
        assertEquals(1234 to "host", attempt(processId = 1234, processName = "host").host)
    }

    @Test
    fun jsonKeepsPersistentKeysAndOmitsNullOptionalValues() {
        val json = attempt().toJson()
        assertEquals("record", json.getString("recordId"))
        assertEquals("sha-中文", json.getString("modelSha256"))
        assertEquals("LITERT_LM", json.getString("engine"))
        assertEquals("runtime/中文", json.getString("runtimeId"))
        assertEquals(0, json.getInt("processId"))
        assertTrue(!json.has("processName"))
        assertTrue(!json.has("attemptId"))
        assertNull(attempt().processName)
    }

    private fun attempt(
        modelSha256: String = "sha-中文",
        engine: NativeModelEngine = NativeModelEngine.LITERT_LM,
        backend: String = "gpu",
        runtimeId: String = "runtime/中文",
        processId: Int = 0,
        processName: String? = null,
    ) = NativeAttempt(
        recordId = "record",
        modelSha256 = modelSha256,
        engine = engine,
        backend = backend,
        phase = "engine-initialize",
        startedAt = 1L,
        runtimeId = runtimeId,
        processId = processId,
        processName = processName,
    )
}
