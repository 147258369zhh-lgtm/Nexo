package io.github.zhh_lgtm.nexo.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSpeechRuntimeSnapshotTest {
    @Test fun controlSnapshotKeepsNullableKeysAndOmitsPrivateMessage() {
        val state = LocalSpeechRuntimeSnapshot(
            LocalSpeechKind.TTS, null, LocalSpeechRuntimePhase.STOPPED,
            "auto", "cpu", "diagnostic", 123L,
        )
        val json = state.json()
        assertEquals(setOf("kind", "recordId", "phase", "requestedBackend", "activeBackend", "updatedAt", "metrics"),
            json.keys().asSequence().toSet())
        assertTrue(json.isNull("recordId"))
        assertTrue(json.isNull("metrics"))
        assertEquals("TTS", json.getString("kind"))
        assertEquals("STOPPED", json.getString("phase"))
        assertEquals("auto", json.getString("requestedBackend"))
        assertEquals("cpu", json.getString("activeBackend"))
        assertEquals(123L, json.getLong("updatedAt"))
    }
}
